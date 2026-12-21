package com.anki.loomi.model

import androidx.compose.runtime.Immutable
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import kotlinx.serialization.Serializable

/** 手工输入的 WGS84 经度、纬度。只允许有限数值进入网络层。 */
@Serializable @Immutable
data class TravelPoint(val longitude: Double, val latitude: Double) {
    init { require(longitude in -180.0..180.0 && latitude in -90.0..90.0) }
    val coordinates: String get() = "$longitude,$latitude"
}

/** 通勤仅在相邻两站间有效，手工输入与本人采纳的估值均以分钟保存。 */
@Serializable @Immutable
data class TravelRide(val from: String, val minutes: Int) {
    init { require(from.isNotBlank() && minutes in 1..10080) }
}

@Serializable enum class TravelKind(val label: String) { Transport("交通"), Stay("住宿"), Sight("景点") }
@Serializable enum class TravelSource(val label: String) { Budget("预算"), Bill("流水"), Album("相册") }

/** 归档只存来源与稳定键，不复制受限内容。 */
@Serializable @Immutable
data class TravelRef(val source: TravelSource, val id: String) {
    init { require(id.isNotBlank()) }
}

/** 前台按权限临时解析的摘要，不可持久化。 */
@Immutable
data class TravelChoice(val ref: TravelRef, val label: String)

/** 起止为 Unix 秒，同一行程按创建时选定时区显示，跨区比较按绝对时间。 */
@Serializable @Immutable
data class TravelStop(
    val id: String, val title: String, val kind: TravelKind, val start: Long, val end: Long,
    val zone: String, val point: TravelPoint? = null, val ride: TravelRide? = null,
    val links: Set<TravelRef> = emptySet(),
) {
    val localStart: LocalDateTime get() = LocalDateTime.ofInstant(Instant.ofEpochSecond(start), ZoneId.of(zone))
    val localEnd: LocalDateTime get() = LocalDateTime.ofInstant(Instant.ofEpochSecond(end), ZoneId.of(zone))

    init {
        require(id.isNotBlank() && title.isNotBlank() && title.length <= 100 && end > start)
        require(localStart.year in 1..9999 && localEnd.year in 1..9999)
        require(links.count { it.source == TravelSource.Budget } <= 1)
    }
}

/** 同起点按稳定键排序，删除、移动或改地点后旧通勤值不套给其他路段。 */
fun sortedItinerary(rows: List<TravelStop>, moved: String? = null): List<TravelStop> {
    val sorted = rows.sortedWith(compareBy(TravelStop::start, TravelStop::id))
    return sorted.mapIndexed { i, row ->
        val from = row.ride?.from
        if (from != null && (from != sorted.getOrNull(i - 1)?.id || moved == row.id || moved == from))
            row.copy(ride = null) else row
    }
}
