package com.anki.loomi.chat

import androidx.compose.runtime.Immutable
import com.anki.loomi.model.*
import com.anki.loomi.network.Api
import com.anki.loomi.sync.FocusView
import com.anki.loomi.sync.Sync
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first

/** 计时在同步层维护。当前会话只保留本人打开的习惯预览。 */
@Immutable
data class DuoPanel(
    val view: FocusView = FocusView(), val busy: Boolean = false, val targets: List<FocusTarget>? = null,
    val hidden: String = "", val error: String = "", val receiptPending: Boolean = false,
) {
    /** 不让旧完成提示遮挡新邀请。 */
    val visible: Boolean get() = view.state?.let {
        it.invite != null || it.mine.isNotBlank() ||
            (!receiptPending && it.finished?.let { done -> done.id != hidden && !done.marked } == true && it.active.isEmpty())
    } == true
}

/** 邀请与计时命令携带显示时编号，打卡携带本人确认过的目标。 */
sealed interface FocusAction {
    data class Act(val op: DuoAction, val key: String, val title: String = "", val minutes: Int = 0) : FocusAction
    data class Preview(val id: String) : FocusAction
    data class Mark(val target: FocusTarget) : FocusAction
    data object Close : FocusAction
    data object Hide : FocusAction
    data object Refresh : FocusAction
}

/** 与聊天 ViewModel 共享任务作用域，切换配对时撤销网络请求和目标预览。 */
internal class DuoController(
    private val member: Membership, private val api: Api, private val sync: Sync,
    private val state: () -> DuoPanel, private val reduce: (DuoPanel.() -> DuoPanel) -> Unit,
    private val task: (suspend CoroutineScope.() -> Unit) -> Job, private val notice: (String) -> Unit,
) {
    private var watch: Job? = null
    private var work: Job? = null

    /** 登录和配对均匹配时才观察权威投影。 */
    fun bind(session: String?): Unit {
        watch?.cancel()
        work?.cancel()
        reduce { DuoPanel() }
        if (session == null) return
        watch = task {
            sync.duo.collect { value ->
                val latest = value.state
                if (latest != null && latest.couple != member.pair.id) return@collect
                val done = latest?.finished
                // 首次绑定先查回执，避免重新进入聊天时闪现已处理的提示。
                val receipt = if (done != null && !done.marked && done.id != state().hidden) {
                    try {
                        sync.focusReceipt(member.key, session)
                    } catch (e: CancellationException) { throw e }
                    catch (_: Exception) {
                        // 回执仅决定是否提示完成。暂缓提示，保留计时和退出选择，下一次投影重试。
                        if (!stillBound(session)) return@collect
                        null
                    }
                } else ""
                currentCoroutineContext().ensureActive()
                reduce {
                    val keep = value.online && latest?.finished == view.state?.finished
                    copy(view = value, targets = if (keep) targets else null,
                        hidden = if (receipt != null && receipt == done?.id) receipt else hidden, receiptPending = receipt == null)
                }
            }
        }
    }

    /** 回执读取失败也可能源于会话撤销，未能确认原身份时忽略本次投影。 */
    private suspend fun stillBound(session: String): Boolean {
        val login = try { api.sessions.first() }
        catch (e: CancellationException) { throw e }
        catch (_: Exception) { return false }
        val current = sync.member.value
        return login?.sessionId == session && login.user.id == member.uid &&
            current.writable && current.key == member.key
    }

    private suspend fun read(session: String): DuoState? =
        sync.duoFocus(session, DuoRequest(member.pair.id, DuoAction.Read))

    /** 本机只上传一次性绑定标识，用户可在原机重试，目标文本不外发。 */
    private suspend fun mark(session: String, target: FocusTarget): Unit {
        val saved = requireNotNull(sync.duoFocus(session, target.command(member.pair.id)))
        val done = requireNotNull(saved.finished)
        require(done.id == target.timer)
        if (target.habit.local) {
            require(done.local == target.binding && !done.marked)
            sync.markFocusHabit(member.key, session, target, saved.now)
        } else require(done.marked)
        currentCoroutineContext().ensureActive()
        reduce { copy(targets = null, hidden = done.id) }
        notice(if (target.habit.local) "已记入本机习惯，可在生活页查看" else "已记入双方习惯，可在生活页查看")
    }

    private suspend fun preview(session: String, id: String): Unit {
        val result = requireNotNull(read(session))
        val done = requireNotNull(result.finished)
        require(done.id == id)
        val local = sync.editHabits(member.key, session) { it }
        val shared = if (done.local.isEmpty()) {
            val book = api.habits(session)
            require(book.couple == member.pair.id && book.items.none { it.local })
            book.items
        } else emptyList()
        val targets = (local + shared).mapNotNull { done.target(member.uid, it, result.now) }
        currentCoroutineContext().ensureActive()
        val current = sync.duo.value
        require(current.online && current.state?.finished == done)
        reduce { copy(view = current, targets = targets) }
    }

    /** 失败不重放用户动作。丢回执时仅刷新权威状态供本人复核。 */
    fun accept(action: FocusAction, session: String): Unit {
        val before = state()
        if (action == FocusAction.Close) {
            reduce { copy(targets = null) }
            return
        }
        if (before.busy || !sync.member.value.writable || sync.member.value.key != member.key) return
        if (action is FocusAction.Mark && (!action.target.enabled || action.target !in before.targets.orEmpty())) return
        reduce { copy(busy = true, error = "") }
        work = task {
            try {
                when (action) {
                    FocusAction.Close -> return@task
                    FocusAction.Hide -> {
                        val timer = before.view.state?.finished?.id ?: return@task
                        sync.focusReceipt(member.key, session, timer)
                        reduce { copy(hidden = timer, targets = null) }
                    }
                    FocusAction.Refresh -> read(session)
                    is FocusAction.Preview -> preview(session, action.id)
                    is FocusAction.Mark -> mark(session, action.target)
                    is FocusAction.Act -> {
                        if (before.view.missing && (action.op == DuoAction.Start || action.op == DuoAction.Stop)) {
                            sync.legacyFocus(member, session, if (action.op == DuoAction.Stop) null else EntryInput(action.title, now() + action.minutes * 60L))
                        } else {
                            require(before.view.online && !before.view.missing)
                            require(action.op != DuoAction.Mark && action.op != DuoAction.Local)
                            sync.duoFocus(session, DuoRequest(member.pair.id, action.op, action.key, action.minutes, action.title))
                        }
                    }
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                val message = if (e is RequestFailure && e.status == 409) "专注或习惯已变化，请核对后重试"
                    else "暂未确认，请联网刷新后核对"
                reduce { copy(error = message, targets = null) }
                notice(message)
                if (action != FocusAction.Refresh) read(session)
            } finally {
                if (isActive) reduce { copy(busy = false) }
            }
        }
    }
}
