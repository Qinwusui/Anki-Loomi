package com.anki.loomi.home

import com.anki.loomi.model.*
import java.time.Instant
import java.time.ZoneOffset
import java.time.format.DateTimeFormatter
import java.util.Locale

/** 边缘相交或精度小于要求时，不能用坐标中心代替误差圈。 */
enum class Arrival(val label: String) {
    Inside("已到达"), Outside("尚未到达"), Uncertain("精度不足，待确认"),
    Stale("位置已过期"), Unknown("暂无精确位置")
}

/** 编辑内容不进入持久化状态，保留用户尚未输完的数字。 */
data class PlaceDraft(
    val name: String = "", val latitude: String = "", val longitude: String = "", val radius: String = "100",
) {
    /** 允许手工填写或填入已有前台样本，不触发新定位。 */
    fun value(): MeetingPlace? {
        val lat = latitude.trim().toDoubleOrNull() ?: return null
        val lon = longitude.trim().toDoubleOrNull() ?: return null
        val meters = radius.trim().toIntOrNull() ?: return null
        if (name.trim().length !in 1..60 || lat !in -90.0..90.0 || lon !in -180.0..180.0 || meters !in 50..1000) return null
        return MeetingPlace(name.trim(), lat, lon, meters)
    }
}

/** [at] 是采样时效的判断时刻，和电量、在线心跳无关。 */
private fun MeetingPlace.arrival(point: Presence?, at: Long): Arrival {
    if (point == null || point.locationMode != "precise" || point.sampledAt <= 0) return Arrival.Unknown
    if (at - point.sampledAt !in -30L until 120L) return Arrival.Stale
    val lat = point.latitude ?: return Arrival.Unknown
    val lon = point.longitude ?: return Arrival.Unknown
    val error = point.locationAccuracy
    if (!error.isFinite() || error <= 0 || error > radius) return Arrival.Uncertain
    val distance = distanceMeters(latitude, longitude, lat, lon)
    return when {
        distance + error <= radius -> Arrival.Inside
        distance - error > radius -> Arrival.Outside
        else -> Arrival.Uncertain
    }
}

/** 隐私变更、切换配对和到期在同一帧移除派生信息。 */
internal fun State.projectMeeting(at: Long): State {
    val shared = meeting?.takeIf { memberKey == it.userId + "/" + it.coupleId }
        ?: return copy(meeting = null, myArrival = null, peerArrival = null)
    val place = shared.place?.takeIf { shared.confirmed }
    val precise = locationShared && sharing == SharingMode.Precise && finePermission
    val me = myPresence?.takeIf { precise && it.locationRevision == revision && it.userId == shared.userId &&
        it.coupleId == shared.coupleId }
    val peer = partner?.takeIf { it.userId != shared.userId && it.coupleId == shared.coupleId }
    val samples = if (precise && shared.trend && shared.trendMine && shared.trendPeer) {
        shared.samples.filter { at - it.at in -30L until 604800L }
    } else emptyList()
    return copy(meeting = shared.copy(samples = samples),
        myArrival = place?.arrival(me, at), peerArrival = place?.arrival(peer, at))
}

/** 两端按 UTC+8 列出七天内每个有数据日期的首尾距离，不插值、不展示路径。 */
internal fun MeetingState.dailyDistances(): List<String> {
    val zone = ZoneOffset.ofHours(8)
    val clock = DateTimeFormatter.ofPattern("HH:mm")
    fun DistanceSample.local() = Instant.ofEpochSecond(at).atZone(zone)
    fun DistanceSample.label(): String =
        clock.format(local()) + " 约 " + String.format(Locale.US, "%.1f km", meters / 1000.0)
    return samples.groupBy { it.local().toLocalDate() }.map { (date, values) ->
        val tail = if (values.size > 1) " → " + values.last().label() else ""
        "$date  " + values.first().label() + tail
    }.reversed()
}

/** 只在本人、当前配对和共享版本完全匹配时提供一键填入。 */
internal fun State.freshMeetingPoint(at: Long): Presence? = myPresence?.takeIf {
    finePermission && locationShared && sharing == SharingMode.Precise &&
        memberKey == it.userId + "/" + it.coupleId && it.locationRevision == revision &&
        it.locationMode == "precise" && it.sampledAt > 0 && at - it.sampledAt in -30L until 120L &&
        it.locationAccuracy > 0 && it.locationAccuracy <= 100 && it.latitude != null && it.longitude != null
}

/** 写回执与另一端失效通知交错时，先清空衍生信息，再由一次新读取恢复。 */
internal fun State.acceptMeeting(result: MeetingState, superseded: Boolean, at: Long): State =
    copy(meeting = result.takeUnless { superseded }, meetingBusy = false, meetingError = "").projectMeeting(at)

/** 编辑地图的授权边界；仅更新坐标时保留镜头，授权撤回或切换身份时销毁原实例。 */
internal data class MeetingMapScope(
    val member: String, val mode: SharingMode, val revision: Long, val fine: Boolean, val sourceRevision: Long?,
) {
    /** 收到首个前台样本时，手填内容和手动地图镜头都不依赖该样本。 */
    val manual: MeetingMapScope get() = if (sourceRevision == null) this else copy(sourceRevision = null)
}

/** 来源被撤回、过期或清除时，丢弃基于该位置的编辑和镜头。 */
internal fun State.meetingMapScope(): MeetingMapScope {
    val source = myPresence?.takeIf {
        locationShared && !myStale && it.locationMode == "precise" && it.latitude != null && it.longitude != null &&
            it.userId + "/" + it.coupleId == memberKey && it.locationRevision == revision
    }
    return MeetingMapScope(memberKey, sharing, revision, finePermission, source?.locationRevision)
}
