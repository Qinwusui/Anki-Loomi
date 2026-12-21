package com.anki.loomi.anniversary

import android.net.Uri
import androidx.compose.runtime.Immutable
import com.anki.loomi.model.*
import com.anki.loomi.network.Api
import com.anki.loomi.sync.Exchange
import com.anki.loomi.sync.Sync
import com.anki.loomi.sync.LifeEdit
import com.anki.loomi.sync.TaskEdit
import com.anki.loomi.sync.taskEdit
import com.anki.loomi.sync.ordinary
import com.anki.loomi.sync.TodoAlarm
import com.anki.loomi.sync.TodoStore
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.distinctUntilChanged

/** 口令仅交给当前协程，绝不写入可保存状态。 */
sealed interface TodoIntent {
    data object Refresh : TodoIntent
    data object Dismiss : TodoIntent
    data class Save(val before: TodoItem?, val task: Todo, val minutes: Int,
        val changes: TodoFormChanges? = null) : TodoIntent
    /** 断线时可明确提交断线前已经校验的修改。 */
    data class Queue(val edit: LifeEdit, val replacing: String? = null) : TodoIntent
    data class Change(val row: TodoItem, val action: TodoAction) : TodoIntent
    class File(val uri: Uri, val password: CharArray, val export: Exchange?) : TodoIntent
    data class Import(val selected: Exchange) : TodoIntent
}

/** 仅前台保留完整协作清单、冲突预览和解密内容。 */
@Immutable
data class TodoState(
    val ready: Boolean = false, val busy: Boolean = false, val online: Boolean = false,
    val rows: List<TodoItem> = emptyList(), val minutes: Map<String, Int> = emptyMap(),
    val saved: Int = 0, val problem: String = "", val conflict: TodoIntent.Save? = null,
    val preview: Exchange? = null, val checking: Boolean = false, val scope: Long = 0,
    val reselect: Boolean = false, val unresolved: String = "",
    val pendingEdits: Set<String> = emptySet(),
    val shopping: Boolean = false, val publishing: Set<String> = emptySet(),
) {
    /** 已发布事项每次重读，不显示待确认的指派为已认领。 */
    fun inbox(uid: String): List<TodoItem> = rows.filter { it.requestedBy.isNotEmpty() && it.requestedBy != uid }
}

/** 待办共用生活页的生命周期和副作用。刷新与写入串行，断线立即清除共享投影。 */
internal class TodoController(
    private val api: Api, private val sync: Sync, private val io: CoroutineDispatcher,
    private val state: () -> TodoState, private val update: (TodoState.() -> TodoState) -> Unit,
    private val notice: (String) -> Unit, private val calendarRefresh: () -> Unit,
    private val launchTask: (suspend CoroutineScope.() -> Unit) -> Job,
) {
    private val member = sync.member.value
    private var session = ""
    private var watcher: Job? = null
    private var work: Job? = null
    private var connected = false
    private var pending = false
    private var remote = false
    private var reading = false
    private var generation = 0L
    private var retry: TodoRetry? = null

    /** 切换后台后移除授权数据，文件选择器返回时重新读取。 */
    fun stop(): Unit {
        generation++
        reading = false
        session = ""
        watcher?.cancel()
        work?.cancel()
        pending = false
        connected = false
        remote = false
        retry = null
        update { TodoState(saved = saved, scope = generation) }
    }

    private fun active(): Boolean = session.isNotBlank() && member.key == sync.member.value.key && sync.member.value.writable

    /** 只有在线且读取新接口成功后，才开放协作操作。 */
    fun start(id: String): Unit {
        stop()
        session = id
        if (!active()) return
        watcher = launchTask {
            launch {
                sync.purchaseChanges.collect { if (it > 0L) refresh() }
            }
            launch {
                api.events.collect {
                    if ((it.type == "todos.changed" || (it.type == "finance.event" && state().rows.any { row -> row.transactions.isNotEmpty() })) && (it.couple_id.isBlank() || it.couple_id == member.pair.id)) refresh()
                }
            }
            api.cardOnline.distinctUntilChanged().collect {
                connected = it
                if (!it) {
                    if (remote) {
                        generation++
                        work?.cancel()
                        remote = false
                        pending = false
                        update { copy(busy = false) }
                    }
                    work?.takeIf { !state().busy }?.cancel()
                    clearShared()
                }
                refresh()
            }
        }
        refresh()
    }

    private fun clearShared(): Unit = update {
        copy(rows = rows.filter { it.revision == 0L }, online = false, shopping = false, checking = false, conflict = null, reselect = false, unresolved = "")
    }

    private fun refresh(): Unit {
        if (!active()) return
        if (state().busy || (state().checking && work?.isActive == true)) { pending = true; return }
        work?.cancel()
        val request = retry
        if (request != null && connected) update { copy(checking = true, conflict = null) }
        work = launchTask {
            try {
                val local = sync.editTodos(member.key, session) { it }
                ensureActive()
                if (!active()) return@launchTask
                show(local, if (state().online) shared() else null)
                if (connected) {
                    val book = api.todos(session)
                    ensureActive()
                    validate(book)
                    val next = sync.editTodos(member.key, session) { it.reconcile(book.items) }
                    ensureActive()
                    if (active() && connected) {
                        show(next, book.items)
                        if (request != null) resolve(request, book.items)
                        if (next.alarms.isNotEmpty()) sync.armTodos(member.key, session, book.items)
                    }
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                clearShared()
                if (request != null || e !is RequestFailure || e.status != 404) update { copy(problem = "待办刷新失败，请重试") }
            } finally {
                if (isActive && request != null) {
                    update { copy(checking = false) }
                    if (pending) { pending = false; refresh() }
                }
            }
        }
    }

    /** 只有重新获得同一任务的更新版本，才开放冲突选择。授权结果缺失表示已删除。 */
    private fun resolve(request: TodoRetry, items: List<TodoItem>): Unit {
        val current = items.find { it.id == request.id }
        if (current == null) {
            retry = null
            update { copy(conflict = null, problem = "该待办已移除") }
        } else if (current.revision <= request.revision) {
            update { copy(conflict = null, problem = "尚未收到新版本，请刷新后核对") }
        } else {
            update { copy(conflict = request.preview(current), problem = "",
                reselect = request.reselect, unresolved = request.unresolved(current.task)) }
        }
    }

    private fun shared(): List<TodoItem> = state().rows.filter { it.revision > 0 }

    /** 上传回执丢失时识别相同内容，重名冲突另存副本，绝不自动覆盖任一版本。 */
    private fun TodoStore.reconcile(items: List<TodoItem>): TodoStore {
        val remoteById = items.associateBy { it.id }
        var alarms = this.alarms
        val kept = drafts.mapNotNull { draft ->
            val other = remoteById[draft.id] ?: return@mapNotNull draft
            if (draft.owner == other.owner && (other.task == draft.task ||
                (other.order.isNotEmpty() && other.task.copy(done = false) == draft.task))) return@mapNotNull null
            val fresh = messageKey()
            alarms[draft.id]?.let { alarms = alarms - draft.id + (fresh to it) }
            draft.copy(id = fresh)
        }
        val ids = (kept + items).filter { it.task.date.isNotEmpty() }.mapTo(hashSetOf()) { it.id }
        return copy(drafts = kept, alarms = alarms.filterKeys { it in ids })
    }

    private fun validate(book: TodoBook): Unit {
        val users = setOf(member.uid, member.pair.partnerId)
        require(active() && connected && book.couple == member.pair.id && book.items.distinctBy { it.id }.size == book.items.size)
        require(book.items.all {
            it.owner in users && it.revision > 0 && it.task.valid() &&
                (it.requestedBy.isEmpty() || (it.requestedBy in users && it.assignee.isEmpty())) &&
                (it.assignee.isEmpty() || it.assignee in users)
        })
        update { copy(shopping = book.shopping) }
    }

    private fun show(store: TodoStore, items: List<TodoItem>?): Unit = update {
        val next = (store.drafts + items.orEmpty()).sortedWith(compareBy({ it.task.done }, { it.task.deadline() == null }, { it.task.deadline() }))
        copy(rows = next, ready = true, online = items != null, publishing = store.publishing, minutes = store.alarms.mapValues { it.value.minutes },
            conflict = conflict?.takeIf { save -> items?.any { it.id == save.before?.id } == true })
    }

    /** 核对用户所见版本后派发，编辑冲突保留本人输入供比较。 */
    fun dispatch(intent: TodoIntent): Unit {
        if (!active() || (intent is TodoIntent.File && (state().busy || !state().ready))) {
            if (intent is TodoIntent.File) intent.password.fill(0.toChar())
            return
        }
        if (state().checking) {
            if (intent is TodoIntent.File) intent.password.fill(0.toChar())
            return
        }
        if (intent == TodoIntent.Dismiss) {
            retry = null
            if (reading) {
                // Job 在第一次调度前取消不会执行 finally，需在此处同步复位。
                generation++
                reading = false
                work?.cancel()
                update { copy(busy = false) }
                if (pending) { pending = false; refresh() }
            }
            update { copy(preview = null, conflict = null, problem = "", reselect = false, unresolved = "") }
            return
        }
        if (intent == TodoIntent.Refresh) {
            update { copy(problem = "") }
            refresh()
            return
        }
        if (state().busy || !state().ready) return
        val before = when (intent) {
            is TodoIntent.Save -> intent.before
            is TodoIntent.Change -> intent.row
            is TodoIntent.Queue, is TodoIntent.File, is TodoIntent.Import, TodoIntent.Refresh, TodoIntent.Dismiss -> null
        }
        if (retry != null && state().conflict == null && connected && intent is TodoIntent.Save && before?.id == retry?.id) {
            refresh()
            return
        }
        // 先落盘，网络瞬断时仍能完成明确提交。撤销指派等非普通修改仍走在线确认。
        if (intent is TodoIntent.Save && before != null && before.ordinary() && before.task != intent.task &&
            (before in state().rows || !connected)) {
            val body = try { taskEdit(before, intent.task, intent.changes?.title, intent.changes?.steps) }
            catch (_: IllegalArgumentException) {
                update { copy(problem = "修改与当前版本不一致，请核对后重新编辑") }
                return
            }
            dispatch(TodoIntent.Queue(LifeEdit(body, intent.minutes)))
            return
        }
        if (before != null && before !in state().rows) {
            val latest = state().rows.find { it.id == before.id }
            update { copy(problem = "待办已更新，请核对两份内容", conflict = (intent as? TodoIntent.Save)?.takeIf { latest != null }) }
            return
        }
        remote = (before != null && before.revision > 0) ||
            (intent is TodoIntent.Change && intent.action != TodoAction.Delete)
        if (remote && (!state().online || (before?.task?.shopping != null && !state().shopping))) { remote = false; return }
        reading = intent is TodoIntent.File && intent.export == null
        val started = generation
        if (work?.isActive == true) pending = true
        work?.cancel()
        update { copy(busy = true, problem = "") }
        work = launchTask {
            try {
                when (intent) {
                    is TodoIntent.Queue -> {
                        require(intent.edit.body is TaskEdit)
                        sync.edits.submit(member.key, session, intent.edit, intent.replacing)
                        finish("已保存修改 · 待同步")
                    }
                    is TodoIntent.File -> {
                        if (intent.export == null) {
                            val file = sync.readExchange(intent.uri, intent.password)
                            ensureActive()
                            if (active()) update { copy(preview = file) }
                        } else {
                            sync.writeExchange(member.key, session, intent.uri, intent.export, intent.password)
                            finish("已写入加密文件，请另传口令")
                        }
                    }
                    is TodoIntent.Import -> {
                        val file = requireNotNull(state().preview)
                        require(file.tasks.containsAll(intent.selected.tasks) && file.plans.containsAll(intent.selected.plans))
                        val count = sync.importExchange(member.key, session, intent.selected)
                        ensureActive()
                        pending = true
                        calendarRefresh()
                        finish("已创建 $count 份本机副本，重复项已跳过")
                    }
                    is TodoIntent.Change, is TodoIntent.Save -> mutate(intent, before)
                    TodoIntent.Refresh, TodoIntent.Dismiss -> Unit
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                if (remote) pending = true
                val stale = e is RequestFailure && e.status == 409
                val hint = when {
                    intent is TodoIntent.File -> "文件或口令无效、超限或无法访问，请检查后重试"
                    intent is TodoIntent.Queue -> "未能提交，请先核对生活页待处理或本机空间"
                    stale -> "待办有新版本，请核对后选择"
                    remote -> "未能确认变更，请联网核对后重试"
                    else -> "保存失败，请检查输入和剩余空间"
                }
                if (stale && intent is TodoIntent.Save && intent.before != null) retry = TodoRetry(intent)
                update { copy(problem = hint, conflict = if (stale) null else conflict) }
            } finally {
                if (started == generation) {
                    update { copy(busy = false) }
                    remote = false
                    reading = false
                    if (pending) { pending = false; refresh() }
                }
            }
        }.also { job ->
            if (intent is TodoIntent.File) job.invokeOnCompletion { intent.password.fill(0.toChar()) }
        }
    }

    private suspend fun finish(message: String): Unit {
        currentCoroutineContext().ensureActive()
        if (!active()) return
        retry = null
        update { copy(saved = saved + 1, preview = null, conflict = null, problem = "", reselect = false, unresolved = "") }
        notice(message)
    }

    /** 只有本人点击发布时才提交草稿。服务端变更成功后再合并本机提醒。 */
    private suspend fun mutate(intent: TodoIntent, before: TodoItem?): Unit {
        val save = intent as? TodoIntent.Save
        if (save != null) require(save.task.valid() && save.minutes in 0..10080)
        val action = (intent as? TodoIntent.Change)?.action ?: TodoAction.Save
        val id = before?.id ?: messageKey()
        val task = save?.task ?: requireNotNull(before).task
        if (task.shopping != null && action != TodoAction.Delete) {
            require(!task.done && before?.order.isNullOrEmpty())
        }
        val remoteRows = if (remote && (save == null || task != before?.task)) {
            val request = TodoChange(member.pair.id, id, requireNotNull(before).revision, action,
                task.takeIf { action == TodoAction.Save })
            // 勾选后可直接关闭弹层，不能信任仍在组合树里的未购快照。
            if (task.shopping != null && before.revision == 0L && action == TodoAction.Save) {
                sync.editTodos(member.key, session) { it.publish(before, member.uid) }
            }
            val response = api.changeTodo(request, session)
            currentCoroutineContext().ensureActive()
            validate(response)
            response.items
        } else if (state().online) shared() else null
        val local = sync.editTodos(member.key, session) { data ->
            val updated = if (remote) data else {
                require(data.drafts.find { it.id == id } == before)
                val kept = data.drafts.filterNot { it.id == id }
                val next = if (action == TodoAction.Delete) kept else kept + TodoItem(id, member.uid, 0, task)
                data.copy(drafts = next)
            }
            val alarms = when {
                action == TodoAction.Delete || task.date.isEmpty() || save?.minutes == 0 -> updated.alarms - id
                save == null -> updated.alarms
                else -> updated.alarms + (id to TodoAlarm(save.minutes, updated.alarms[id]?.sent.orEmpty()))
            }
            val stored = updated.copy(alarms = alarms)
            if (remoteRows == null) stored else stored.reconcile(remoteRows)
        }
        currentCoroutineContext().ensureActive()
        if (!active()) return
        show(local, remoteRows.takeIf { connected })
        finish("待办已更新")
        if (local.alarms.isNotEmpty()) {
            try { sync.armTodos(member.key, session, remoteRows) }
            catch (e: CancellationException) { throw e }
            catch (_: Exception) { update { copy(problem = "已保存，提醒将在下次巡检时重试") } }
        }
    }
}
