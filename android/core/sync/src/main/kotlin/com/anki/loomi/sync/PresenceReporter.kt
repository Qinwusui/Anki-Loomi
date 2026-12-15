package com.anki.loomi.sync

import android.Manifest
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.location.Location
import android.location.LocationManager
import android.os.BatteryManager
import android.os.SystemClock
import android.os.CancellationSignal
import androidx.core.location.LocationManagerCompat
import androidx.core.content.ContextCompat
import kotlin.coroutines.resume
import androidx.work.WorkerParameters
import com.anki.loomi.model.*
import com.anki.loomi.network.Api
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.koin.core.component.inject

/** 上报按项授权。过期定位不能产生安全到达提示。 */
class Reporter(private val context: Context, private val prefs: PreferencesStore,
    private val api: Api, private val io: CoroutineDispatcher) {
    private val lock = Mutex()

    suspend fun location(): Location? {
        if (context.checkSelfPermission(Manifest.permission.ACCESS_COARSE_LOCATION) != PackageManager.PERMISSION_GRANTED &&
            context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) != PackageManager.PERMISSION_GRANTED)
            return null
        val manager = context.getSystemService(LocationManager::class.java)
        return try {
            val providers = manager.getProviders(true)
            val recent = providers.mapNotNull { manager.getLastKnownLocation(it) }
                .maxByOrNull { it.elapsedRealtimeNanos }
                ?.takeIf { SystemClock.elapsedRealtimeNanos() - it.elapsedRealtimeNanos < 900_000_000_000L }
            val provider = listOf(LocationManager.NETWORK_PROVIDER, LocationManager.GPS_PROVIDER)
                .firstOrNull { it in providers }
            if (recent != null || provider == null) recent else withTimeoutOrNull(12000) {
                suspendCancellableCoroutine { continuation ->
                    val signal = CancellationSignal()
                    continuation.invokeOnCancellation { signal.cancel() }
                    LocationManagerCompat.getCurrentLocation(manager, provider, signal,
                        ContextCompat.getMainExecutor(context)) { continuation.resume(it) }
                }
            }
        } catch (_: SecurityException) {
            // 系统可能在检查后撤销一次性权限。
            null
        }
    }

    suspend fun report(night: Boolean = false): Unit = lock.withLock {
        withContext(io) {
            val config = prefs.privacy.first()
            val p = if (night) config.copy(night = now()) else config
            if (night) prefs.changePrivacy(p)
            val point = if (p.location) location() else null
            var weather = Weather()
            if (p.weather && point != null) safely { weather = api.weather(point.latitude, point.longitude) }
            val battery = context.getSystemService(BatteryManager::class.java)
            val dnd = context.getSystemService(NotificationManager::class.java).currentInterruptionFilter
            val label = if (p.fence && point != null && p.latitude != null && p.longitude != null) {
                val distance = FloatArray(1)
                Location.distanceBetween(point.latitude, point.longitude, p.latitude!!, p.longitude!!, distance)
                when {
                    distance[0] + point.accuracy <= p.radius -> "已到安全区域"
                    distance[0] - point.accuracy > p.radius -> "在围栏外"
                    else -> "位置待确认"
                }
            } else ""
            api.presence(PresenceInput(
                latitude = point?.latitude,
                longitude = point?.longitude,
                locationAccuracy = if (p.location) point?.accuracy?.toDouble() ?: 0.0 else 0.0,
                city = "",
                fuzzyDistanceOnly = !p.location,
                batteryPct = if (p.battery) battery.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY)
                    .coerceIn(0, 100) else 0,
                isCharging = p.battery && battery.isCharging,
                dndEnabled = p.dnd && dnd > NotificationManager.INTERRUPTION_FILTER_ALL,
                weatherSummary = weather.weatherSummary,
                tempC = weather.tempC,
                geofenceLabel = label,
                goodnightAt = p.night,
            ))
        }
    }
}

class PresenceWorker(context: Context, params: WorkerParameters) : LoomiWorker(context, params) {
    private val reporter: Reporter by inject()
    override suspend fun execute() {
        if (sync.refresh().writable) reporter.report()
    }
}
