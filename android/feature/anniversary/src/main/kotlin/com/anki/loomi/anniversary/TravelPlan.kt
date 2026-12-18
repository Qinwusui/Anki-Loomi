package com.anki.loomi.anniversary

import androidx.compose.runtime.Immutable
import com.anki.loomi.model.*
import java.time.DateTimeException
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.ResolverStyle
import java.util.Locale

/** 收藏转入只生成预览，用户可以修改时间和类型或直接取消。 */
fun travelPreview(title: String, day: LocalDate, zone: String = ZoneId.systemDefault().id): TravelDraft =
    TravelDraft(messageKey(), title, day.toString(), "09:00", "10:00", zone)

private val clockFormat = DateTimeFormatter.ofPattern("HH:mm", Locale.ROOT).withResolverStyle(ResolverStyle.STRICT)

/** 草稿不持有任何账本或相册摘要。空结束日且结束时间较早时视为次日。 */
@Immutable
data class TravelDraft(
    val id: String, val title: String, val date: String, val start: String, val end: String, val zone: String,
    val kind: TravelKind = TravelKind.Sight, val point: String = "", val until: String = "",
) {
    /** 遇到夏令时空缺或歧义要求明确偏移，不擅自跳时。 */
    fun stop(): TravelStop? {
        return try {
            val day = LocalDate.parse(date.trim())
            val timezone = ZoneId.of(zone.trim())
            val from = LocalTime.parse(start.trim(), clockFormat)
            val to = LocalTime.parse(end.trim(), clockFormat)
            val last = when {
                until.isNotBlank() -> LocalDate.parse(until.trim())
                to < from -> day.plusDays(1)
                else -> day
            }
            val a = day.atTime(from)
            val b = last.atTime(to)
            val location = if (point.isBlank()) null else {
                val parts = point.replace('，', ',').split(',')
                require(parts.size == 2)
                TravelPoint(parts[0].trim().toDouble(), parts[1].trim().toDouble())
            }
            TravelStop(id, title.trim(), kind,
                a.toEpochSecond(timezone.rules.getValidOffsets(a).singleOrNull() ?: return null),
                b.toEpochSecond(timezone.rules.getValidOffsets(b).singleOrNull() ?: return null), timezone.id, location)
        } catch (_: DateTimeException) { null }
        catch (_: IllegalArgumentException) { null }
    }
}

/** 回填跨多日住宿和手工地点。 */
internal fun TravelStop.draft(): TravelDraft = TravelDraft(id, title, localStart.toLocalDate().toString(),
    localStart.format(clockFormat), localEnd.format(clockFormat), zone, kind, point?.coordinates.orEmpty(),
    if (localEnd.toLocalDate() == localStart.toLocalDate()) "" else localEnd.toLocalDate().toString())

/** 同起点按稳定键排序，删除、移动或改地点后旧通勤值不套给其他路段。 */
internal fun itinerary(rows: List<TravelStop>, moved: String? = null): List<TravelStop> {
    val sorted = rows.sortedWith(compareBy(TravelStop::start, TravelStop::id))
    return sorted.mapIndexed { i, row ->
        val from = row.ride?.from
        if (from != null && (from != sorted.getOrNull(i - 1)?.id || moved == row.id || moved == from))
            row.copy(ride = null) else row
    }
}

/** 一次扫描按开始时刻排序的半开区间。维护最晚结束项，确保嵌套和相邻冲突都能标出。 */
internal fun conflicts(rows: List<TravelStop>): Set<String> = buildSet {
    var latest: TravelStop? = null
    for ((index, row) in rows.withIndex()) {
        val other = latest
        if (other != null && other.end > row.start) {
            add(row.id)
            add(other.id)
        }
        if (other == null || other.end < row.end) latest = row
        val ride = row.ride ?: continue
        val previous = rows.getOrNull(index - 1) ?: continue
        if (previous.end + ride.minutes * 60L > row.start) {
            add(previous.id)
            add(row.id)
        }
    }
}
