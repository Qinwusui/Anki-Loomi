package com.anki.loomi.home

import com.anki.loomi.model.Presence
import com.anki.loomi.model.distanceLabel
import com.anki.loomi.model.visibleLocation

/**
 * 将 [incoming] 合入 [mine] 指定的一侧。普通近况仅写状态，不能用旧坐标覆盖撤回结果。
 * 授权变更先于设备定位时，服务端会发送不含采样值的新版本。
 */
internal fun State.receive(incoming: Presence?, mine: Boolean, statusOnly: Boolean, at: Long): State {
    val previous = if (mine) myPresence else partner
    val value = when {
        incoming == null -> null
        statusOnly -> (previous ?: Presence(userId = incoming.userId, coupleId = incoming.coupleId)).copy(
            batteryPct = incoming.batteryPct, isCharging = incoming.isCharging,
            dndEnabled = incoming.dndEnabled, goodnightAt = incoming.goodnightAt,
            updatedAt = incoming.updatedAt,
        )
        previous != null && incoming.locationRevision < previous.locationRevision -> previous
        previous != null && incoming.locationRevision == previous.locationRevision &&
            incoming.sampledAt in 1L until previous.sampledAt -> previous
        mine && (!locationShared || incoming.locationRevision != revision || incoming.locationMode != sharing.wire) -> null
        else -> incoming
    }
    val result = if (mine) copy(myPresence = value) else copy(partner = value)
    return result.visibleAt(at)
}

/** [at] 为 Unix 秒，两个位置及所有衍生信息原子切换，不留上一帧的距离或城市。 */
internal fun State.visibleAt(at: Long): State {
    val me = myPresence?.visibleLocation(at)
    val other = partner?.visibleLocation(at)
    return copy(myPresence = me, partner = other, myCity = me?.city.orEmpty(),
        distance = distanceLabel(me, other),
        myStale = me != null && me.sampledAt > 0 && at - me.sampledAt >= 120,
        partnerStale = other != null && other.sampledAt > 0 && at - other.sampledAt >= 120).projectMeeting(at)
}
