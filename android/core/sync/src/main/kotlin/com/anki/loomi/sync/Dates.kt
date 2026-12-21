package com.anki.loomi.sync

import android.Manifest
import androidx.core.content.edit
import android.app.*
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import androidx.work.WorkerParameters
import com.anki.loomi.model.*
import com.nlf.calendar.Lunar
import com.nlf.calendar.Solar
import kotlinx.coroutines.flow.first
import java.time.LocalDate
import java.time.temporal.ChronoUnit

/** 只传递归属，不在系统通知或桌面动作中保存日期、标题或令牌。 */
const val DATE_TARGET: String = "com.anki.loomi.DATE_TARGET"

/** 复用当前宿主，保留主页面和聊天通知原有的启动路径。 */
fun dateIntent(launch: Intent, owner: String): Intent = launch
    .setAction(DATE_TARGET)
    .addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_SINGLE_TOP)
    .putExtra(DATE_TARGET, owner)

val offsets: List<Int> = listOf(7, 3, 1, 0)

/** 枚举真实公历日，正确跨过小月、春节和闰月，闰月不重复提醒。 */
fun anniversaryDays(entry: Entry, today: LocalDate): Long? {
    if (entry.calendarType == "lunar") {
        require(entry.lunarMonth in 1..12 && entry.lunarDay in 1..30)
        val start = Solar.fromYmd(today.year, today.monthValue, today.dayOfMonth).lunar.year
        for (year in start..start + 12) {
            val solar = try { Lunar.fromYmd(year, entry.lunarMonth, entry.lunarDay).solar }
                catch (_: IllegalArgumentException) { continue }
            val date = LocalDate.of(solar.year, solar.month, solar.day)
            if (!date.isBefore(today)) return ChronoUnit.DAYS.between(today, date)
        }
        return null
    }
    val origin = LocalDate.parse(entry.dateStr)
    var year = maxOf(today.year, origin.year)
    while (true) {
        val date = origin.withYear(year++)
        if (date.dayOfMonth == origin.dayOfMonth && !date.isBefore(today))
            return ChronoUnit.DAYS.between(today, date)
    }
}

fun loveDate(pair: Couple): Entry? = pair.loveStartDate.takeIf { it.isNotBlank() }?.let {
    Entry("love", title = "恋爱纪念日", dateStr = it, calendarType = "gregorian")
}

fun due(entry: Entry, today: LocalDate): Long? {
    val days = anniversaryDays(entry, today) ?: return null
    val selected = if (entry.remindDaysJson.isBlank() || entry.remindDaysJson == "null") offsets
        else codec.decodeFromString<List<Int>>(entry.remindDaysJson)
    return days.takeIf { it.toInt() in selected }
}

/** 同一天用相同通知 ID 和本地投递标记去重。 */
class ReminderWorker(context: Context, params: WorkerParameters) : LoomiWorker(context, params) {
    override suspend fun execute() {
        val context = applicationContext
        if (context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED &&
            android.os.Build.VERSION.SDK_INT >= 33) return
        val member = sync.member.value.takeIf { it.paired } ?: sync.refresh()
        if (!member.paired) return
        val login = api.sessions.first()?.takeIf { it.user.id == member.uid } ?: return
        val owner = "${member.key}/${member.pair.status}"
        val archive = sync.archive()
        safely { sync.saveDates(member.key, api.anniversaries()) }
        val entries = archive.anniversaries(member.key).orEmpty() + listOfNotNull(loveDate(member.pair))
        val manager = context.getSystemService(NotificationManager::class.java)
        val prefs = context.getSharedPreferences("reminded", Context.MODE_PRIVATE)
        val today = LocalDate.now()
        manager.createNotificationChannel(NotificationChannel("dates", "纪念日", NotificationManager.IMPORTANCE_DEFAULT))
        entries.forEach { entry ->
            safely {
                val days = due(entry, today) ?: return@safely
                val id = member.key + entry.id
                if (prefs.getLong(id, -1) == today.toEpochDay()) return@safely
                if (sync.member.value.key != member.key || !sync.member.value.paired) return@safely
                val launch = context.packageManager.getLaunchIntentForPackage(context.packageName) ?: return@safely
                val open = PendingIntent.getActivity(context, id.hashCode(), dateIntent(launch, member.key),
                    PendingIntent.FLAG_IMMUTABLE or PendingIntent.FLAG_UPDATE_CURRENT)
                val notification = Notification.Builder(context, "dates")
                    .setContentIntent(open).setAutoCancel(true)
                    .setSmallIcon(android.R.drawable.ic_menu_today).setContentTitle(entry.title)
                    .setContentText(if (days == 0L) "纪念日就在今天" else "还有 $days 天")
                    .setVisibility(Notification.VISIBILITY_PRIVATE).build()
                val active = api.sessions.first()
                if (active?.sessionId != login.sessionId || active.user.id != member.uid ||
                    sync.member.value.key != member.key || !sync.member.value.paired) return@safely
                if (PrivateNotices.postDate(context, login.sessionId, owner, id.hashCode(), notification)) {
                    prefs.edit { putLong(id, today.toEpochDay()) }
                }
            }
        }
    }
}
