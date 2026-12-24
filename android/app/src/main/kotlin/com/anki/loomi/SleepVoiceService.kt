package com.anki.loomi

import android.Manifest
import com.anki.loomi.sync.PrivateNotices
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Person
import android.app.Service
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.content.pm.ServiceInfo
import android.os.Build
import android.os.IBinder
import com.anki.loomi.chat.chatRecording
import com.anki.loomi.webrtc.SleepForeground
import com.anki.loomi.webrtc.VoiceStatus

private const val CHANNEL = "sleep-voice"
private const val NOTICE = 2050
private const val STOPPED = "睡眠陪伴服务不可用，请打开麦克风与通知权限后重试"

/** 麦克风和可见的通知挂断入口缺一不可。 */
internal fun Context.canUseSleepVoice(): Boolean {
    if (chatRecording || checkSelfPermission(Manifest.permission.RECORD_AUDIO) != PackageManager.PERMISSION_GRANTED) return false
    if (Build.VERSION.SDK_INT >= 33 &&
        checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED) return false
    val manager = getSystemService(NotificationManager::class.java)
    return manager.areNotificationsEnabled() && manager.getNotificationChannel(CHANNEL)?.importance != NotificationManager.IMPORTANCE_NONE
}

private class Lease(val id: String, val end: (String) -> Unit) {
    var ready = false
}

/** 主线程独占当前会话。连接阶段要求界面可见，前台服务就绪后允许锁屏。 */
internal class SleepVoiceHost(private val app: Context) : SleepForeground {
    companion object {
        var visible: Boolean = false
        private var lease: Lease? = null

        /** 忽略旧通知、过期启动命令及进程重启后没有授权的命令。 */
        fun end(id: String?, error: String): Unit {
            val current = lease ?: return
            if (id == current.id) current.end(error)
        }

        fun pending(id: String?): Boolean = lease?.let { it.id == id && !it.ready } == true

        fun ready(id: String): Unit {
            lease?.takeIf { it.id == id }?.ready = true
        }
    }

    override fun start(id: String, end: (String) -> Unit): Boolean {
        if (!visible || lease != null || !app.canUseSleepVoice()) return false
        lease = Lease(id, end)
        return try {
            // 可见界面启动普通服务，收到命令后立即提升。中途撤销无需强制展示已作废的通知。
            val started = app.startService(Intent(app, SleepVoiceService::class.java).setAction(id))
            if (started == null) lease = null
            started != null
        } catch (_: RuntimeException) {
            lease = null
            false
        }
    }

    override fun status(id: String): VoiceStatus = when {
        lease?.id != id || !app.canUseSleepVoice() -> VoiceStatus.Failed
        lease?.ready == true -> VoiceStatus.Ready
        else -> VoiceStatus.Starting
    }

    override fun stop(id: String): Unit {
        if (lease?.id != id) return
        lease = null
        app.stopService(Intent(app, SleepVoiceService::class.java))
    }
}

/** 仅接受不可变、组件显式且绑定本次设备编号的通知挂断操作。 */
class SleepEndReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent): Unit = SleepVoiceHost.end(intent.action, "")
}

/** 服务只维持合法的后台麦克风访问，不创建录音器、不保存音频。 */
class SleepVoiceService : Service() {
    private var serving: String? = null
    override fun onBind(intent: Intent?): IBinder? = null

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        val id = intent?.action
        if (id == null || !SleepVoiceHost.pending(id)) {
            if (serving == null) stopSelf(startId)
            return START_NOT_STICKY
        }
        try {
            getSystemService(NotificationManager::class.java).createNotificationChannel(
                NotificationChannel(CHANNEL, "睡眠陪伴语音", NotificationManager.IMPORTANCE_LOW),
            )
            check(SleepVoiceHost.visible && canUseSleepVoice())
            val hang = PendingIntent.getBroadcast(this, 0, Intent(this, SleepEndReceiver::class.java).setAction(id),
                PendingIntent.FLAG_IMMUTABLE)
            val open = PendingIntent.getActivity(this, 0, Intent(this, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_SINGLE_TOP or Intent.FLAG_ACTIVITY_CLEAR_TOP), PendingIntent.FLAG_IMMUTABLE)
            // 两个版本各自拥有系统挂断入口，锁定时不能把通话通知降级为普通提醒。
            fun notice(details: Boolean): Notification.Builder {
                val name = if (details) "睡眠陪伴" else "恋屿"
                val builder = Notification.Builder(this, CHANNEL).setSmallIcon(FestivalRuntime.notificationIcon())
                    .setContentTitle(name).setOnlyAlertOnce(true)
                    .setContentIntent(open).setOngoing(true).setVisibility(Notification.VISIBILITY_PRIVATE)
                if (details) builder.setContentText("锁屏与后台语音中 · 不录音")
                if (Build.VERSION.SDK_INT >= 31) {
                    val person = Person.Builder().setName(name).build()
                    builder.setStyle(Notification.CallStyle.forOngoingCall(person, hang))
                        .setForegroundServiceBehavior(Notification.FOREGROUND_SERVICE_IMMEDIATE)
                } else {
                    builder.addAction(Notification.Action.Builder(null, "挂断", hang).build())
                }
                return builder
            }
            val safe = notice(false).build()
            val current = if (PrivateNotices.visible) notice(true).setPublicVersion(safe).build() else safe
            if (Build.VERSION.SDK_INT >= 30) {
                startForeground(NOTICE, current, ServiceInfo.FOREGROUND_SERVICE_TYPE_MICROPHONE)
            } else {
                startForeground(NOTICE, current)
            }
            serving = id
            SleepVoiceHost.ready(id)
        } catch (_: RuntimeException) {
            SleepVoiceHost.end(id, STOPPED)
            stopSelf(startId)
        }
        return START_NOT_STICKY
    }

    override fun onDestroy(): Unit {
        SleepVoiceHost.end(serving, STOPPED)
        stopForeground(STOP_FOREGROUND_REMOVE)
        super.onDestroy()
    }
}
