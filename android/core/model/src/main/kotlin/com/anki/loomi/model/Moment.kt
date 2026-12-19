package com.anki.loomi.model

import androidx.compose.runtime.Immutable
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** 心情端点独立于聊天及定位，服务端仅允许修改本人资料。 */
@Serializable
enum class MomentOp {
    @SerialName("get") Get,
    @SerialName("share") Share,
    @SerialName("clear") Clear,
    @SerialName("receive") Receive,
    @SerialName("pat") Pat,
    @SerialName("claim") Claim,
}

/** 只有接收方领到本次许可才可轻振，发送方永远没有振动回执。 */
@Serializable
enum class PatResult {
    @SerialName("unavailable") Unavailable,
    @SerialName("submitted") Submitted,
    @SerialName("accepted") Accepted,
}

/** 仅包含当前配对和用户主动选择的字段，不随聊天离线队列重试。 */
@Serializable
data class MomentRequest(
    val couple: String, val action: MomentOp,
    val mood: String = "", val company: String = "", val hours: Int = 0,
    val enabled: Boolean? = null, val ticket: String = "",
)

/** [expires] 是服务端 Unix 秒，使用同一响应中的服务器时间计算剩余展示时间。 */
@Serializable @Immutable
data class Moment(val mood: String, val company: String, val expires: Long)

/** 只有状态查询和编辑返回心情，实时操作只解析 [pat]。 */
@Serializable
data class MomentReply(
    val couple: String, val now: Long = 0, val receiving: Boolean? = null,
    val mine: Moment? = null, val partner: Moment? = null, val pat: PatResult? = null,
    @SerialName("pat_expires") val patExpires: Long = 0,
)
