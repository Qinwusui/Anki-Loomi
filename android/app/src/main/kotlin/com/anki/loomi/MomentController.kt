package com.anki.loomi

import androidx.compose.runtime.Immutable
import com.anki.loomi.model.*
import com.anki.loomi.network.Api
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

/** 随宿主会话销毁的临时投影，无本机正文缓存，接收开关未知时不可修改。 */
@Immutable
internal data class MomentView(
    val online: Boolean = false,
    val receiving: Boolean? = null,
    val mine: Moment? = null,
    val partner: Moment? = null,
    val status: String = "正在同步",
    val busy: Boolean = false,
    val shared: Long = 0,
)

/** 摸摸头、接收设置和本人状态互相独立。 */
internal sealed interface MomentAction {
    data object Pat : MomentAction
    data object Refresh : MomentAction
    data object Clear : MomentAction
    data class Receive(val enabled: Boolean) : MomentAction
    data class Share(val mood: String, val company: String, val hours: Int) : MomentAction
}

/** 只在会话、配对及连接有效时读取正文。用单调时钟扣除网络耗时，避免系统改时延长展示。 */
internal class MomentController(
    private val scope: CoroutineScope,
    private val api: Api,
    private val who: Membership,
    private val session: String,
    private val membership: () -> Membership,
    private val elapsed: () -> Long,
) {
    // 宿主主线程串行更新。失效后旧读取和旧定时器都不能让任一方正文重新出现。
    private var generation = 0L
    private val revision = MutableStateFlow(0L)
    private val current = MutableStateFlow(MomentView())
    private val feedback = MutableSharedFlow<String>(extraBufferCapacity = 1)
    val state: StateFlow<MomentView> = current.asStateFlow()
    val notices: SharedFlow<String> = feedback.asSharedFlow()

    /** 网络连接或配对变化立刻隐藏旧状态，失效通知中没有心情正文。 */
    suspend fun observe(): Unit {
        val changes = api.events.filter { it.type == "moment.changed" && it.couple_id == who.pair.id }
            .map { Unit }.onStart { emit(Unit) }
        val owner = api.sessions.map { it?.sessionId == session && it.user.id == who.uid }.distinctUntilChanged()
        combine(api.cardOnline, owner, changes, revision) { online, valid, _, _ -> online && valid }
            .collectLatest { online ->
                hide(online, if (online) "正在同步" else "仅本次编辑 · 联网后手动分享")
                if (!online) return@collectLatest
                try {
                    val snapshot = generation
                    val start = elapsed()
                    val reply = request(MomentRequest(who.pair.id, MomentOp.Get))
                    showUntilExpiry(reply, start, snapshot)
                } catch (e: CancellationException) { throw e }
                catch (e: Exception) { failed(e) }
            }
    }

    /** 暂停后再次进入先核实服务器状态，不展示上次投影。 */
    fun pause(): Unit = hide(false, "正在同步")

    private fun hide(online: Boolean, status: String): Unit {
        generation++
        current.update { it.copy(online = online, mine = null, partner = null, receiving = null, status = status) }
    }

    /** 双方到期时间分别计算，即使没有后续事件也立即移除到期的一方。 */
    private suspend fun showUntilExpiry(reply: MomentReply, start: Long, snapshot: Long): Unit {
        while (currentCoroutineContext().isActive && generation == snapshot) {
            val passed = elapsed() - start
            // 两个时间戳都只有整秒精度，最后一秒可能已经到期，再扣除请求耗时。
            fun remaining(m: Moment?): Long {
                if (m == null) return 0
                val seconds = m.expires - reply.now
                return if (seconds in 2L..86_400L) (seconds - 1) * 1000 - passed else 0
            }
            val mine = remaining(reply.mine)
            val partner = remaining(reply.partner)
            current.update { it.copy(receiving = reply.receiving, mine = reply.mine.takeIf { mine > 0 },
                partner = reply.partner.takeIf { partner > 0 }, status = "已同步 · 仅你们两人可见") }
            val next = listOf(mine, partner).filter { it > 0 }.minOrNull() ?: return
            delay(next)
        }
    }

    private suspend fun request(q: MomentRequest): MomentReply {
        suspend fun guard() {
            val login = api.sessions.first()
            val member = membership()
            if (!member.writable || who.key != member.key || login?.sessionId != session ||
                login.user.id != who.uid || !api.cardOnline.first()) throw RequestFailure(403, "配对或连接已变化")
        }
        guard()
        val result = api.moment(session, q)
        guard()
        return result
    }

    private fun failed(error: Exception): String {
        val message = when ((error as? RequestFailure)?.status) {
            404 -> "服务暂不支持 · 仅保留本次编辑"
            401, 403, 409 -> "登录或配对已变化，请重新核实"
            429 -> "刚刚摸过啦，请稍后再试"
            else -> "结果未确认，请联网刷新后重试"
        }
        if (error !is RequestFailure || error.status != 429) hide(current.value.online, message)
        return message
    }

    /** 无离线队列。连接恢复仅查询状态，发送必须由用户明确触发。 */
    fun accept(action: MomentAction): Unit {
        if (!scope.isActive || current.value.busy) return
        if (action == MomentAction.Refresh) {
            revision.update { it + 1 }
            return
        }
        if (!current.value.online) {
            feedback.tryEmit("请联网后重试")
            return
        }
        val pair = who.pair.id
        val q = when (action) {
            MomentAction.Pat -> MomentRequest(pair, MomentOp.Pat)
            MomentAction.Clear -> MomentRequest(pair, MomentOp.Clear)
            MomentAction.Refresh -> return
            is MomentAction.Receive -> MomentRequest(pair, MomentOp.Receive, enabled = action.enabled)
            is MomentAction.Share -> MomentRequest(pair, MomentOp.Share, action.mood, action.company, action.hours)
        }
        current.update { it.copy(busy = true) }
        scope.launch {
            try {
                if (action == MomentAction.Pat) {
                    val reply = withTimeoutOrNull(4000) { request(q) }
                    feedback.tryEmit(when (reply?.pat) {
                        PatResult.Submitted -> "已发出摸摸头，是否振动取决于对方设备"
                        PatResult.Unavailable -> "对方离线、已关闭或版本暂不支持"
                        PatResult.Accepted, null -> "未确认送达，不会补发"
                    })
                } else {
                    request(q)
                    if (action is MomentAction.Share) current.update { it.copy(shared = it.shared + 1) }
                    hide(true, "正在同步")
                    revision.update { it + 1 }
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { feedback.tryEmit(failed(e)) }
            finally { current.update { it.copy(busy = false) } }
        }
    }
}
