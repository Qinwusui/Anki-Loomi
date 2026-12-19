package com.anki.loomi.model

import androidx.compose.runtime.Immutable
import kotlinx.serialization.Serializable
import java.time.DateTimeException
import java.time.Instant
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.ZonedDateTime
import java.time.temporal.ChronoUnit

/** 类型只决定显示，重复规则可独立配置。 */
@Serializable enum class PlanKind(val label: String) { Event("日程"), Shift("排班"), Leave("休假") }
@Serializable enum class Rhythm(val label: String) {
    Once("单次"), Weekdays("周一至五"), Weekly("每周"), Monthly("每月"), Rotation("轮班")
}
@Serializable enum class PlanStatus(val label: String) {
    Private("仅自己"), Pending("等待接受"), Accepted("双方已加入"), Declined("已拒绝")
}
@Serializable enum class PlanAction { Save, Invite, Accept, Decline, Withdraw, Delete }

/** [anchor] 永远是源时区原期次的日期。空 [date] 表示取消。 */
@Immutable @Serializable
data class DayChange(val anchor: String, val date: String = "", val start: String = "", val end: String = "")

/** 时间均取源时区的本地时刻，结束早于或等于开始时跨到次日。轮班从首日按 1 上班、0 休息循环。 */
@Immutable @Serializable
data class Plan(
    val title: String, val date: String, val start: String, val end: String, val zone: String,
    val kind: PlanKind = PlanKind.Event, val rhythm: Rhythm = Rhythm.Once,
    val rotation: String = "", val changes: List<DayChange> = emptyList(),
)

/** revision 为零代表尚未上传。邀请和应答使用同一事件及版本，禁止由客户端指定收件人。 */
@Immutable @Serializable
data class CalendarItem(val id: String, val owner: String, val revision: Long, val status: PlanStatus, val plan: Plan)
@Immutable @Serializable
data class CalendarBook(val couple: String, val items: List<CalendarItem>)
@Immutable @Serializable
data class CalendarChange(
    val couple: String, val id: String, val revision: Long, val action: PlanAction, val plan: Plan? = null,
)

/** 本机准点提醒与提前分钟互斥。旧数据缺少 atStart 时仍按原语义，零分钟关闭。 */
@Immutable @Serializable
data class PersonalPlan(val item: CalendarItem, val minutes: Int = 0, val delivered: List<String> = emptyList(),
    val atStart: Boolean = false)

/** 显示时区中的半开区间。 */
@Immutable
data class Occurrence(val anchor: LocalDate, val start: ZonedDateTime, val end: ZonedDateTime)

/** 不从首期向后逐日展开，月底始终用原始日号。 */
private fun Plan.matches(origin: LocalDate, date: LocalDate): Boolean = date >= origin && when (rhythm) {
    Rhythm.Once -> date == origin
    Rhythm.Weekdays -> date.dayOfWeek.value <= 5
    Rhythm.Weekly -> date.dayOfWeek == origin.dayOfWeek
    Rhythm.Monthly -> date.dayOfMonth == minOf(origin.dayOfMonth, date.lengthOfMonth())
    Rhythm.Rotation -> rotation[(ChronoUnit.DAYS.between(origin, date) % rotation.length).toInt()] == '1'
}

private fun String.isMinute(): Boolean = length == 5 && LocalTime.parse(this).toString() == this
private fun String.isDay(): Boolean = length == 10 && LocalDate.parse(this).year in 1900..9999

/** 校验导入、编辑和网络数据。规则变更时不能悄然丢掉旧例外。 */
fun Plan.valid(): Boolean = try {
    title.isNotBlank() && title.trim() == title && title.length <= 80 && title.none(Char::isISOControl) &&
        date.isDay() && start.isMinute() && end.isMinute() && zone in ZoneId.getAvailableZoneIds() &&
        (if (rhythm == Rhythm.Rotation) rotation.length in 1..90 && '1' in rotation && rotation.all { it in "01" }
        else rotation.isEmpty()) && changes.size <= 366 && changes.distinctBy { it.anchor }.size == changes.size &&
        changes.all {
            it.anchor.isDay() && matches(LocalDate.parse(date), LocalDate.parse(it.anchor)) &&
                (if (it.date.isEmpty()) it.start.isEmpty() && it.end.isEmpty()
                else it.date.isDay() && it.start.isMinute() && it.end.isMinute())
        }
} catch (_: DateTimeException) { false }

/** 先在源时区生成起止，再以瞬间裁剪显示窗口。夏令时缺口向前顺延，避免倒置区间。 */
fun Plan.occurrences(from: LocalDate, through: LocalDate, display: ZoneId): List<Occurrence> {
    require(ChronoUnit.DAYS.between(from, through) in 0..366)
    val source = ZoneId.of(zone)
    val origin = LocalDate.parse(date)
    val lower = from.atStartOfDay(display).toInstant()
    val upper = through.plusDays(1).atStartOfDay(display).toInstant()
    val results = mutableListOf<Occurrence>()
    fun append(anchor: LocalDate, day: LocalDate, begin: String, finish: String) {
        val local = day.atTime(LocalTime.parse(begin))
        val stop = day.plusDays(if (finish <= begin) 1 else 0).atTime(LocalTime.parse(finish))
        val first = local.atZone(source)
        val last = stop.atZone(source).takeIf { it > first } ?: first.plusMinutes(ChronoUnit.MINUTES.between(local, stop))
        if (first.toInstant() < upper && last.toInstant() > lower) {
            results.add(Occurrence(anchor, first.withZoneSameInstant(display), last.withZoneSameInstant(display)))
        }
    }
    val replaced = changes.mapTo(hashSetOf()) { it.anchor }
    var day = maxOf(origin, lower.atZone(source).toLocalDate().minusDays(2))
    val stop = upper.atZone(source).toLocalDate()
    while (day <= stop) {
        if (matches(origin, day) && day.toString() !in replaced) append(day, day, start, end)
        day = day.plusDays(1)
    }
    // 改期可跨越任意月份，按新日期纳入窗口，不受原日期是否落在窗口内的限制。
    changes.filter { it.date.isNotEmpty() }.forEach {
        append(LocalDate.parse(it.anchor), LocalDate.parse(it.date), it.start, it.end)
    }
    return results.sortedBy { it.start.toInstant() }
}

/** 提前提醒只在开始前投递。准点提醒允许系统调度延迟到本次安排结束前。 */
fun PersonalPlan.due(now: Instant): LocalDate? = dueAnchors(now).firstOrNull()

/** 一次检查覆盖提醒窗口内的所有期次，包含同一日程的多个改期。 */
fun PersonalPlan.dueAnchors(now: Instant): List<LocalDate> {
    if (if (atStart) minutes != 0 else minutes !in 1..10080) return emptyList()
    val zone = ZoneId.of(item.plan.zone)
    val day = now.atZone(zone).toLocalDate()
    return item.plan.occurrences(day, day.plusDays(8), zone).filter {
        val start = it.start.toInstant()
        val due = if (atStart) now >= start && now < it.end.toInstant()
            else now < start && now >= start.minusSeconds(minutes * 60L)
        due && it.anchor.toString() !in delivered
    }.map { it.anchor }
}
