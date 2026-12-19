package com.anki.loomi.network

import com.anki.loomi.model.Membership
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.SharedFlow
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.flow.map
import kotlinx.serialization.json.JsonElement

/** 仅在本次已认证的 WebSocket 有效，旧会话的异步发送绝不借用新连接。 */
class VoiceLine(
    val member: Membership,
    private val session: String,
    incoming: SharedFlow<Envelope>,
    val current: () -> Boolean,
    private val transmit: suspend (Envelope) -> Unit,
) {
    /** 数据不重放。积压丢包时由两端的超时机制安全结束。 */
    val events: Flow<JsonElement> = incoming.filter(::accepts).map { it.data }

    /** 校验登录代次和配对两端，资料更新无需再次授权。 */
    fun belongs(owner: Membership, login: String): Boolean =
        current() && member.writable && owner.writable && member.key == owner.key &&
            member.pair.id.isNotBlank() && member.pair.partnerId.isNotBlank() &&
            member.pair.partnerId != member.uid && owner.pair.partnerId == member.pair.partnerId &&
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
