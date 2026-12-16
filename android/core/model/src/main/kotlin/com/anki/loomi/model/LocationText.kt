package com.anki.loomi.model

import java.util.Locale
import kotlin.math.asin
import kotlin.math.cos
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlin.math.sqrt

/** 解析服务端存储的每日一问答案快照；非法 JSON 返回空快照，避免旧消息阻断时间线。 */
fun quotedQuestion(id: String?, title: String?, answersJson: String?): QuotedQuestion? {
    val questionId = id.orEmpty()
    if (questionId.isBlank()) return null
    val answers = runCatching {
        codec.decodeFromString<List<QuotedAnswer>>(answersJson.orEmpty())
    }.getOrDefault(emptyList())
    return QuotedQuestion(questionId, title.orEmpty(), answers)
}

/** 将双方答案 JSON 编码回协议字段。 */
fun encodeQuotedAnswers(answers: List<QuotedAnswer>): String =
    codec.encodeToString(answers)

/** 两点大圆距离，单位米；纯函数以便 JVM 单测。 */
fun distanceMeters(lat1: Double, lon1: Double, lat2: Double, lon2: Double): Double {
    val earthRadius = 6_371_000.0
    val dLat = Math.toRadians(lat2 - lat1)
    val dLon = Math.toRadians(lon2 - lon1)
    val a = sin(dLat / 2).pow(2) +
        cos(Math.toRadians(lat1)) * cos(Math.toRadians(lat2)) * sin(dLon / 2).pow(2)
    return 2 * earthRadius * asin(sqrt(a.coerceIn(0.0, 1.0)))
}

/** 城市展示：缺失坐标视为未共享，有坐标但反查失败明确显示城市未知。 */
fun cityLabel(presence: Presence?): String = when {
    presence == null -> "未共享"
    presence.locationMode != "city" && (presence.latitude == null || presence.longitude == null) -> "未共享"
    presence.city.isBlank() -> "城市未知"
    else -> presence.city
}

/** 天气展示包含温度；未开启天气共享时显示未共享。 */
fun weatherLabel(presence: Presence?): String {
    if (presence == null || presence.weatherSummary.isBlank()) return "天气未共享"
    return "${presence.weatherSummary} ${presence.tempC.roundToInt()}°"
}

/** 双方直线距离文案：精细定位分档；粗定位按精度取整并保留「约」。 */
fun distanceLabel(my: Presence?, partner: Presence?): String {
    val myLat = my?.latitude
    val myLon = my?.longitude
    val otherLat = partner?.latitude
    val otherLon = partner?.longitude
    if (myLat == null || myLon == null || otherLat == null || otherLon == null) return "距离未共享"
    val meters = distanceMeters(myLat, myLon, otherLat, otherLon)
    val accuracy = maxOf(my.locationAccuracy, partner.locationAccuracy).coerceAtLeast(0.0)
    val km = meters / 1000.0
    return when {
        accuracy >= 1000.0 -> "相距约 ${km.roundToInt().coerceAtLeast(1)} km"
        accuracy >= 100.0 -> "相距约 ${(km * 10).roundToInt() / 10.0} km"
        meters < 1000.0 -> "相距约 ${(meters / 10).roundToInt() * 10} 米"
        km < 100.0 -> "相距约 ${String.format(Locale.US, "%.1f", km)} km"
        else -> "相距约 ${km.roundToInt()} km"
    }
}
