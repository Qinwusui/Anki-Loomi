package com.anki.loomi.sync

import android.os.SystemClock
import com.anki.loomi.database.ArchiveDao
import com.anki.loomi.database.Snapshot
import com.anki.loomi.database.TimelineDao
import com.anki.loomi.model.*
import com.anki.loomi.network.Api
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

/** 按账号和配对隔离。序号升序排列，滚动时只做二分查找。 */
data class Reading(
    val owner: String = "", val first: Long = 0, val count: Int = 0,
    val through: Long = 0, val partnerThrough: Long = 0,
)

/** 本人进度和对方进度方向不同，收到旧回执时只取较大值。 */
internal data class Progress(val seen: Long = 0, val accepted: Long = 0, val partner: Long = 0) {
    fun confirm(seq: Long, mine: Boolean): Progress =
        if (mine) copy(seen = maxOf(seen, seq), accepted = maxOf(accepted, seq))
        else copy(partner = maxOf(partner, seq))

    fun summary(owner: String, incoming: List<Long>): Reading {
        val start = incoming.binarySearch(seen).let { if (it < 0) it.inv() else it + 1 }
        return Reading(owner, incoming.getOrNull(start) ?: 0L, incoming.size - start, seen, partner)
    }
}

private data class Batch(
    val progress: Progress, val first: Long = 0, val last: Long = 0,
    val online: Boolean = false, val urgent: Boolean = false, val scrolling: Boolean = false,
)

/** 单消费者独占网络请求。挂起期间新进度仅覆盖最高序号，不排队、不取消在途请求。 */
internal class ReadBatch(initial: Progress, private val clock: () -> Long) {
    private val pending = MutableStateFlow(Batch(initial))
    val progress: Flow<Progress> = pending.map { it.progress }.distinctUntilChanged()
    val current: Progress get() = pending.value.progress

    fun observe(seq: Long) {
        val now = clock()
        pending.update { b ->
            val p = b.progress
            if (seq <= p.seen || seq == Long.MAX_VALUE) b else
                b.copy(progress = p.copy(seen = seq), last = now, first = if (p.seen == p.accepted) now else b.first)
        }
    }

    fun confirm(seq: Long, mine: Boolean) {
        pending.update { b ->
            val p = b.progress.confirm(seq, mine)
            b.copy(progress = p, urgent = b.urgent && p.accepted < p.seen)
        }
    }

    fun connection(online: Boolean) {
        pending.update { it.copy(online = online, urgent = online && it.progress.seen > it.progress.accepted) }
    }

    /** 手指停下后重新计时。即使两条长消息相隔超过 500ms，也不会在滑动中提前上报。 */
    fun scroll(active: Boolean) {
        val now = clock()
        pending.update { b ->
            if (active == b.scrolling) b
            else b.copy(scrolling = active, last = if (active) b.last else now)
        }
    }

    fun flush() {
        pending.update { if (it.progress.seen > it.progress.accepted) it.copy(urgent = true) else it }
    }

    suspend fun run(onFailure: (Exception) -> Unit = { LoomiLogger.warn(it) }, send: suspend (Long) -> Unit) {
        var backoff = 1_000L
        var retryAt = 0L
        var lastSent = -2_000L
        while (currentCoroutineContext().isActive) {
            val b = pending.first { it.online && it.progress.seen > it.progress.accepted }
            val idle = if (b.scrolling) Long.MAX_VALUE else b.last + 500
            val deadline = if (b.urgent) 0L else minOf(idle, maxOf(b.first + 2_000, lastSent + 2_000))
            val wait = maxOf(deadline, retryAt) - clock()
            if (wait > 0) {
                withTimeoutOrNull(wait) { pending.first { it != b } }
                continue
            }
            if (!pending.compareAndSet(b, b.copy(urgent = false))) continue
            val seq = b.progress.seen
            try {
                lastSent = clock()
                send(seq)
                confirm(seq, true)
                retryAt = 0
                backoff = 1_000
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                onFailure(e)
                retryAt = clock() + backoff
                backoff = minOf(60_000L, backoff * 2)
            }
        }
    }
}

/** 进度只在现有加密数据库保存，不改消息正文或伪造 read_at。 */
internal class ReadingSession(
    val member: Membership, private val session: String, private val api: Api,
    private val timeline: TimelineDao, private val archive: ArchiveDao,
    initial: Progress,
) {
    val batch = ReadBatch(initial, SystemClock::elapsedRealtime)

    suspend fun run(publish: suspend (Reading) -> Unit): Unit = coroutineScope {
        val owner = member.key
        val floor = batch.current.accepted
        launch {
            batch.progress.collect { p ->
                val row = Snapshot(owner, SECTION, "${p.seen},${p.accepted},${p.partner}")
                while (isActive) {
                    try {
                        archive.put(row)
                        break
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        LoomiLogger.warn(e)
                        delay(2_000)
                    }
                }
            }
        }
        launch {
            combine(timeline.unreadSequences(owner, member.pair.partnerId, floor).distinctUntilChanged(),
                batch.progress) { rows, p -> p.summary(owner, rows) }.distinctUntilChanged().collect { publish(it) }
        }
        if (member.writable) {
            launch {
                batch.run { seq ->
                    check(api.readInSession(seq, session).seq == seq)
                }
            }
            api.online.collectLatest { online ->
                batch.connection(online)
                if (online) safely { reconcile() }
            }
        }
    }

    /** 重连只核对未确认区间。利用累计语义二分查找边界，不逐条请求历史。 */
    private suspend fun reconcile() {
        for (mine in listOf(true, false)) {
            val from = if (mine) member.pair.partnerId else member.uid
            val floor = if (mine) batch.current.accepted else batch.current.partner
            val rows = timeline.unreadSequences(member.key, from, floor).first()
            var low = 0
            var high = rows.size
            while (low < high) {
                val mid = if (low == 0) 0 else (low + high) / 2
                val page = api.history(rows[mid] - 1).filter { it.coupleId == member.pair.id && it.senderId == from }
                if (page.firstOrNull()?.seq != rows[mid]) break
                val last = page.lastOrNull { it.readAt != null }?.seq
                if (last == null) high = mid
                else {
                    batch.confirm(last, mine)
                    if (page.last().seq > last) break
                    low = rows.binarySearch(last).let { if (it < 0) it.inv() else it + 1 }
                }
            }
        }
    }

    companion object {
        private const val SECTION = "chat.read.progress"
        suspend fun restore(member: Membership, timeline: TimelineDao, archive: ArchiveDao): Progress {
            val values = archive.read(member.key, SECTION)?.split(',').orEmpty()
            val confirmed = maxOf(values.getOrNull(1)?.toLongOrNull() ?: 0,
                timeline.lastRead(member.key, member.pair.partnerId) ?: 0)
            return Progress(maxOf(confirmed, values.firstOrNull()?.toLongOrNull() ?: 0), confirmed,
                maxOf(values.getOrNull(2)?.toLongOrNull() ?: 0, timeline.lastRead(member.key, member.uid) ?: 0))
        }
    }
}
