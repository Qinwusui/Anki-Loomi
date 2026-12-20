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
        // 独立失败边界，聊天服务缺失不阻塞生活提醒。
        safely { sync.markers.check(session) }
        sync.checkPlanReminders(session)
        sync.checkTodoReminders(session)
    }
}

/** 配对锁内只发一次合并通知。拒绝权限时不写投递记录，仍可预约其他未来提醒。 */
internal fun deliverPlanReminders(rows: List<PersonalPlan>, now: Instant,
    notify: (Int) -> Boolean): List<PersonalPlan> {
    val due = rows.map { it.dueAnchors(now) }
    val count = due.sumOf { it.size }
    if (count == 0 || !notify(count)) return rows
    return rows.mapIndexed { index, row ->
        if (due[index].isEmpty()) row
        // 允许 366 条改期集中到同一周，同时保留本周全部自然期次。
        else row.copy(delivered = (row.delivered + due[index].map { it.toString() }).takeLast(400))
    }
}

/** 只按未来的提醒时间排序，已到期但无法投递的项不能阻塞其他任务。 */
internal fun nextPlanReminder(rows: List<PersonalPlan>, now: Instant): Instant? =
    rows.filter { it.minutes > 0 || it.atStart }.mapNotNull { row ->
        val zone = ZoneId.of(row.item.plan.zone)
        val day = now.atZone(zone).toLocalDate()
        row.item.plan.occurrences(day, day.plusDays(40), zone).firstOrNull {
            it.start.toInstant().minusSeconds(row.minutes * 60L) > now && it.anchor.toString() !in row.delivered
        }?.start?.toInstant()?.minusSeconds(row.minutes * 60L)
    }.minOrNull()

/** 为最近一项预约一次性任务，定期巡检同时覆盖更远的事件。 */
fun queuePlanReminder(context: Context, rows: List<PersonalPlan>, now: Instant): Unit {
    val next = nextPlanReminder(rows, now) ?: return
    val delay = next.toEpochMilli() - now.toEpochMilli()
    val request = OneTimeWorkRequestBuilder<CalendarWorker>().setInitialDelay(delay, TimeUnit.MILLISECONDS).build()
    WorkManager.getInstance(context).enqueueUniqueWork("loomi.calendar.next", ExistingWorkPolicy.REPLACE, request)
}

/** 关闭通知时仍可在应用内查看安排，锁屏不显示标题。 */
internal fun notifyCalendar(context: Context, count: Int, todos: Boolean = false): Boolean {
    val manager = context.getSystemService(NotificationManager::class.java)
    val channel = "calendar"
    if (!manager.areNotificationsEnabled() || manager.getNotificationChannel(channel)?.importance == NotificationManager.IMPORTANCE_NONE ||
        (Build.VERSION.SDK_INT >= 33 && context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) !=
            PackageManager.PERMISSION_GRANTED)) return false
    manager.createNotificationChannel(NotificationChannel(channel, "生活日程", NotificationManager.IMPORTANCE_DEFAULT))
    PrivateNotices.post(context, if (todos) 9105 else 9104, Notification.Builder(context, channel)
        .setSmallIcon(android.R.drawable.ic_menu_today).setContentTitle(if (todos) "恋屿 · 待办提醒" else "恋屿 · 日程提醒")
        .setContentText(if (todos) "有 $count 项待办即将截止，请到生活待办查看" else "有 $count 项日程提醒，请到生活日历查看")
        .setVisibility(Notification.VISIBILITY_SECRET).setAutoCancel(true)
        .setTimeoutAfter(TimeUnit.HOURS.toMillis(1)).build())
    return true
}
