package com.anki.loomi.sync

import android.Manifest
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.content.Context
import android.content.pm.PackageManager
import android.os.Build
import androidx.work.*
import com.anki.loomi.model.*
import kotlinx.coroutines.flow.first
import java.time.Instant
import java.time.ZoneId
import java.util.concurrent.TimeUnit

/** 任务参数无任何用户输入。定时巡检可补偿重启、时区切换或进程被回收后的遗漏。 */
class CalendarWorker(context: Context, params: WorkerParameters) : LoomiWorker(context, params) {
    override suspend fun execute(): Unit {
        val session = api.sessions.first() ?: return
        if (!sync.member.value.paired) sync.refresh()
        sync.checkPlanReminders(session)
    }
}

/** 为最近一项预约一次性任务，定期巡检同时覆盖更远的事件。 */
fun queuePlanReminder(context: Context, rows: List<PersonalPlan>, now: Instant): Unit {
    val next = rows.filter { it.minutes > 0 }.mapNotNull { row ->
        val zone = ZoneId.of(row.item.plan.zone)
        val day = now.atZone(zone).toLocalDate()
        row.item.plan.occurrences(day, day.plusDays(40), zone).firstOrNull {
            it.start.toInstant() > now && it.anchor.toString() !in row.delivered
        }?.start?.toInstant()?.minusSeconds(row.minutes * 60L)
    }.minOrNull() ?: return
    if (next <= now) return
    val delay = next.toEpochMilli() - now.toEpochMilli()
    val request = OneTimeWorkRequestBuilder<CalendarWorker>().setInitialDelay(delay, TimeUnit.MILLISECONDS).build()
    WorkManager.getInstance(context).enqueueUniqueWork("loomi.calendar.next", ExistingWorkPolicy.REPLACE, request)
}

/** 关闭通知时仍可在应用内查看安排，锁屏不显示标题。 */
internal fun notifyCalendar(context: Context, count: Int): Boolean {
    val manager = context.getSystemService(NotificationManager::class.java)
    val channel = "calendar"
    if (!manager.areNotificationsEnabled() || manager.getNotificationChannel(channel)?.importance == NotificationManager.IMPORTANCE_NONE ||
        (Build.VERSION.SDK_INT >= 33 && context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED)) return false
    manager.createNotificationChannel(NotificationChannel(channel, "生活日程", NotificationManager.IMPORTANCE_DEFAULT))
    manager.notify(9104, Notification.Builder(context, channel)
        .setSmallIcon(android.R.drawable.ic_menu_today).setContentTitle("恋屿 · 日程提醒")
        .setContentText("有 $count 项安排即将开始，请到生活日历查看")
        .setVisibility(Notification.VISIBILITY_SECRET).setAutoCancel(true)
        .setTimeoutAfter(TimeUnit.HOURS.toMillis(1)).build())
    return true
}
