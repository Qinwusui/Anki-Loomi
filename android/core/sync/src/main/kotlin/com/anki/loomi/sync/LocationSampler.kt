package com.anki.loomi.sync

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.os.BatteryManager
import android.os.CancellationSignal
import android.os.PowerManager
import android.os.SystemClock
import androidx.core.content.ContextCompat
import androidx.core.location.LocationManagerCompat
import java.util.Locale
import java.util.concurrent.atomic.AtomicLong
import kotlin.coroutines.resume
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull

/** 由前台宿主复用，随调用协程取消单次采样。只保留 GPS 冷却时间，不持有历史坐标。 */
internal class LocationSampler(private val context: Context) {
    private val policy = LocationPowerPolicy()

    /** 精确模式必须有精确授权，系统只允许大致位置时不能代替用户切换模式。 */
    fun hasPermission(precise: Boolean): Boolean {
        val permission = if (precise) Manifest.permission.ACCESS_FINE_LOCATION
            else Manifest.permission.ACCESS_COARSE_LOCATION
        return context.checkSelfPermission(permission) == PackageManager.PERMISSION_GRANTED
    }

    /**
     * 返回带原始时间的近期位置，权限撤销、定位关闭或没有有效结果时返回 null。
     * [manual] 手动刷新与 [live] 地图会话采用短缓存，只有 [precise] 可使用 GPS。
     */
    suspend fun sample(precise: Boolean, manual: Boolean, live: Boolean): Location? {
        currentCoroutineContext().ensureActive()
        if (!hasPermission(precise)) return null
        val manager = context.getSystemService(LocationManager::class.java) ?: return null
        val shortCache = manual || live
        return try {
            if (!LocationManagerCompat.isLocationEnabled(manager)) return null
            val enabled = manager.getProviders(true)
            val network = LocationManager.NETWORK_PROVIDER
            val gps = LocationManager.GPS_PROVIDER
            val sources = if (precise) listOf(network, gps, LocationManager.PASSIVE_PROVIDER)
                else listOf(network)
            var best: Location? = null
            for (source in sources) {
                if (source in enabled) best = better(best, manager.getLastKnownLocation(source), shortCache)
            }
            if (!policy.sufficient(precise, best?.accuracy) && network in enabled) {
                best = better(best, current(manager, network, 3_000L), shortCache)
            }
            currentCoroutineContext().ensureActive()
            if (precise && gps in enabled && hasPermission(true) &&
                policy.tryGps(SystemClock.elapsedRealtime(), precise, manual, live, best?.accuracy, conservePower())
            ) {
                best = better(best, current(manager, gps, 5_000L), shortCache)
            }
            currentCoroutineContext().ensureActive()
            best?.takeIf { hasPermission(precise) && LocationManagerCompat.isLocationEnabled(manager) }
        } catch (_: SecurityException) {
            // 一次性权限可能在系统回调之前撤销。
            null
        } catch (_: IllegalArgumentException) {
            // 查询可用列表后系统可能移除对应 provider。
            null
        }
    }

    /** 比较新鲜度合格的位置，防止精度较差的后续请求覆盖较好的缓存。 */
    private fun better(best: Location?, candidate: Location?, shortCache: Boolean): Location? {
        if (candidate == null || candidate.elapsedRealtimeNanos <= 0L ||
            !candidate.hasAccuracy() || !candidate.accuracy.isFinite() ||
            candidate.accuracy <= 0f || candidate.time <= 0L ||
            candidate.latitude !in -90.0..90.0 || candidate.longitude !in -180.0..180.0
        ) return best
        val age = SystemClock.elapsedRealtime() - candidate.elapsedRealtimeNanos / 1_000_000L
        if (!policy.fresh(age, shortCache)) return best
        return if (best == null || candidate.accuracy < best.accuracy ||
            (candidate.accuracy == best.accuracy && candidate.elapsedRealtimeNanos > best.elapsedRealtimeNanos)
        ) candidate else best
    }

    /** [budgetMillis] 到期或宿主退出时立即取消系统请求，保留调用方已有的有效点。 */
    private suspend fun current(manager: LocationManager, provider: String, budgetMillis: Long): Location? =
        withTimeoutOrNull(budgetMillis) {
            suspendCancellableCoroutine<Location?> { continuation ->
                if (!continuation.isActive) return@suspendCancellableCoroutine
                val signal = CancellationSignal()
                try {
                    LocationManagerCompat.getCurrentLocation(
                        manager, provider, signal, ContextCompat.getMainExecutor(context)
                    ) { continuation.resume(it) }
                    // 先注册请求，避免旧系统收到已取消的 signal 时抛出异常。并发取消会立即触发此回调。
                    continuation.invokeOnCancellation { signal.cancel() }
                } catch (_: SecurityException) {
                    continuation.resume(null)
                } catch (_: IllegalArgumentException) {
                    continuation.resume(null)
                }
            }
        }

    /** 返回两次采样起点之间的建议毫秒数，移动判定计入两次定位的不确定范围。 */
    fun intervalMillis(previous: Location?, current: Location?): Long {
        val distance = if (previous != null && current != null) previous.distanceTo(current) else null
        val uncertainty = current?.let { it.accuracy + (previous?.accuracy ?: 0f) }
        val speed = if (current != null && current.hasSpeed()) current.speed else 0f
        return policy.intervalMillis(distance, speed, uncertainty, conservePower())
    }

    /** 每轮重新读取系统省电状态及电量百分比，不注册长驻广播监听。 */
    private fun conservePower(): Boolean {
        val saver = context.getSystemService(PowerManager::class.java)?.isPowerSaveMode == true
        val battery = context.getSystemService(BatteryManager::class.java)
        return policy.conservePower(saver, battery?.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY))
    }
}

/** 独立于 Android 设备和时钟的采样决策。所有时间值为单调时钟毫秒数。 */
internal class LocationPowerPolicy {
    private val lastGps = AtomicLong(-60_000L)

    /** 电量未知时只依赖系统省电开关。 */
    fun conservePower(saver: Boolean, percent: Int?): Boolean = saver || (percent != null && percent in 0..20)

    /** 短缓存小于最短轮询间隔，避免将同一点重复当作新位置。 */
    fun fresh(ageMillis: Long, shortCache: Boolean): Boolean =
        ageMillis in 0L..(if (shortCache) 10_000L else 45_000L)

    /** 精确共享以 50 米为目标，城市共享无需进一步提高精度。 */
    fun sufficient(precise: Boolean, accuracy: Float?): Boolean =
        accuracy != null && (!precise || accuracy <= 50f)

    /** 手动请求可在省电时短暂定位，连续点击与实时轮询共享同一冷却时间。 */
    fun tryGps(
        nowMillis: Long, precise: Boolean, manual: Boolean, live: Boolean, accuracy: Float?, saving: Boolean
    ): Boolean {
        if (!precise || sufficient(precise, accuracy) || (!manual && (!live || saving))) return false
        val previous = lastGps.get()
        val cooldown = if (manual) 15_000L else 60_000L
        return nowMillis - previous >= cooldown && lastGps.compareAndSet(previous, nowMillis)
    }

    /** 位移单位米，速度单位米/秒。首点需尽早复测，失败或静止时降低请求频率。 */
    fun intervalMillis(distance: Float?, speed: Float, uncertainty: Float?, saving: Boolean): Long {
        val moving = uncertainty != null &&
            (distance == null || speed >= 1f || distance > maxOf(15f, uncertainty))
        return if (moving) {
            if (saving) 60_000L else 15_000L
        } else {
            if (saving) 90_000L else 60_000L
        }
    }
}

/** 仅供已在前台逐次确认的调用方使用。只取大致位置，原始坐标不跨模块。 */
class ForegroundPlace(context: Context) {
    private val sampler = LocationSampler(context.applicationContext)
    /** 每次调用都核对当前系统授权。 */
    fun permitted(): Boolean = sampler.hasPermission(false)

    /** 只返回约公里尺度的网格标签，避免保存精确定位。 */
    suspend fun sample(): String? {
        val fix = sampler.sample(precise = false, manual = true, live = false) ?: return null
        return String.format(Locale.ROOT, "约 %.2f, %.2f", fix.latitude, fix.longitude)
    }
}
