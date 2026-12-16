package com.anki.loomi.sync

import android.location.Location
import android.os.SystemClock
import com.anki.loomi.model.*
import com.anki.loomi.network.Api
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.first

/** 单个前台会话只运行一个采样循环，移动时提高频率，天气独立限频。 */
internal class LiveLocation(
    private val api: Api, private val prefs: PreferencesStore,
    private val sampler: LocationSampler, private val consent: LocationConsent,
    private val foreground: StateFlow<Boolean>,
) {
    private var weatherKey = ""
    private var weather = Weather()
    private var weatherAt = 0L
    private var lastFix = 0L
    private var lastKey = ""

    suspend fun track(member: Membership, p: Privacy, live: Boolean, manual: Boolean, onSampled: () -> Unit): Unit {
        val precise = p.sharing == SharingMode.Precise
        val key = member.key + "/" + p.sharingRevision
        var previous: Location? = null
        var force = manual
        while (currentCoroutineContext().isActive && foreground.value) {
            val start = SystemClock.elapsedRealtime()
            var point: Location? = null
            try {
                if (!sampler.hasPermission(precise)) {
                    consent.notice.value = "定位权限已关闭，请在系统设置中重新授权"
                } else {
                    point = sampler.sample(precise, force, live)
                    if (point == null) consent.notice.value = "暂未获得新定位，请检查定位开关或稍后刷新"
                    else if (lastKey != key || point.time / 1000 > lastFix) {
                        send(member, p, point)
                        lastFix = point.time / 1000
                        lastKey = key
                        consent.notice.value = ""
                    } else if (force) consent.notice.value = "已是最近一次定位"
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                consent.notice.value = "位置暂未更新，请稍后刷新"
                if (e is RequestFailure && e.status in listOf(403, 409)) consent.reconcile(member)
                LoomiLogger.warn(e)
            }
            onSampled()
            force = false
            val interval = if (live) sampler.intervalMillis(previous, point) else 180_000L
            if (point != null) previous = point
            delay((interval - (SystemClock.elapsedRealtime() - start)).coerceAtLeast(1_000L))
        }
    }

    /** 只发送实际采样时间。城市模式在任何网络调用之前粗化，绝不携带围栏。 */
    private suspend fun send(member: Membership, p: Privacy, point: Location) {
        val lat = p.sharing.coordinate(point.latitude)
        val lon = p.sharing.coordinate(point.longitude)
        val precise = p.sharing == SharingMode.Precise
        val key = member.key + "/" + p.sharingRevision
        if (!p.weather || weatherKey != key) {
            weather = Weather()
            weatherKey = key
            weatherAt = 0
        }
        if (p.weather && now() - weatherAt >= 900) {
            weatherAt = now()
            // 天气提供方只需城市级位置，失败也不要阻塞下一轮定位。
            weather = withTimeoutOrNull(3500L) {
                var result = Weather()
                safely { result = api.weather(SharingMode.City.coordinate(lat), SharingMode.City.coordinate(lon)) }
                result
            } ?: Weather()
        }
        currentCoroutineContext().ensureActive()
        val current = prefs.privacy.first()
        if (!foreground.value || current.locationOptions() != p ||
            !sampler.hasPermission(precise) ||
            consent.verified.value?.revision != p.sharingRevision) return
        api.sendFix(LocationFix(
            member.pair.id, p.sharingRevision, lat, lon,
            if (precise) point.accuracy.toDouble() else 0.0, point.time / 1000,
            if (precise && p.fence) fenceLabel(point, p) else "",
            weather.weatherSummary, weather.tempC,
        ))
    }

    /** 只有完整误差圈都在围栏内时才通知到达。 */
    private fun fenceLabel(point: Location, p: Privacy): String {
        val centerLat = p.latitude ?: return ""
        val centerLon = p.longitude ?: return ""
        val distance = distanceMeters(point.latitude, point.longitude, centerLat, centerLon)
        return when {
            distance + point.accuracy <= p.radius -> "已到安全区域"
            distance - point.accuracy > p.radius -> "在围栏外"
            else -> "位置待确认"
        }
    }
}
