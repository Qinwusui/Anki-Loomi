package com.anki.loomi.model

import java.time.LocalDate
import java.time.OffsetDateTime
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** 共享字段彼此独立，推算结果不隐含任何原始日期的访问权。 */
@Serializable
enum class CycleField(val wire: String, val label: String) {
    @SerialName("period") Period("period", "实际经期"),
    @SerialName("expected") Expected("expected", "下次月经预测"),
    @SerialName("ovulation") Ovulation("ovulation", "预计排卵期"),
    @SerialName("fertile") Fertile("fertile", "预计易孕期"),
    @SerialName("flow") Flow("flow", "经量"),
    @SerialName("spotting") Spotting("spotting", "点滴出血"),
    @SerialName("pain") Pain("pain", "疼痛程度"),
    @SerialName("symptoms") Symptoms("symptoms", "症状"),
    @SerialName("mood") Mood("mood", "心情"),
    @SerialName("impact") Impact("impact", "生活影响"),
    @SerialName("note") Note("note", "私人备注"),
}

/** 固定起始日和滚动窗口分开编码，避免下次打开设置时重置原授权。 */
@Serializable
enum class CycleHistory(val wire: String, val label: String) {
    @SerialName("since") Since("since", "从今天起"),
    @SerialName("last3") Last3("last3", "最近 3 个月"),
    @SerialName("last6") Last6("last6", "最近 6 个月"),
    @SerialName("all") All("all", "全部历史"),
    @SerialName("custom") Custom("custom", "自选起始日"),
}

/** [start] 仅用于固定起始日，[offsetMinutes] 记录授权时本地相对 UTC 的分钟偏移。 */
@Serializable
data class CycleScope(
    val fields: List<CycleField>,
    val history: CycleHistory,
    val start: String,
    @SerialName("offset_minutes") val offsetMinutes: Int,
)

/** 只是新授权的草稿，用户确认保存前不会共享。 */
fun defaultCycleScope(today: LocalDate): CycleScope = CycleScope(
    listOf(CycleField.Period, CycleField.Expected), CycleHistory.Since, today.toString(),
    OffsetDateTime.now().offset.totalSeconds / 60,
)

/** 返回含首日的最早可见日期。滚动月份按自然月计算并校正月末。 */
fun CycleScope.visibleFrom(today: LocalDate): LocalDate? = when (history) {
    CycleHistory.Since, CycleHistory.Custom -> LocalDate.parse(start)
    CycleHistory.Last3 -> today.minusMonths(3)
    CycleHistory.Last6 -> today.minusMonths(6)
    CycleHistory.All -> null
}

/** 首次授权、扩大历史、滚动改固定或时区变化时独立确认备注。 */
fun CycleScope.needsNoteConfirmation(previous: CycleScope?, today: LocalDate): Boolean {
    if (CycleField.Note !in fields) return false
    if (previous == null || CycleField.Note !in previous.fields || previous.offsetMinutes != offsetMinutes) return true
    val old = previous.visibleFrom(today) ?: return false
    val next = visibleFrom(today) ?: return true
    val wasRolling = previous.history == CycleHistory.Last3 || previous.history == CycleHistory.Last6
    val fixed = history == CycleHistory.Since || history == CycleHistory.Custom
    return next < old || (wasRolling && fixed)
}
