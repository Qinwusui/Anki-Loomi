package com.anki.loomi.model

import androidx.compose.runtime.Immutable
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** 单独发送并由双方确认的地点，与个人围栏无关。 */
@Serializable
data class MeetingPlace(val name: String, val latitude: Double, val longitude: Double, val radius: Int)

/** 趋势只传整百米和 Unix 秒。 */
@Serializable
data class DistanceSample(val at: Long, val meters: Int)

/** 服务端按当前用户投影的两组独立同意。仅驻留在活动页面的内存中。 */
@Immutable
@Serializable
data class MeetingState(
    @SerialName("couple_id") val coupleId: String,
    @SerialName("user_id") val userId: String,
    val version: String,
    val place: MeetingPlace? = null,
    val mine: Boolean = false,
    val confirmed: Boolean = false,
    @SerialName("trend_mine") val trendMine: Boolean = false,
    @SerialName("trend_peer") val trendPeer: Boolean = false,
    val trend: Boolean = false,
    val samples: List<DistanceSample> = emptyList(),
    val round: String = "",
) {
    /** 只确认用户看过的这一版，趋势授权不携带地点。 */
    fun command(action: MeetingAction, proposal: MeetingPlace? = null): MeetingRequest =
        MeetingRequest(coupleId, userId, version, action, proposal, if (action == MeetingAction.Disable) round else "")
}

/** 一次只提交一个动作，不允许通过普通位置共享顺带开启趋势。 */
@Serializable
enum class MeetingAction {
    @SerialName("propose") Propose,
    @SerialName("confirm") Confirm,
    @SerialName("remove") Remove,
    @SerialName("enable") Enable,
    @SerialName("disable") Disable,
}

/** 写入必须携带用户、配对和预览版本。 */
@Serializable
data class MeetingRequest(
    @SerialName("couple_id") val coupleId: String,
    @SerialName("user_id") val userId: String,
    val version: String,
    val action: MeetingAction,
    val place: MeetingPlace? = null,
    val round: String = "",
)
