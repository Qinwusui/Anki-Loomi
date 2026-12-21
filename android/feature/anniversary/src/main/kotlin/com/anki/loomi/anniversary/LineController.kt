package com.anki.loomi.anniversary

import androidx.compose.runtime.Immutable
import com.anki.loomi.model.*
import com.anki.loomi.network.Api
import com.anki.loomi.sync.Sync
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.distinctUntilChanged

/** 联机操作绑定当前快照。保存和删除只接触本机棋谱。 */
sealed interface LineIntent {
    data object Refresh : LineIntent
    data class Send(val before: LineBook, val request: LineRequest) : LineIntent
    data object Load : LineIntent
    data class Save(val record: LineRecord) : LineIntent
    data class Delete(val record: LineRecord) : LineIntent
}

/** 断线隐藏服务端棋局，独立的本机棋谱仍可复盘。 */
@Immutable
data class LineState(
    val book: LineBook? = null, val busy: Boolean = false,
    val review: Boolean = false, val failed: Boolean = false,
    val records: List<LineRecord>? = null, val saving: Boolean = false, val diskFailed: Boolean = false,
    val owner: String? = null,
    /** 每次前台激活变化，包括同一登录快速暂停再返回。 */
    val activation: Long = 0,
) {
    val pending: Boolean get() = review || failed || diskFailed || book?.round?.pending == true
}

/** 生活页持有所有任务。事件只表示服务端发生变化，写入丢回执只补读一次。 */
internal class LineController(
    private val api: Api,
    private val sync: Sync,
    private val state: () -> LineState,
    private val update: (LineState) -> Unit,
    private val task: (suspend CoroutineScope.() -> Unit) -> Job,
) {
    private val member = sync.member.value
    private var session = ""
    private var owner = ""
    private var activation = 0L
    private var revision = 0L
    private var uncertain = false
    private var refresh = false
    // 临时读失败时允许继续补读，不保留失效的棋谱或写入权限。
    private var followLive = false
    private var watch: Job? = null
    private var request: Job? = null
    private var disk: Job? = null

    private fun activeMember(): Boolean {
        val current = sync.member.value
        return current.writable && current.key == member.key && current.pair.id.isNotBlank() &&
            current.pair.partnerId == member.pair.partnerId && member.pair.partnerId.isNotBlank() && member.uid != member.pair.partnerId
    }

    /** 初次打开允许纯 HTTP 读。在线事件即时刷新，前台实时局额外补读。 */
    fun start(id: String): Unit {
        stop()
        if (id.isBlank() || !activeMember()) return
        if (owner != id) {
            owner = id
            revision = 0
            uncertain = false
        }
        session = id
        activation++
        update(LineState(review = uncertain, owner = member.key, activation = activation))
        watch = task {
            launch {
                sync.member.collect {
                    if (!activeMember()) {
                        owner = ""
                        stop()
                    }
                }
            }
            launch {
                api.events.collect {
                    if (it.type == "lines.changed" && it.couple_id == member.pair.id) dispatch(LineIntent.Refresh)
                }
            }
            launch {
                while (isActive) {
                    delay(10_000)
                    if (followLive && !state().busy) dispatch(LineIntent.Refresh)
                }
            }
            var initial = true
            api.cardOnline.distinctUntilChanged().collect { online ->
                if (online || initial) dispatch(LineIntent.Refresh)
                else {
                    request?.cancel()
                    followLive = false
                    refresh = false
                    update(state().copy(book = null, busy = false, review = uncertain))
                }
                initial = false
            }
        }
    }

    /** 退到后台移除投影，回到当前登录后重新核权。 */
    fun stop(): Unit {
        session = ""
        watch?.cancel()
        request?.cancel()
        disk?.cancel()
        followLive = false
        refresh = false
        update(LineState())
    }

    /** 归档与联机可并行，各自只修改状态中自己负责的字段。 */
    fun dispatch(intent: LineIntent): Unit {
        if (session.isBlank() || !activeMember()) return
        val current = state()
        val login = session
        val send = intent as? LineIntent.Send
        when (intent) {
            LineIntent.Load, is LineIntent.Save, is LineIntent.Delete -> {
                if (!current.saving) edit(login, intent)
                return
            }
            LineIntent.Refresh -> if (current.busy) {
                refresh = true
                return
            }
            is LineIntent.Send -> {
                if (current.busy || current.book !== intent.before || !intent.before.accepts(intent.request)) return
                uncertain = true
            }
        }
        // 首页会自动探测联机能力。只有已知对局或尚未确认的操作才需要提示读取异常。
        val needsAttention = uncertain || revision > 0
        val q = send?.request ?: LineRequest(member.pair.id, LineAction.Read)
        update(current.copy(busy = true))
        request = task {
            try {
                val book = api.lines(login, member, q)
                ensureActive()
                if (login != session || !activeMember()) return@task
                require(book.validFor(member) && book.revision >= revision)
                if (send != null) require(book.acknowledges(send.before, q))
                val before = current.book
                if (before?.revision == book.revision) require(before == book)
                // 即便核对时版本已前进，也可能是另一台设备操作，不声称本次写入成功。
                val unconfirmed = send == null && uncertain
                val round = book.round
                followLive = round?.mode == LineMode.Live && (round.phase == LinePhase.Playing || round.phase == LinePhase.Invited)
                revision = book.revision
                uncertain = false
                update(state().copy(book = if (before == book) before else book, busy = false, review = false, failed = unconfirmed))
            } catch (cancel: CancellationException) {
                if (isActive) update(state().copy(book = null, busy = false, review = uncertain, failed = needsAttention))
                throw cancel
            } catch (error: Exception) {
                ensureActive()
                if (login != session || !activeMember()) return@task
                val status = (error as? RequestFailure)?.status
                if (status == 401 || status == 403 || status == 404) {
                    uncertain = false
                    followLive = false
                    refresh = false
                } else if (send != null) refresh = true
                update(state().copy(book = null, busy = false, review = uncertain, failed = needsAttention && status != 404))
            }
            if (refresh) {
                refresh = false
                dispatch(LineIntent.Refresh)
            }
        }
    }

    /** 按棋谱内容去重，删除不用列表下标，避免晚到的点击误删另一局。 */
    private fun edit(login: String, intent: LineIntent): Unit {
        update(state().copy(saving = true))
        disk = task {
            try {
                val records = sync.editLines(member.key, login) { rows ->
                    when (intent) {
                        LineIntent.Load -> rows
                        is LineIntent.Save -> if (intent.record in rows) rows else listOf(intent.record) + rows
                        is LineIntent.Delete -> rows - intent.record
                        LineIntent.Refresh, is LineIntent.Send -> error("联机意图不能修改归档")
                    }
                }
                ensureActive()
                if (session == login && activeMember()) update(state().copy(records = records, saving = false, diskFailed = false))
            } catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) {
                ensureActive()
                if (session == login && activeMember()) update(state().copy(saving = false, diskFailed = true))
            }
        }
    }
}
