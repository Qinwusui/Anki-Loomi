package com.anki.loomi.network

import com.anki.loomi.model.Membership
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.JsonElement

/** 配对权限变化必须重连，在线状态、昵称与头像等资料刷新不打断同一连接。 */
fun sameSocketOwner(before: Membership, after: Membership): Boolean =
    before.uid == after.uid && before.pair.id == after.pair.id &&
        before.pair.status == after.pair.status && before.pair.partnerId == after.pair.partnerId

/** 仅在本次已认证的 WebSocket 有效，旧会话的异步发送绝不借用新连接。 */
class VoiceLine(
    val member: Membership,
    private val session: String,
    incoming: SharedFlow<Envelope>,
    val current: () -> Boolean,
    /** 由双方同意后的通话作用域调用，结束立即取消。 */
    val maintain: suspend () -> Unit = { awaitCancellation() },
    private val transmit: suspend (Envelope) -> Unit,
) {
    /** 数据不重放。积压丢包时由两端的超时机制安全结束。 */
    val events: Flow<JsonElement> = incoming.filter(::accepts).map { it.data }

    /** 校验登录代次和配对两端，资料更新无需再次授权。 */
    fun belongs(owner: Membership, login: String): Boolean =
        current() && member.writable && sameSocketOwner(member, owner) &&
            member.pair.id.isNotBlank() && member.pair.partnerId.isNotBlank() &&
            member.pair.partnerId != member.uid &&
            session.isNotBlank() && session == login

    /** 来源取自服务端信封，忽略同账号其他设备的回声。 */
    internal fun accepts(event: Envelope): Boolean = event.type == "webrtc.signal" &&
        event.user_id == member.pair.partnerId && event.couple_id == member.pair.id &&
        belongs(member, session)

    /** 发送前再次确认连接有效。 */
    suspend fun send(data: JsonElement): Boolean {
        if (!belongs(member, session)) return false
        transmit(Envelope("webrtc.signal", data = data))
        return true
    }
}
