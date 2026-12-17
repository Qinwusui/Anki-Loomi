package com.anki.loomi.model

import java.time.DateTimeException
import java.time.Instant
import java.time.LocalDate
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.ResolverStyle
import java.util.Locale

/** 聊天、票据和账本统一用设备本地时间展示，存储继续使用 Unix 秒。 */
private val ledgerFormat = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss", Locale.ROOT)
    .withResolverStyle(ResolverStyle.STRICT)

/** 缺失时间戳不显示为 1970 年。 */
fun Long.ledgerTime(zone: ZoneId = ZoneId.systemDefault()): String =
    if (this > 0) Instant.ofEpochSecond(this).atZone(zone).format(ledgerFormat) else "未记录"

/** 只有日期的旧草稿沿用原时分秒。拒绝非法日期及夏令时跳过的本地时间。 */
fun String.ledgerSeconds(zone: ZoneId, original: Long? = null): Long? = try {
    val local = if (length == 10 && original != null) {
        LocalDate.parse(this).atTime(Instant.ofEpochSecond(original).atZone(zone).toLocalTime())
    } else LocalDateTime.parse(this, ledgerFormat)
    val offset = original?.let { Instant.ofEpochSecond(it).atZone(zone).offset }
    val offsets = zone.rules.getValidOffsets(local)
    val chosen = offset?.takeIf { it in offsets } ?: offsets.firstOrNull()
    chosen?.let { local.toEpochSecond(it) }?.takeIf { local.year in 1970..9999 && it > 0 }
} catch (_: DateTimeException) {
    null
}
