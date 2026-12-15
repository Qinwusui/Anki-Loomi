package com.anki.loomi.home

import androidx.compose.material3.SelectableDates
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset

/** Material3 日历以 UTC 零点毫秒表示日期，转换时固定使用 UTC 防止时区偏移一天。 */
internal fun dateToPickerMillis(date: LocalDate): Long =
    date.atStartOfDay(ZoneOffset.UTC).toInstant().toEpochMilli()

internal fun pickerMillisToDate(millis: Long): LocalDate =
    Instant.ofEpochMilli(millis).atZone(ZoneOffset.UTC).toLocalDate()

/** 约定下次见面：新约定默认今天，已有未来日期保留，过期/非法日期自动替换为今天。 */
internal fun initialMeetingDate(saved: String, today: LocalDate): LocalDate {
    val parsed = runCatching { LocalDate.parse(saved.trim()) }.getOrNull()
    return if (parsed != null && !parsed.isBefore(today)) parsed else today
}

/** 时光胶囊：解锁日默认明天，已有合法未来日期保留，今天/过去/非法日期自动替换为明天。 */
internal fun initialCapsuleDate(saved: String, today: LocalDate): LocalDate {
    val parsed = runCatching { LocalDate.parse(saved.trim()) }.getOrNull()
    val tomorrow = today.plusDays(1)
    return if (parsed != null && parsed.isAfter(today)) parsed else tomorrow
}

internal fun displayDate(date: LocalDate): String {
    val weekdays = listOf("周一", "周二", "周三", "周四", "周五", "周六", "周日")
    return "${date.year}年${date.monthValue}月${date.dayOfMonth}日 ${weekdays[date.dayOfWeek.value - 1]}"
}

internal fun parseDateOrNull(value: String): LocalDate? =
    runCatching { LocalDate.parse(value.trim()) }.getOrNull()

/** 日历只允许选择起选日之后的日期，保证见面约定与胶囊解锁日不会落入过去。 */
internal class FromDateSelectableDates(private val minDate: LocalDate) : SelectableDates {
    override fun isSelectableDate(utcTimeMillis: Long): Boolean =
        !pickerMillisToDate(utcTimeMillis).isBefore(minDate)

    override fun isSelectableYear(year: Int): Boolean = year >= minDate.year
}
