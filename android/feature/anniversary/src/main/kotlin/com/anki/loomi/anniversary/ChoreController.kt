package com.anki.loomi.anniversary

import androidx.compose.runtime.Immutable
import com.anki.loomi.model.*
import com.anki.loomi.network.Api
import com.anki.loomi.sync.Sync
import java.time.DateTimeException
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.distinctUntilChanged

/** 单个计划的时区库不兼容时仍可查看原始日期、积分及拒绝邀请。 */
internal fun Chore.supportedZone(): ZoneId? = try {
    ZoneId.of(zone)
} catch (_: DateTimeException) {
    null
}

/** 只用计划时区判断值班与换班过期，不能以本机时区代替。 */
internal fun Chore.dutyDay(now: Instant): LocalDate? = supportedZone()?.let { now.atZone(it).toLocalDate() }

/** 交互携带所见版本，刷新后禁止旧确认自动作用于新规则。 */
sealed interface ChoreIntent {
    data object Refresh : ChoreIntent
    data class Add(val title: String, val interval: Int) : ChoreIntent
    data class Change(val row: Chore, val action: ChoreAction, val date: LocalDate? = null, val points: Int = 0) : ChoreIntent
}

/** 共享计划只在当前前台会话可见，离线时保留本机部分。 */
@Immutable
data class ChoreState(
    val ready: Boolean = false, val online: Boolean = false, val busy: Boolean = false,
    val rows: List<Chore> = emptyList(), val problem: String = "", val now: Instant = Instant.now(),
    val saved: Long = 0,
) {
    /** 仅对方发起的邀请、换班与改分进入待处理。 */
    fun inbox(uid: String): List<Chore> = rows.filter { it.pending?.actor?.let { actor -> actor != uid } == true }
}

/** 对方接受后结束本机计划并保留私有历史。仅 ID 冲突时重编号，绝不覆盖任一版本。 */
internal fun List<Chore>.reconcileChores(shared: List<Chore>, rejected: String? = null): List<Chore> {
    val byId = shared.associateBy { it.id }
    return mapNotNull { local ->
        val remote = byId[local.id]
        when {
            remote == null -> if (local.id == rejected) local.copy(id = messageKey()) else local
            remote.owner != local.owner || local.title != remote.title ||
                local.zone != remote.zone || local.interval != remote.interval -> local.copy(id = messageKey())
            remote.start.isEmpty() -> local
            local.entries.isEmpty() -> null
            // 接受邀请后本人可能仍离线，归档必须能翻到最后一次本人记录。
            else -> local.copy(id = messageKey(), end = maxOf(local.end.ifEmpty { remote.start }, local.entries.maxOf { it.date }))
        }
    }
}

/** 由生活页持有。网络事件和操作串行，断线取消网络操作，退出取消全部任务。 */
internal class ChoreController(
    private val api: Api, private val sync: Sync, private val state: () -> ChoreState,
    private val update: (ChoreState.() -> ChoreState) -> Unit, private val notice: (String) -> Unit,
    private val task: (suspend CoroutineScope.() -> Unit) -> Job,
    private val clock: () -> Instant = Instant::now,
) {
    private val member = sync.member.value
    private var session = ""
    private var watcher: Job? = null
    private var work: Job? = null
    private var connected = false
    private var remote = false
    private var pending = false

    /** 前台恢复时重读本机数据和已授权的共享计划。 */
    fun start(id: String): Unit {
        stop()
        session = id
        if (!active()) return
        watcher = task {
            launch {
                api.events.collect {
                    if (it.type == "chores.changed" && (it.couple_id.isBlank() || it.couple_id == member.pair.id)) {
                        dispatch(ChoreIntent.Refresh)
                    }
                }
            }
            launch {
                while (isActive) {
                    delay(60_000)
                    update { copy(now = clock()) }
                }
            }
            api.cardOnline.distinctUntilChanged().collect {
                connected = it
                if (!it) {
                    if (remote) {
                        work?.cancel()
                        remote = false
                        pending = false
                        update { copy(busy = false) }
                    }
                    clearShared()
                }
                dispatch(ChoreIntent.Refresh)
            }
        }
    }

    /** 后台不保留受限内容，旧请求取消时也不得覆盖后续会话。 */
    fun stop(): Unit {
        watcher?.cancel()
        work?.cancel()
        session = ""
        connected = false
        pending = false
        remote = false
        update { ChoreState(saved = saved) }
    }

    private fun active(): Boolean = session.isNotBlank() && sync.member.value.key == member.key && sync.member.value.writable

    private fun clearShared(): Unit = update { copy(rows = rows.filter { it.local }, online = false) }

    /** 冲突只重读，不自动重放。已拒绝的邀请留下服务端墓碑，本机重编号后才可重新发起。 */
    private suspend fun readShared(change: ChoreChange? = null): Unit {
        remote = true
        var conflict = false
        val book = try {
            if (change == null) api.chores(session) else api.changeChore(change, session)
        } catch (e: RequestFailure) {
            if (e.status != 409 || change == null) throw e
            conflict = true
            api.chores(session)
        }
        currentCoroutineContext().ensureActive()
        require(active() && connected && book.couple == member.pair.id && book.items.none { it.local })
        // 时区按计划单独检查，保留旧设备无法换算的记录和积分。
        for (item in book.items) {
            require(item.interval == 1 || item.interval == 7)
            if (item.start.isNotEmpty()) LocalDate.parse(item.start)
            if (item.end.isNotEmpty()) LocalDate.parse(item.end)
        }
        val rejected = if (conflict && change?.action == ChoreAction.Invite) change.id else null
        val local = sync.editChores(member.key, session) { it.reconcileChores(book.items, rejected) }
        currentCoroutineContext().ensureActive()
        if (!active() || !connected) return
        update {
            copy(ready = true, online = true, rows = book.items + local, now = clock(),
                problem = if (conflict) "计划已变化，请核对最新记录后重新选择" else "",
                saved = if (change != null && !conflict) saved + 1 else saved)
        }
        if (change != null && !conflict) notice(when (change.action) {
            ChoreAction.Invite, ChoreAction.Swap, ChoreAction.Propose -> "已发送，等待伴侣确认"
            ChoreAction.Accept, ChoreAction.Decline, ChoreAction.Cancel, ChoreAction.End,
            ChoreAction.Skip, ChoreAction.Done, ChoreAction.Undo -> "已更新，可查看周记录"
        })
    }

    /** 在配对锁内比较原始快照。本机操作永远不产生积分。 */
    private suspend fun local(intent: ChoreIntent): Unit {
        val now = clock()
        val rows = sync.editChores(member.key, session) { old ->
            when (intent) {
                ChoreIntent.Refresh -> old
                is ChoreIntent.Add -> {
                    val zone = ZoneId.systemDefault()
                    old + Chore(messageKey(), member.uid, intent.title.trim(), zone.id, intent.interval,
                        now.atZone(zone).toLocalDate().toString())
                }
                is ChoreIntent.Change -> {
                    require(intent.row in old)
                    val today = intent.row.day(now)
                    val next = intent.row.record(intent.action, intent.date ?: today, today, now.epochSecond)
                    old.map { if (it == intent.row) next else it }
                }
            }
        }
        currentCoroutineContext().ensureActive()
        if (!active()) return
        update {
            copy(ready = true, rows = this.rows.filterNot { it.local } + rows, now = now,
                saved = if (intent == ChoreIntent.Refresh) saved else saved + 1)
        }
        if (intent != ChoreIntent.Refresh) notice("已存本机，可查看周记录")
    }

    /** 已读到新服务才能开放共享。刷新期间收到事件时合并为一次重读。 */
    fun dispatch(intent: ChoreIntent): Unit {
        if (!active()) return
        val current = state()
        if (current.busy) {
            if (intent == ChoreIntent.Refresh) pending = true
            return
        }
        if (!current.ready && intent != ChoreIntent.Refresh) return
        val change = intent as? ChoreIntent.Change
        if (change != null && change.row !in current.rows) return
        if (change != null && change.action != ChoreAction.Decline && change.action != ChoreAction.Cancel &&
            change.row.supportedZone() == null) return
        val invite = change?.action == ChoreAction.Invite
        val shared = change != null && (!change.row.local || invite)
        if (shared && (!current.online || !connected)) return
        update { copy(busy = true, problem = "") }
        remote = shared
        work = task {
            try {
                if (shared) {
                    val row = change.row
                    val input = ChoreChange(member.pair.id, row.id, row.revision, change.action,
                        change.date?.toString().orEmpty(), change.points)
                    readShared(if (invite) input.copy(title = row.title, interval = row.interval, zone = row.zone) else input)
                } else {
                    local(intent)
                    if (intent == ChoreIntent.Refresh && connected) readShared()
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                if (remote) clearShared()
                val missing = e is RequestFailure && e.status == 404 && intent == ChoreIntent.Refresh
                if (!missing) update { copy(problem = "未能核对家务，请刷新后再操作") }
            } finally {
                if (isActive) {
                    remote = false
                    update { copy(busy = false) }
                    if (pending) {
                        pending = false
                        dispatch(ChoreIntent.Refresh)
                    }
                }
            }
        }
    }
}
