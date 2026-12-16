package com.anki.loomi.model

import androidx.compose.runtime.Immutable
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.time.LocalDate

/** 选择只包含来源、字段和日历日期，绝不携带备注或客户端拼接的数据。 */
@Immutable @Serializable
data class CycleCardSelection(
    @SerialName("couple_id") val coupleId: String,
    @SerialName("owner_id") val ownerId: String,
    val date: String,
    val fields: List<String>,
    @SerialName("offset_minutes") val offsetMinutes: Int,
) {
    override fun toString(): String = "CycleCardSelection(***)"
}

/** 卡片只允许白名单字段。展示内容按纯文本处理。 */
@Immutable @Serializable
data class CycleCardItem(val field: String, val value: String) {
    override fun toString(): String = "CycleCardItem(***)"
}

@Immutable @Serializable
data class CycleCard(
    @SerialName("owner_id") val ownerId: String,
    val date: String,
    val items: List<CycleCardItem>,
    val snapshot: Boolean,
) {
    override fun toString(): String = "CycleCard(***)"
}

/** 仅在当前聊天内存保留，不能保存到草稿、Room、SavedState 或分析日志。 */
@Immutable @Serializable
data class PendingCycleCard(val selection: CycleCardSelection, val card: CycleCard, val token: String) {
    override fun toString(): String = "PendingCycleCard(***)"
}

/** [clientMsgId] 在结果不明确时重试复用，附言与健康内容分开。 */
@Serializable
data class CycleCardSend(
    val selection: CycleCardSelection,
    val token: String,
    @SerialName("client_msg_id") val clientMsgId: String,
    @SerialName("content_md") val contentMd: String,
) {
    override fun toString(): String = "CycleCardSend(***)"
}

@Serializable
data class CycleCardQuery(@SerialName("couple_id") val coupleId: String, val ids: List<String>)

@Serializable
data class CycleCardBatch(val cards: Map<String, CycleCard> = emptyMap())

private val dailyCardLabels = mapOf(
    "period" to "经期", "flow" to "经量", "spotting" to "点滴出血", "pain" to "疼痛程度",
    "symptoms" to "症状", "mood" to "心情", "impact" to "生活影响",
)
private val forecastCardLabels = mapOf(
    "average_cycle" to "平均月经周期", "average_duration" to "平均经期",
    "expected" to "下次月经预测", "ovulation" to "预计排卵期", "fertile" to "预计易孕期",
)

/** 与日历共用术语说明，未知字段不按服务端提供的原始名称显示。 */
fun cycleCardLabel(field: String): String = dailyCardLabels[field] ?: forecastCardLabels[field] ?: "日历信息"

/** 绝不把私人备注或未选项送入卡片。服务端另按实际配对和授权核对。 */
fun CycleCardSelection.allowed(): Boolean {
    if (ownerId.isBlank() || coupleId.isBlank() || offsetMinutes !in -720..840) return false
    return validFields(date, fields)
}

private fun validFields(date: String, fields: List<String>): Boolean {
    if (fields.isEmpty() || fields.distinct().size != fields.size) return false
    if (date.isEmpty()) return fields.all { it in forecastCardLabels }
    return date.length == 10 && runCatching { LocalDate.parse(date) }.isSuccess && fields.all { it in dailyCardLabels }
}

/** 在进入聊天前验证服务端预览，不能增减用户选中的字段。 */
fun PendingCycleCard.matches(expected: CycleCardSelection): Boolean = expected.allowed() && selection == expected &&
    token.isNotBlank() && card.ownerId == expected.ownerId && card.date == expected.date &&
    card.items.size == expected.fields.size && card.items.map { it.field }.toSet() == expected.fields.toSet() &&
    card.items.all { it.value.isNotBlank() }

/** 读取时也只接受单一日期或单一统计组的已知字段，防止旧版误展示以后新增的隐私项。 */
fun CycleCard.allowed(): Boolean = ownerId.isNotBlank() && items.all { it.value.isNotBlank() } &&
    validFields(date, items.map { it.field })
