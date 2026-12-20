package com.anki.loomi.sync

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.work.*
import com.anki.loomi.datastore.SecureStore
import com.anki.loomi.model.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import org.koin.core.component.inject
import java.time.LocalDate
import java.util.concurrent.TimeUnit

/** 提醒按本人和本机单独开启，与配对状态和共享权限无关。 */
class CycleAlerts(private val context: Context, private val store: SecureStore) {
    private val manager = context.getSystemService(NotificationManager::class.java)
    private val gate = Mutex()
    private val requestName = "loomi.private.reminder"
    private val notificationId = 9103

    fun days(owner: String): Flow<Int> = store.cycleReminder.map {
        if (it.owner == owner) it.days else 0
    }.distinctUntilChanged()

    /** 关闭或退出时取消后台任务和现有通知。无记录时不会发送。 */
    suspend fun run(): Unit {
        combine(store.session, store.cycleReminder) { session, choice ->
            session?.takeIf { it.user.gender == "female" && it.user.id == choice.owner && choice.days in 1..3 }
                ?.let { it.sessionId to choice.days }
        }.distinctUntilChanged().collect { option ->
            val work = WorkManager.getInstance(context)
            if (option == null) {
                work.cancelUniqueWork(requestName)
                manager.cancel(notificationId)
            } else {
                val request = PeriodicWorkRequestBuilder<PersonalReminderWorker>(6, TimeUnit.HOURS)
                    .setConstraints(Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build())
                    .build()
                work.enqueueUniquePeriodicWork(requestName, ExistingPeriodicWorkPolicy.UPDATE, request)
            }
        }
    }

    suspend fun set(owner: String, sessionId: String, days: Int): Unit = gate.withLock {
        require(days in 0..3)
        if (days > 0 && !allowed()) throw RequestFailure(403, "请先允许通知")
        val previous = store.cycleReminder.first().takeIf { it.owner == owner }
        store.saveReminder(ReminderChoice(owner, days, previous?.lastDay), sessionId)
        manager.cancel(notificationId)
    }

    private fun allowed(): Boolean = manager.areNotificationsEnabled() &&
        manager.getNotificationChannel("personal-reminders")?.importance != NotificationManager.IMPORTANCE_NONE &&
        (Build.VERSION.SDK_INT < 33 ||
            context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) == PackageManager.PERMISSION_GRANTED)

    /** 今日提醒只计算一次，不把健康内容写入任务参数或锁屏文案。 */
    suspend fun notifyIfDue(sessionId: String, book: CycleBook): Unit = gate.withLock {
        val session = store.session.first() ?: return@withLock
        val option = store.cycleReminder.first()
        if (session.sessionId != sessionId || session.user.gender != "female" || option.owner != session.user.id ||
            option.days !in 1..3 || !allowed()) return@withLock
        val today = LocalDate.now()
        if (nextReminder(book.periods, today, book.paused, option.days) != today) {
            manager.cancel(notificationId)
            return@withLock
        }
        if (option.lastDay == today.toEpochDay()) return@withLock
        val channel = "personal-reminders"
        manager.createNotificationChannel(NotificationChannel(channel, "个人提醒", NotificationManager.IMPORTANCE_DEFAULT))
        val open = context.packageManager.getLaunchIntentForPackage(context.packageName) ?: return@withLock
        val pending = PendingIntent.getActivity(context, notificationId, open,
            PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
        val notification = Notification.Builder(context, channel)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentTitle("恋屿 · 个人提醒")
            .setContentText("打开「我的」查看日历")
            .setContentIntent(pending)
            .setVisibility(Notification.VISIBILITY_SECRET)
            .setTimeoutAfter(TimeUnit.HOURS.toMillis(12))
            .setAutoCancel(true).build()
        PrivateNotices.post(context, notificationId, notification)
        store.saveReminder(option.copy(lastDay = today.toEpochDay()), sessionId)
    }
}

/** 不依赖配对或位置权限。退出、未授权或日期变更时丢弃过时任务。 */
class PersonalReminderWorker(context: Context, params: WorkerParameters) : LoomiWorker(context, params) {
    private val alerts: CycleAlerts by inject()
    override suspend fun execute(): Unit {
        val session = api.sessions.first() ?: return
        if (session.user.gender != "female" || alerts.days(session.user.id).first() == 0) return
        alerts.notifyIfDue(session.sessionId, api.cycle(session.sessionId))
    }
}
