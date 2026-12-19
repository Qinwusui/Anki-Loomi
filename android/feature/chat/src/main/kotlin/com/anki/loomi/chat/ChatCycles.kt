package com.anki.loomi.chat

import com.anki.loomi.model.*
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.isActive
import java.time.Clock
import java.time.Duration
import java.time.ZonedDateTime

/** 旧版客户端只看到占位文字和用户自行输入的附言。 */
internal const val CYCLE_PLACEHOLDER = "[日历卡片]"

/** 只剥离带服务端标志的完整首行，保留用户原样输入的同名文本。 */
internal fun Message.cycleCaption(): String = when {
    cycleCard != 1 -> contentMd
    recalledAt != null || contentMd == CYCLE_PLACEHOLDER -> ""
    else -> contentMd.removePrefix("$CYCLE_PLACEHOLDER\n")
}

/** 已带附件、加急或引用的草稿不能自动改作卡片附言。 */
private fun State.hasOtherAttachment(): Boolean = urgent || draftImages.isNotEmpty() ||
    quote != null || quoteQuestion != null || quotePost != null || quoteTx != null

/** 拦截旧界面迟到的事件。直接上传附件须在原清理块内拦截，以便释放录音文件。 */
internal fun Intent.conflictsWithCycle(): Boolean = this is Intent.Send || this is Intent.InsertImageMd ||
    this is Intent.SendAttachments || this is Intent.SendGif || this is Intent.InsertImages ||
    this is Intent.Quote || this is Intent.QuoteQuestion || this is Intent.QuotePost ||
    this is Intent.QuoteTransaction || this == Intent.Pierce || this is Intent.RetryInlineImage ||
    this is Intent.RemoveInlineImage

/** 日历卡片只在当前聊天页有效。任务由宿主的 MVI 作用域启动，所有入口在主线程串行调用。 */
internal class ChatCycles(
    private val member: Membership,
    private val state: () -> State,
    private val reduce: (State.() -> State) -> Unit,
    private val emit: (String) -> Unit,
    private val launch: (suspend CoroutineScope.() -> Unit) -> Job,
    private val preview: suspend (CycleCardSelection, String) -> PendingCycleCard,
    private val fetch: suspend (CycleCardQuery, String) -> CycleCardBatch,
    private val send: suspend (CycleCardSend, String) -> Message,
    private val receive: suspend (Message) -> Unit,
    private val clearSentText: (String) -> Unit,
    private val clock: Clock = Clock.systemDefaultZone(),
) {
    private var foreground = false
    private var writable = member.writable
    private var sessionId: String? = null
    private var visibleIds = emptyList<String>()
    private var historyJob: Job? = null
    private var previewJob: Job? = null
    private var sendJob: Job? = null
    private var attemptId: String? = null

    /** 会话、配对和连接必须同时有效。 */
    private fun currentSession(): String? = sessionId?.takeIf { foreground && writable && state().online }

    /** 连接恢复时先重新鉴权，不重放发送操作。 */
    fun connected(online: Boolean): Unit {
        reduce { copy(online = online) }
        invalidate()
    }

    /** 登录切换时取消旧请求，丢弃原会话的待发卡片。 */
    fun session(id: String?): Unit {
        if (id == null || sessionId != null && id != sessionId) clear()
        sessionId = id
        invalidate()
    }

    /** 解除配对、冷静期或切换账号时不保留任何卡片内容。 */
    fun membership(current: Membership): Unit {
        val allowed = current.writable && current.key == member.key && current.pair.partnerId == member.pair.partnerId
        if (allowed == writable) return
        writable = allowed
        if (!allowed) clear()
        invalidate()
    }

    /** 暂停期间只记住可见 ID，恢复时重新读取。 */
    fun active(active: Boolean): Unit {
        if (foreground == active) return
        foreground = active
        invalidate()
    }

    /** 权限变动、恢复前台、断线或撤回时，先移除旧投影再发起核验。 */
    fun invalidate(): Unit {
        refreshHistory(dropPrevious = true)
        refreshPreview()
    }

    /** 入参经过列表校验，避免非卡片或已撤回的 ID 触发查询。 */
    fun visible(ids: List<String>): Unit = updateVisible(ids.distinct(), state().items)

    /** 新时间线在界面上屏之前就剔除撤回或已不在列表的消息。 */
    fun reconcile(items: List<ChatListItem>): Unit {
        if (visibleIds.isNotEmpty()) updateVisible(visibleIds, items)
        // 服务端已写入但 HTTP 回执丢失时，实时消息或历史同步也是有效确认。
        val id = attemptId ?: return
        val sent = items.firstOrNull { it is BubbleItem && it.mine && it.stableKey == id && it.isCycleCard }
            as? BubbleItem ?: return
        confirmed(id, sent.contentMd)
    }

    /** 本机撤回成功后不等下一帧或数据库回调。 */
    fun forget(id: String): Unit = visible(visibleIds - id)

    /** 窗口变化只保留仍然可见的消息，避免滚动时重复闪烁。 */
    private fun updateVisible(ids: List<String>, items: List<ChatListItem>): Unit {
        val next = ids.filter { id ->
            items.any { it is BubbleItem && it.isCycleCard && !it.recalled && it.messageId == id }
        }.take(50)
        if (next == visibleIds) return
        visibleIds = next
        refreshHistory(dropPrevious = false)
    }

    /** 定时补偿丢失的事件，跨日立即复核滚动可见范围。 */
    private suspend fun awaitRecheck(): Unit {
        val now = ZonedDateTime.now(clock)
        val midnight = now.toLocalDate().plusDays(1).atStartOfDay(now.zone)
        delay(Duration.between(now, midnight).toMillis().coerceIn(1L, 30_000L))
    }

    /** 每次成功结果整体替换，服务器省略的条目直接消失。失败时也不复用旧值。 */
    private fun refreshHistory(dropPrevious: Boolean): Unit {
        historyJob?.cancel()
        val sid = currentSession()
        val ids = visibleIds
        val load = sid != null && ids.isNotEmpty()
        reduce {
            copy(
                cycleCards = if (dropPrevious || !load) emptyMap() else cycleCards.filterKeys { it in ids },
                cycleLoading = load,
            )
        }
        if (sid == null || !load) return
        historyJob = launch {
            val query = CycleCardQuery(member.pair.id, ids)
            while (isActive) {
                val cards = try {
                    fetch(query, sid).cards.filter { (id, card) ->
                        id in ids && card.allowed() && (card.ownerId == member.uid || card.ownerId == member.pair.partnerId)
                    }
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    emptyMap()
                }
                currentCoroutineContext().ensureActive()
                reduce { copy(cycleCards = cards, cycleLoading = false) }
                awaitRecheck()
            }
        }
    }

    /** 在普通文字草稿之外暂存一次性选择；已有附件和引用原样保留。 */
    fun attach(pending: PendingCycleCard): Unit {
        val s = state()
        if (!writable || pending.selection.coupleId != member.pair.id ||
            pending.selection.ownerId !in setOf(member.uid, member.pair.partnerId) ||
            !pending.matches(pending.selection) || pending.card.snapshot != (pending.card.ownerId == member.uid)
        ) {
            emit("日历内容已变化，请重新选择")
            return
        }
        if (s.pendingCycle != null || s.hasOtherAttachment()) {
            emit("请先处理原草稿中的附件、引用或加急，再重新选择卡片")
            return
        }
        reduce { copy(pendingCycle = pending, cycleReady = false, focusComposerTick = focusComposerTick + 1) }
        refreshPreview()
    }

    /** 重取预览只比较授权内容。服务端每次签发新凭证，实际发送仍绑定用户确认时的原凭证。 */
    private fun refreshPreview(): Unit {
        previewJob?.cancel()
        reduce { copy(cycleReady = false) }
        val pending = state().pendingCycle ?: return
        val sid = currentSession() ?: return
        previewJob = launch {
            while (isActive) {
                val fresh = try {
                    preview(pending.selection, sid)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: RequestFailure) {
                    currentCoroutineContext().ensureActive()
                    if (e.status == 400 || e.status in invalidStatuses) {
                        expired()
                        return@launch
                    }
                    null
                } catch (_: Exception) {
                    null
                }
                currentCoroutineContext().ensureActive()
                if (fresh != null && (fresh.card != pending.card || fresh.selection != pending.selection)) {
                    expired()
                    return@launch
                }
                reduce { copy(cycleReady = fresh != null) }
                awaitRecheck()
            }
        }
    }

    /** 退出、取消或身份切换时丢弃所有待发送数据，不干扰已有文字。 */
    fun clear(): Unit {
        previewJob?.cancel()
        if (attemptId != null) sendJob?.cancel()
        sendJob = null
        attemptId = null
        reduce { copy(pendingCycle = null, cycleReady = false, cycleSending = false) }
    }

    /** 已变化的值必须重新选择，不自动替换。 */
    private fun expired(): Unit {
        clear()
        emit("日历内容或权限已变化，请重新选择卡片")
    }

    /** 仅显式发送允许调用此路径。同一张卡的手动重试始终使用同一幂等键。 */
    fun submit(token: String, text: String): Unit {
        val s = state()
        val pending = s.pendingCycle ?: return
        if (pending.token != token || s.cycleSending || s.hasOtherAttachment()) return
        // 附言单独发往双方可见的卡片接口。无论先写指令还是先附卡，都要在组包前检查当前文字。
        if (botInput(text) != null) {
            emit("助手指令不能作为附言发送，请先移除日历卡片。已保留输入。")
            return
        }
        val sid = currentSession()
        if (sid == null || !s.cycleReady) {
            emit("请联网并等待卡片核验后再发送")
            return
        }
        val id = attemptId ?: messageKey()
        attemptId = id
        val request = CycleCardSend(pending.selection, pending.token, id, text)
        reduce { copy(cycleSending = true) }
        sendJob = launch {
            val message = try {
                send(request, sid)
            } catch (e: CancellationException) {
                throw e
            } catch (e: RequestFailure) {
                currentCoroutineContext().ensureActive()
                if (attemptId != id) return@launch
                if (e.status in invalidStatuses) expired() else emit(e.reason)
                return@launch
            } catch (_: Exception) {
                currentCoroutineContext().ensureActive()
                if (attemptId != id) return@launch
                emit("暂未确认卡片送达，请联网后手动重试")
                refreshPreview()
                return@launch
            } finally {
                if (attemptId == id) reduce { copy(cycleSending = false) }
            }
            currentCoroutineContext().ensureActive()
            if (message.cycleCard != 1 || message.clientMsgId != id ||
                message.coupleId != member.pair.id || message.senderId != member.uid
            ) {
                emit("暂未确认卡片送达，请刷新消息")
                return@launch
            }
            confirmed(id, message.cycleCaption())
            receive(message)
        }
    }

    /** 发送已确认时先移除待发卡片。数据库刷新失败也不会让用户误以为需要再发一次。 */
    private fun confirmed(id: String, caption: String): Unit {
        if (attemptId != id) return
        attemptId = null
        // 确认后离开聊天只清空编辑器，不中断随后进行的信封入库。
        sendJob = null
        previewJob?.cancel()
        clearSentText(caption)
        reduce {
            copy(
                pendingCycle = null, cycleReady = false, cycleSending = false,
                pendingScrollToKey = id, scrollToBottomTick = scrollToBottomTick + 1,
            )
        }
    }

    private companion object {
        /** 卡片不可再用，网络或限流错误则允许用户主动重试。 */
        val invalidStatuses = setOf(401, 403, 404, 409, 410)
    }
}
