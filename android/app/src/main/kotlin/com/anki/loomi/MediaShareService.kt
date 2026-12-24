package com.anki.loomi

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import androidx.core.app.NotificationCompat
import com.anki.loomi.sync.PrivateNotices
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Android 14+ 强制要求先启动 mediaProjection 前台服务，才能调用 MediaProjectionManager.getMediaProjection。
 */
class MediaShareService : Service() {
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val manager = getSystemService(NotificationManager::class.java)
        manager.createNotificationChannel(
            NotificationChannel(CHANNEL_ID, "实时陪伴与屏幕共享", NotificationManager.IMPORTANCE_LOW),
        )
        val icon = FestivalRuntime.notificationIcon()
        val safe = NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(icon).setContentTitle("恋屿 · 正在共享").setOngoing(true).build()
        val notification: Notification = if (PrivateNotices.visible) NotificationCompat.Builder(this, CHANNEL_ID)
            .setSmallIcon(icon)
            .setContentTitle("恋屿 Loomi · 实时陪伴中")
            .setContentText("正在与伴侣共享手机音频或画面")
            .setPublicVersion(safe).setOngoing(true).build() else safe
        if (Build.VERSION.SDK_INT >= 29) {
            startForeground(NOTIF_ID, notification, ServiceInfo.FOREGROUND_SERVICE_TYPE_MEDIA_PROJECTION)
        } else {
            startForeground(NOTIF_ID, notification)
        }
        ready.value = true
        return START_NOT_STICKY
    }

    override fun onDestroy() {
        ready.value = false
        super.onDestroy()
    }

    companion object {
        private const val CHANNEL_ID = "loomi_media_share"
        private const val NOTIF_ID = 2048
        private val ready = MutableStateFlow(false)
        val isRunning: Boolean get() = ready.value

        suspend fun startAndAwaitReady(context: Context): Boolean {
            ready.value = false
            val intent = Intent(context, MediaShareService::class.java)
            context.startForegroundService(intent)
            return withTimeoutOrNull(3000) { ready.first { it } } == true
        }

        fun stop(context: Context) {
            ready.value = false
            context.stopService(Intent(context, MediaShareService::class.java))
        }
    }
}
