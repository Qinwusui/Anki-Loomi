package com.anki.loomi.model

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.math.round

/** 精确共享需要单独明确选择，旧偏好中没有本字段时默认关闭。 */
@Serializable
enum class SharingMode(val wire: String, val label: String) {
    Off("off", "关闭"), City("city", "仅城市"), Precise("precise", "精确位置")
}

/** 版本由服务器分配，禁止其他设备沿用旧版本恢复共享。 */
@Serializable
data class LocationShare(
    @SerialName("couple_id") val coupleId: String,
    val mode: String,
    val revision: Long,
)

/** 与电量等普通状态分开，采样时间为 Unix 秒。 */
@Serializable
data class LocationFix(
    @SerialName("couple_id") val coupleId: String,
    val revision: Long,
    val latitude: Double,
    val longitude: Double,
    @SerialName("location_accuracy") val accuracy: Double,
    @SerialName("sampled_at") val sampledAt: Long,
    @SerialName("geofence_label") val fence: String,
    @SerialName("weather_summary") val weather: String,
    @SerialName("temp_c") val temp: Double,
)

/** 不传坐标的前台心跳，连接中断后由接收方超时失效。 */
@Serializable
data class LocationFocus(val foreground: Boolean, val viewing: Boolean)

/** 切换账号、伴侣、冷静期时不得复用之前的授权或围栏中心。 */
fun Privacy.forMember(member: Membership): Privacy =
    if (member.writable && member.key == sharingKey) this
    else withoutLocation().copy(sharingKey = member.key, sharingRevision = 0)

/** 清除本机的位置派生数据，保留其他隐私设置。 */
fun Privacy.withoutLocation(): Privacy = copy(
    sharing = SharingMode.Off, pendingRevoke = false, weather = false, fence = false,
    latitude = null, longitude = null, city = "",
)

/** 城市和天气使用相同的粗化网格，避免通过天气请求发送原始坐标。 */
fun SharingMode.coordinate(value: Double): Double = when (this) {
    SharingMode.City -> round(value * 10) / 10
    SharingMode.Precise -> value
    SharingMode.Off -> error("位置共享已关闭")
}

/** 旧协议、过期、未来异常、关闭状态均不得展示残存的位置字段。 */
fun Presence.visibleLocation(at: Long = now()): Presence {
    val fresh = sampledAt > 0 && at - sampledAt in -30L until 900L
    if (fresh && locationMode == "precise" && latitude != null && longitude != null) return this
    val cityOnly = fresh && locationMode == "city"
    return copy(
        latitude = null, longitude = null, locationAccuracy = 0.0, geofenceLabel = "",
        city = if (cityOnly) city else "", weatherSummary = if (cityOnly) weatherSummary else "",
        tempC = if (cityOnly) tempC else 0.0,
        locationMode = if (cityOnly) "city" else "off",
    )
}
