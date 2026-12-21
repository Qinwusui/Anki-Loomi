package com.anki.loomi.sync

import com.anki.loomi.database.ArchiveDao
import com.anki.loomi.database.Snapshot
import com.anki.loomi.model.*
import com.anki.loomi.network.Api
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.encodeToString

private const val SECTION = "life-edits"

/** 调用方持有配对锁。提交编号及状态必须与本次回执一致，不能套用后续提交。 */
internal suspend fun ArchiveDao.hasLifeEdit(key: String, row: LifeEdit): Boolean =
    readEdits(key).any { it.token == row.token && it.state == row.state }

private suspend fun ArchiveDao.readEdits(key: String): List<LifeEdit> =
    read(key, SECTION)?.let { codec.decodeFromString<List<LifeEdit>>(it) }.orEmpty()

/** 只串行化发送与本人处理。提交先持久化，网络等待期间仍可保存其它事项或解除配对。 */
class LifeEdits internal constructor(private val sync: Sync, private val api: Api,
    private val io: CoroutineDispatcher, private val clock: () -> Long = ::now) {
    private val delivering = Mutex()
    private val version = MutableStateFlow(0L)

    /** 常驻于 Sync 的配对作用域。每次新订阅都检查上次进程留下的提交。 */
    val changes: StateFlow<Long> = version.asStateFlow()

    private suspend fun update(key: String, session: String,
        change: (List<LifeEdit>) -> List<LifeEdit>): List<LifeEdit> = withContext(io) {
        sync.editGuard(key, session) { dao ->
            val old = dao.readEdits(key)
            val next = change(old)
            if (next != old) {
                val data = codec.encodeToString(next)
                require(data.toByteArray().size <= 1_500_000)
                dao.put(Snapshot(key, SECTION, data))
                version.update { it + 1 }
            }
            next
        }
    }

    /** 仅在当前会话下读取，拒绝跨配对或退出后的旧界面。 */
    suspend fun rows(key: String, session: String): List<LifeEdit> = update(key, session) { it }

    /** 同一事项只保留一笔未确认修改，不用旧编辑器覆盖新输入。 */
    suspend fun submit(key: String, session: String, row: LifeEdit, replacing: String? = null): Unit {
        val body = row.body
        require(body.id.isNotBlank() && body.revision > 0 && row.token.isNotBlank() &&
            row.minutes in 0..10080 && row.state == EditState.Queued && (!row.atStart || row.minutes == 0))
        update(key, session) { old ->
            when (body) {
                is EventEdit -> require(body.before.owner == sync.member.value.uid &&
                    body.before.status in setOf(PlanStatus.Private, PlanStatus.Declined) &&
                    body.plan.valid() && body.before.plan.valid() && body.plan != body.before.plan)
                is TaskEdit -> require(!row.atStart)
            }
            if (old.any { it.token == row.token }) return@update old
            val pending = old.singleOrNull { it.body.id == body.id && it.body::class == body::class }
            if (replacing == null) {
                require(pending == null)
                old + row
            } else {
                // 仅本人针对已预览冲突的新提交可以替换旧差异。旧页面回调不得覆盖后续修改。
                require(body is TaskEdit && pending != null && pending.token == replacing &&
                    pending.state == EditState.Conflict && pending.body.revision < body.revision)
                old.filterNot { it.token == replacing } + row
            }
        }
    }

    /** 由连接作用域托管。相同在线信号去重，断线时取消正在核对的网络请求。 */
    suspend fun watch(key: String, session: String): Unit {
        api.cardOnline.distinctUntilChanged().collectLatest { online ->
            if (online) changes.collect { safely { flush(key, session) } }
        }
    }

    /** 断线取消时保持原状态。下次完整读取先认领丢失的回执，不重复写。 */
    suspend fun flush(key: String, session: String): Unit = withContext(io) {
        val queued = rows(key, session).filter { it.state == EditState.Queued }
        for (row in queued) delivering.withLock {
            // 前一笔联网期间本人可能已放弃后续修改。旧批次只提供顺序，不构成发送许可。
            val current = rows(key, session).singleOrNull { it.token == row.token && it.state == EditState.Queued }
            if (current != null) process(key, session, current)
        }
    }

    /** 本人重试只放行本次核对，网络中断或进程退出不会自动延续过期授权。 */
    suspend fun resolve(key: String, session: String, row: LifeEdit, choice: EditChoice): Unit = withContext(io) {
        suspend fun current(): LifeEdit? = rows(key, session).singleOrNull {
            it.token == row.token && it.state == row.state
        }
        when (choice) {
            // 放弃不排队等待网络。已经交给服务端的请求不能由本机撤销。
            EditChoice.Discard -> {
                update(key, session) { old -> old.filterNot { it.token == row.token && it.state == row.state } }
            }
            EditChoice.Retry -> delivering.withLock {
                val pending = current() ?: return@withLock
                require(pending.state == EditState.Failed || pending.state == EditState.Expired)
                process(key, session, pending)
            }
            EditChoice.Copy -> delivering.withLock {
                val pending = current() ?: return@withLock
                val edit = pending.body as EventEdit
                // 用同一个本机编号去重，避免落盘后进程中断造成多份副本。
                val copy = CalendarItem(pending.token, sync.member.value.uid, 0, PlanStatus.Private, edit.plan)
                sync.editCalendar(key, session) { old ->
                    if (old.any { it.item == copy }) old else old + PersonalPlan(copy)
                }
                finish(key, session, pending, null)
            }
        }
    }

    private suspend fun finish(key: String, session: String, row: LifeEdit, state: EditState?): Unit {
        update(key, session) { old ->
            old.mapNotNull { if (it.token != row.token) it else state?.let { next -> row.copy(state = next) } }
        }
    }

    private suspend fun process(key: String, session: String, row: LifeEdit): Unit {
        val member = sync.member.value
        require(member.key == key && member.writable)
        suspend fun attempt(write: Boolean): EditState? = when (val body = row.body) {
            is EventEdit -> calendar(member, session, row, body, write)
            is TaskEdit -> todo(member, session, row, body, write)
        }
        val result = try {
            attempt(true)
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            currentCoroutineContext().ensureActive()
            // 已发送但没有明确回执时只补查一次，不自动重发。读取失败也不猜测写入成功。
            if (e is Unconfirmed) try {
                attempt(false)
            } catch (cancel: CancellationException) { throw cancel }
            catch (_: Exception) { EditState.Failed }
            else EditState.Failed
        }
        finish(key, session, row, result)
    }

    private class Unconfirmed : Exception()

    /** 网络等待不持有身份锁。写入前复核身份，服务端再次按配对及版本原子校验。 */
    private suspend fun <T> post(member: Membership, session: String, row: LifeEdit, request: suspend () -> T): T? {
        // 完整版本核对也会等待网络。派发前在身份锁内再次核对同一笔、同一状态。
        if (rows(member.key, session).none { it.token == row.token && it.state == row.state }) return null
        return try { request() }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { throw Unconfirmed() }
    }

    private suspend fun calendar(member: Membership, session: String, row: LifeEdit,
        edit: EventEdit, write: Boolean): EditState? {
        fun CalendarBook.target(): CalendarItem? {
            require(couple == member.pair.id && items.distinctBy { it.id }.size == items.size)
            return items.singleOrNull { it.id == edit.id }?.also {
                require(it.owner == member.uid && it.revision >= edit.revision && it.plan.valid())
            }
        }
        fun CalendarItem.applied(): Boolean = revision == edit.revision + 1 &&
            plan == edit.plan && status == PlanStatus.Private

        var latest = api.calendar(session).target()
        if (latest == null) {
            sync.editCalendar(member.key, session) { old -> old.filterNot { it.item.id == edit.id && it.item.revision > 0 } }
            return EditState.Removed
        }
        if (!latest.applied()) {
            if (latest != edit.before) return EditState.Conflict
            if (!write) return EditState.Failed
            if (row.state != EditState.Expired && edit.expired(clock())) return EditState.Expired
            val change = CalendarChange(member.pair.id, edit.id, edit.revision, PlanAction.Save, edit.plan)
            val response = post(member, session, row) { api.changeCalendar(change, session) } ?: return null
            latest = response.target() ?: return EditState.Failed
            if (!latest.applied()) return EditState.Failed
        }
        // 补传只更新已同步的日程。回执等待期间另一端可能删除或再次修改，绝不能重建或覆盖新版本。
        val stored = sync.editCalendarIfPending(member.key, session, row) { old ->
            val prior = old.find { it.item.id == edit.id } ?: return@editCalendarIfPending old
            if (prior.item.revision == 0L || prior.item.revision > latest.revision) old
            else old.filterNot { it.item.id == edit.id } + PersonalPlan(latest, row.minutes, prior.delivered, row.atStart)
        } ?: return null
        val item = stored.find { it.item.id == edit.id }?.item ?: return EditState.Removed
        if (item == latest && (row.minutes > 0 || row.atStart)) safely { sync.armCalendar(session) }
        return null
    }

    private suspend fun todo(member: Membership, session: String, row: LifeEdit,
        edit: TaskEdit, write: Boolean): EditState? {
        fun TodoBook.target(): TodoItem? {
            require(couple == member.pair.id && items.distinctBy { it.id }.size == items.size)
            return items.singleOrNull { it.id == edit.id }?.also {
                require(it.owner in setOf(member.uid, member.pair.partnerId) && it.revision >= edit.revision && it.task.valid())
            }
        }
        fun TodoItem.applied(): Boolean = revision == edit.revision + 1 && ordinary() && task.receipt() == edit.expected

        var book = api.todos(session)
        var latest = book.target()
        if (latest != null && !latest.applied()) {
            val task = edit.apply(latest) ?: return EditState.Conflict
            if (!write) return EditState.Failed
            if (row.state != EditState.Expired && listOf(task, latest.task).any {
                it.deadline()?.epochSecond?.let { end -> end <= clock() } == true
            }) return EditState.Expired
            val change = TodoChange(member.pair.id, edit.id, edit.revision, TodoAction.Save, task)
            book = post(member, session, row) { api.changeTodo(change, session) } ?: return null
            latest = book.target() ?: return EditState.Failed
            if (!latest.applied()) return EditState.Failed
        }
        sync.editTodosIfPending(member.key, session, row) { old ->
            val alarms = if (latest?.task?.date.isNullOrBlank() || row.minutes == 0) old.alarms - edit.id
                else old.alarms + (edit.id to TodoAlarm(row.minutes, old.alarms[edit.id]?.sent.orEmpty()))
            old.copy(alarms = alarms)
        } ?: return null
        if (latest == null) return EditState.Removed
        if (row.minutes > 0) safely { sync.armTodos(member.key, session, book.items) }
        return null
    }
}
