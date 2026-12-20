package com.anki.loomi.anniversary

import androidx.compose.runtime.Immutable
import com.anki.loomi.model.*
import com.anki.loomi.network.Api
import com.anki.loomi.sync.Sync
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.distinctUntilChanged
import java.io.IOException

/** 仅限异步邀请。本机答题没有网络意图。 */
sealed interface QuizIntent {
    data object Refresh : QuizIntent
    /** 锁定提交时可见的配对、本人及题号。 */
    data class Send(val before: QuizBook, val request: QuizRequest) : QuizIntent
}

/** 断线和退出时移除整个远端投影，待核对标志没有任何正文。 */
@Immutable
data class QuizState(
    val book: QuizBook? = null,
    val busy: Boolean = false,
    val review: Boolean = false,
    val failed: Boolean = false,
    /** 临时读取失败时只保留原未交题号，草稿仍仅在本次弹窗内。 */
    val retryRound: String? = null,
) {
    /** 题号只决定编辑器生命周期，不赋予查看或提交权限。 */
    internal val draftRound: String? get() = if (book == null) retryRound else book.open?.takeUnless { it.submitted }?.id

    /** 待处理只提示本人尚未提交的题目或未收到的回执。 */
    val pending: Boolean get() = review || draftRound != null
}

/** 与生活页同一作用域。串行收取快照，事件只触发一次补读，写入永不自动重试。 */
internal class QuizController(
    private val api: Api,
    private val sync: Sync,
    private val state: () -> QuizState,
    private val update: (QuizState) -> Unit,
    private val task: (suspend CoroutineScope.() -> Unit) -> Job,
) {
    private val member = sync.member.value
    private var session = ""
    private var owner = ""
    private var online = false
    private var revision = 0L
    private var uncertain = false
    private var refresh = false
    private var watch: Job? = null
    private var request: Job? = null

    /** 连接只确定刷新时机，权限由当前会话和服务端事务再次判定。 */
    fun start(id: String): Unit {
        stop()
        if (id.isBlank() || !activeMember()) return
        if (owner != id) {
            owner = id
            revision = 0
            uncertain = false
        }
        session = id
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
                    if (it.type == "quiz.changed" && it.couple_id == member.pair.id) dispatch(QuizIntent.Refresh)
                }
            }
            api.cardOnline.distinctUntilChanged().collect {
                online = it
                if (it) dispatch(QuizIntent.Refresh) else clear()
            }
        }
    }

    private fun activeMember(): Boolean {
        val current = sync.member.value
        return current.writable && current.key == member.key && current.pair.id.isNotBlank() &&
            member.pair.partnerId.isNotBlank() && current.pair.partnerId == member.pair.partnerId && member.uid != member.pair.partnerId
    }

    /** 只保留本次登录的版本下限及未核对标记，恢复后重新鉴权。 */
    fun stop(): Unit {
        session = ""
        watch?.cancel()
        online = false
        clear()
    }

    private fun clear(): Unit {
        request?.cancel()
        refresh = false
        update(QuizState(review = session.isNotBlank() && uncertain))
    }

    /** 检查题号与可用动作，拒绝已交答案重复提交及前一题的迟到操作。 */
    private fun accepts(book: QuizBook, q: QuizRequest): Boolean {
        if (!q.valid() || q.couple != book.couple) return false
        val open = book.open
        return when (q.action) {
            QuizAction.Read -> false
            QuizAction.Invite -> open == null && q.revision == book.revision
            QuizAction.Answer -> open?.id == q.id && !open.submitted
            QuizAction.Skip -> open?.id == q.id
        }
    }

    /** 提交丢回执时只核对服务器现状，不推断成功，也不带原答案重试。 */
    fun dispatch(intent: QuizIntent): Unit {
        if (!online || !activeMember() || session.isBlank()) return
        val current = state()
        if (current.busy) {
            if (intent == QuizIntent.Refresh) refresh = true
            return
        }
        val before = current.book
        val q = when (intent) {
            QuizIntent.Refresh -> QuizRequest(member.pair.id, QuizAction.Read)
            is QuizIntent.Send -> {
                if (before !== intent.before || !accepts(before, intent.request)) return
                uncertain = true
                intent.request
            }
        }
        val login = session
        update(current.copy(busy = true))
        request = task {
            try {
                val book = api.quiz(login, member, q)
                ensureActive()
                if (!activeMember() || session != login) return@task
                require(book.validFor(member) && book.revision >= revision)
                if (intent is QuizIntent.Send) require(book.acknowledges(intent.before, q))
                val unchanged = before == book
                val failed = uncertain && unchanged
                revision = book.revision
                uncertain = false
                update(QuizState(book = if (unchanged) before else book, failed = failed))
            } catch (cancel: CancellationException) {
                if (isActive) update(QuizState(review = uncertain, failed = true))
                throw cancel
            } catch (failure: Exception) {
                ensureActive()
                if (!activeMember() || session != login) return@task
                // 不回显解析异常或服务响应，旧服务只提供同机玩法。
                val status = (failure as? RequestFailure)?.status
                val temporary = failure is IOException || status == 408 || status == 429 || (status != null && status in 500..599)
                if (status == 401 || status == 403 || status == 404) {
                    uncertain = false
                    refresh = false
                    update(QuizState(failed = status != 404))
                } else if (intent is QuizIntent.Send && temporary) {
                    // 在线原地核对；写入结果不明且核对也失败时不保留可能已提交的答案。
                    update(current.copy(review = true))
                    refresh = true
                } else {
                    val retry = if (temporary && !uncertain) current.draftRound else null
                    update(QuizState(review = uncertain, failed = true, retryRound = retry))
                    if (intent is QuizIntent.Send) refresh = true
                }
            }
            if (refresh) {
                refresh = false
                dispatch(QuizIntent.Refresh)
            }
        }
    }
}
