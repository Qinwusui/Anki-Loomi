package com.anki.loomi.anniversary

import com.anki.loomi.model.CycleField
import com.anki.loomi.model.PartnerCycle
import java.time.DateTimeException
import java.time.LocalDate

/** 仅用当前授权窗口内的实际经期。空起点代表全部历史，进行中的记录必须有可见终点。 */
internal fun PartnerCycle.periodDays(from: LocalDate, through: LocalDate): List<LocalDate> {
    if (!authorized || CycleField.Period !in fields) return emptyList()
    return try {
        val lower = if (visibleFrom.isEmpty()) from else maxOf(LocalDate.parse(visibleFrom), from)
        val upper = if (visibleThrough.isEmpty()) through else minOf(LocalDate.parse(visibleThrough), through)
        buildSet {
            for (period in periods) {
                if (period.end.isEmpty() && visibleThrough.isEmpty()) continue
                var date = maxOf(lower, LocalDate.parse(period.start))
                val end = if (period.end.isEmpty()) upper else minOf(upper, LocalDate.parse(period.end))
                while (date <= end) {
                    add(date)
                    date = date.plusDays(1)
                }
            }
        }.sorted()
    } catch (_: DateTimeException) { emptyList() }
}
