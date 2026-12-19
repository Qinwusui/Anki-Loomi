package com.anki.loomi.model

import androidx.compose.runtime.Immutable
import java.time.Instant
import java.time.ZoneId
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** 只存引用和秒级时间。置顶时间为零表示长期保留。 */
@Immutable @Serializable
data class Marker(val message: String, val seq: Long, val at: Long, val done: Boolean = false)

/** 接受与投递是两个独立状态。投递权由服务器一次性发放。 */
@Serializable
enum class MarkerStatus {
    @SerialName("pending") Pending,
    @SerialName("accepted") Accepted,
    @SerialName("declined") Declined,
    @SerialName("canceled") Canceled,
    @SerialName("claimed") Claimed,
}

/** 同一消息的两个方向分别处理，由发起人区分。 */
@Immutable @Serializable
data class MarkerInvite(val message: String, val seq: Long, val at: Long, val sender: String, val state: MarkerStatus)

/** 协议只携带共同置顶、邀请及自己的接收开关。 */
@Immutable @Serializable
data class MarkerBoard(val pins: List<Marker>, val invites: List<MarkerInvite>, val muted: Boolean)

@Serializable
enum class MarkerOp {
    @SerialName("pin") Pin,
    @SerialName("unpin") Unpin,
    @SerialName("invite") Invite,
    @SerialName("accept") Accept,
    @SerialName("decline") Decline,
    @SerialName("cancel") Cancel,
    @SerialName("dismiss") Dismiss,
    @SerialName("claim") Claim,
    @SerialName("mute") Mute,
    @SerialName("unmute") Unmute,
}

/** 服务端根据会话决定操作方，禁止代替他人接受邀请。 */
@Serializable
data class MarkerChange(val couple: String, val action: MarkerOp, val message: String = "", val at: Long = 0)

/** 免打扰按设备时区，起点包含，终点不包含。仅影响聊天提醒。 */
@Immutable @Serializable
data class MarkerSettings(
    val enabled: Boolean = true, val quiet: Boolean = false, val start: Int = 22, val end: Int = 7,
) {
    init { require(start in 0..23 && end in 0..23 && start != end) }

    /** 排队延迟跨越安静时段边界时，不得打扰也不得补响。 */
    fun permits(at: Long, now: Long, zone: ZoneId): Boolean {
        fun silent(time: Long): Boolean {
            val hour = Instant.ofEpochSecond(time).atZone(zone).hour
            return if (start < end) hour in start until end else hour >= start || hour < end
        }
        return enabled && (!quiet || (!silent(at) && !silent(now)))
    }
}

/** 同一消息有多个入口时只发一次匿名合并通知。 */
data class MarkerDelivery(val book: ChatMarkers, val alerts: Set<String>)

/** 按账号与配对隔离的加密快照，永不写入原文。 */
@Immutable @Serializable
data class ChatMarkers(
    val pins: List<Marker> = emptyList(),
    val snoozes: List<Marker> = emptyList(),
    val settings: MarkerSettings = MarkerSettings(),
    // 离线无法领取时先记录静音决定，后续更改时段或恢复权限也不能补发。
    val silent: Set<String> = emptySet(),
    val remote: MarkerBoard = MarkerBoard(emptyList(), emptyList(), false),
) {
    /** 原消息撤回时同时移除双方邀请、私人和共同置顶及稍后提醒。 */
    fun without(id: String): ChatMarkers = copy(
        pins = pins.filterNot { it.message == id },
        silent = silent - id,
        snoozes = snoozes.filterNot { it.message == id },
        remote = remote.copy(pins = remote.pins.filterNot { it.message == id },
            invites = remote.invites.filterNot { it.message == id }),
    )

    /** 客户端也按时间隐藏过期项，离线可用。 */
    fun prune(now: Long): ChatMarkers = copy(
        pins = pins.filter { it.at == 0L || it.at > now },
        remote = remote.copy(pins = remote.pins.filter { it.at == 0L || it.at > now }),
    )

    /** 只有本人已接受、已到期且尚未领取的邀请可尝试领取。 */
    fun claimable(uid: String, now: Long): List<MarkerInvite> = remote.invites.filter {
        it.sender != uid && it.state == MarkerStatus.Accepted && it.at <= now
    }

    /** 仅调度将来的提醒，已过期记录不阻塞后续。 */
    fun next(uid: String, now: Long): Long? {
        val self = snoozes.filterNot { it.done }.map { it.at }
        val other = remote.invites.filter { it.sender != uid && it.state == MarkerStatus.Accepted }.map { it.at }
        return (self + other).filter { it > now }.minOrNull()
    }

    /** 静音与无权限同样消耗本次机会，保留页内记录。claims 必须来自当次成功的原子领取。 */
    fun consume(uid: String, now: Long, zone: ZoneId, claims: Set<String>): MarkerDelivery {
        val alerts = mutableSetOf<String>()
        val local = snoozes.map {
            if (it.done || it.at > now) it else {
                if (settings.permits(it.at, now, zone)) alerts.add(it.message)
                it.copy(done = true)
            }
        }
        val suppress = silent.toMutableSet()
        for (row in claimable(uid, now)) {
            if (!settings.permits(row.at, now, zone) || row.message in alerts) suppress.add(row.message)
        }
        for (row in remote.invites) {
            if (row.sender != uid && row.message in claims && row.at <= now &&
                row.state == MarkerStatus.Claimed && row.message !in suppress && settings.permits(row.at, now, zone)) alerts.add(row.message)
        }
        val pending = remote.invites.filter { it.state == MarkerStatus.Accepted && it.sender != uid }
        return MarkerDelivery(copy(snoozes = local, silent = suppress.intersect(pending.map { it.message }.toSet()))
            .prune(now), alerts)
    }
}
