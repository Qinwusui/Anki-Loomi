package com.anki.loomi.model

import java.time.LocalDate
import java.time.format.DateTimeParseException
import java.time.temporal.ChronoUnit
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * 一次实际经期，以当地日历日期记录，不转成时间戳。
 * @property start 开始日，格式为 yyyy-MM-dd。
 * @property end 结束日，计入经期。仅最近一次可留空，表示仍在进行。
 */
@Serializable
data class CyclePeriod(val start: String, val end: String = "")

/**
 * 本人每日记录。点滴出血或其他单日记录不会创建经期。
 * @property date 当地日期，格式为 yyyy-MM-dd。
 * @property flow 当日经量。
 * @property spotting 当日是否有点滴出血。
 * @property pain 自述疼痛程度，0 到 10，空值代表未填写。
 * @property symptoms 自述症状，最多 20 项。
 * @property mood 当日心情。
 * @property note 私人备注，最多 1000 个字符。
 * @property impact 对日常生活的影响。
 */
@Serializable
data class CycleDay(
    val date: String,
    val flow: String = "",
    val spotting: Boolean = false,
    val pain: Int? = null,
    val symptoms: List<String> = emptyList(),
    val mood: String = "",
    val note: String = "",
    val impact: String = "",
)

/**
 * 本人读取的记录及授权状态。
 * @property revision 服务端版本号，首次记录前为 0。
 * @property periods 实际经期。
 * @property days 每日记录原件，服务端另按授权生成只读视图。
 * @property paused 是否暂停推算。
 * @property sharing 是否已授权当前伴侣查看日期。
 */
@Serializable
data class CycleBook(
    val revision: Long = 0,
    val periods: List<CyclePeriod> = emptyList(),
    val days: List<CycleDay> = emptyList(),
    val paused: Boolean = false,
    val sharing: Boolean = false,
    val scope: CycleScope? = null,
)

/**
 * 本人全量更新。所有字段必传，避免省略空列表与 false。授权独立更新。
 * @property ownerId 预期账号，供服务端与当前登录身份核对。
 * @property revision 编辑前的版本号。
 * @property periods 保存后的全部经期。
 * @property days 保存后的全部每日记录。
 * @property paused 是否暂停推算。
 */
@Serializable
data class CycleUpdate(
    @SerialName("owner_id") val ownerId: String,
    val revision: Long,
    val periods: List<CyclePeriod>,
    val days: List<CycleDay>,
    val paused: Boolean,
)

/**
 * 仅修改当前关系下的授权。
 * @property ownerId 发起操作的本人账号。
 * @property coupleId 确认授权时的关系标识。
 * @property revision 确认时的记录版本。
 * @property enabled 是否允许伴侣查看。
 */
@Serializable
data class ShareCycle(
    @SerialName("owner_id") val ownerId: String,
    @SerialName("couple_id") val coupleId: String,
    val revision: Long,
    val enabled: Boolean,
    val scope: CycleScope? = null,
    @SerialName("notes_confirmed") val notesConfirmed: Boolean = false,
)

/**
 * 伴侣只读数据。未授权时不显示任何内容。
 * @property authorized 是否获本人授权。
 * @property periods 共享的实际经期。
 * @property predictionAllowed 是否允许显示预计下次开始日期。
 */
@Serializable
data class PartnerCycle(
    val authorized: Boolean = false,
    val periods: List<CyclePeriod> = emptyList(),
    @SerialName("prediction_allowed") val predictionAllowed: Boolean = false,
    val fields: List<CycleField> = emptyList(),
    val days: List<CycleDay> = emptyList(),
    val expected: CyclePeriod? = null,
    val ovulation: CyclePeriod? = null,
    val fertile: CyclePeriod? = null,
    @SerialName("clipped_start") val clippedStart: Boolean = false,
    @SerialName("visible_from") val visibleFrom: String = "",
    @SerialName("visible_through") val visibleThrough: String = "",
)

/** 当地日期闭区间，包含首日 [start] 与末日 [end]。 */
data class DayRange(val start: LocalDate, val end: LocalDate)

/**
 * 实际记录统计与日历估算。缺少样本的平均值以及不可用的范围均为空。
 * @property averageLength 最近至多 6 个开始日间隔的平均天数。
 * @property averageDuration 最近至多 6 次已结束经期的平均天数。
 * @property intervals 本次统计采用的开始日间隔，按时间从早到晚排列。
 * @property expected 根据最后一次开始日推算的下一次开始日期范围。
 * @property ovulation 预计排卵范围。
 * @property fertile 可能易孕范围，不可据此避孕。
 * @property reason 无法推算或只显示部分结果时的说明。
 */
data class CycleStats(
    val averageLength: Double?,
    val averageDuration: Double?,
    val intervals: List<Int>,
    val expected: DayRange?,
    val ovulation: DayRange?,
    val fertile: DayRange?,
    val reason: String,
)

/** 将协议日期严格解析为正年份的日历日期。异常文本可能包含原始输入，不向外传递。 */
private fun String.cycleDate(): LocalDate? {
    if (length != 10) return null
    return try {
        LocalDate.parse(this).takeIf { it.year > 0 }
    } catch (_: DateTimeParseException) {
        null
    }
}

/** 校验后的实际开始日和可选结束日，未结束时不填充推测的结束日。 */
private data class RecordedPeriod(val start: LocalDate, val end: LocalDate?)

/** 按开始日排序后一次校验所有经期。任一条异常时通过 [invalid] 返回无隐私内容的提示。 */
private inline fun checkedPeriods(
    periods: List<CyclePeriod>,
    today: LocalDate,
    invalid: (String) -> Nothing,
): List<RecordedPeriod> {
    val sorted = ArrayList<RecordedPeriod>(periods.size)
    for (period in periods.sortedBy { it.start }) {
        val start = period.start.cycleDate() ?: invalid("请填写有效的开始日期")
        val end = if (period.end.isEmpty()) null else period.end.cycleDate() ?: invalid("请填写有效的结束日期")
        if (start > today || (end != null && end > today)) invalid("开始日期和结束日期不能晚于今天")
        if (end != null && end < start) invalid("结束日期不能早于开始日期")
        if (sorted.isNotEmpty()) {
            val previousEnd = sorted.last().end ?: invalid("请先填写上一次的结束日期")
            if (start <= previousEnd) invalid("两次记录的日期有重叠，请核对")
        }
        sorted.add(RecordedPeriod(start, end))
    }
    return sorted
}

/** 与服务端按 Unicode 码点计数的文本上限保持一致。 */
private fun String.tooLong(limit: Int): Boolean = codePointCount(0, length) > limit

/**
 * 校验本人保存的 [periods] 和 [days]，以当地 [today] 为最晚日期。
 * @return 首个可直接展示的问题，无问题时返回 null。实际经期长短不限制保存。
 */
fun cycleError(periods: List<CyclePeriod>, days: List<CycleDay>, today: LocalDate): String? {
    checkedPeriods(periods, today) { return it }
    val dates = HashSet<LocalDate>()
    for (day in days) {
        val date = day.date.cycleDate() ?: return "请填写有效的日期"
        if (date > today) return "每日记录不能晚于今天"
        if (!dates.add(date)) return "同一天只能有一条每日记录"
        if (day.pain != null && day.pain !in 0..10) return "疼痛程度请填写 0 到 10 之间的数字"
        if (day.symptoms.size > 20) return "每天最多记录 20 项症状"
        if (day.note.tooLong(1000)) return "备注最多填写 1000 个字"
        if (day.flow.tooLong(40) || day.mood.tooLong(40) || day.impact.tooLong(40) ||
            day.symptoms.any { it.tooLong(40) }
        ) return "除备注外，每项最多填写 40 个字"
    }
    return null
}

/** 每类统计最多纳入最近六个样本，避免早期记录长期影响近期范围。 */
private const val SAMPLE_SIZE = 6

/**
 * 以 [today] 为观察日，仅用 [periods] 的实际开始日估算下一次范围。
 * [paused] 时只保留统计。至少需要四次连续开始日，无法从日期自动识别漏记。
 * @return 日历参考值，不能确认排卵、判断疾病或用于避孕。
 */
fun cycleStats(periods: List<CyclePeriod>, today: LocalDate, paused: Boolean = false): CycleStats {
    val records = checkedPeriods(periods, today) {
        return CycleStats(null, null, emptyList(), null, null, null, it)
    }
    // 仅末次可能未结束，七条记录足以取得六个间隔和六次完整时长。
    val recent = records.takeLast(SAMPLE_SIZE + 1)
    val intervals = recent.zipWithNext { previous, current ->
        ChronoUnit.DAYS.between(previous.start, current.start).toInt()
    }
    val durations = recent.mapNotNull { period ->
        val end = period.end ?: return@mapNotNull null
        ChronoUnit.DAYS.between(period.start, end) + 1
    }.takeLast(SAMPLE_SIZE)
    val measured = CycleStats(
        averageLength = if (intervals.isEmpty()) null else intervals.average(),
        averageDuration = if (durations.isEmpty()) null else durations.average(),
        intervals = intervals,
        expected = null,
        ovulation = null,
        fertile = null,
        reason = "",
    )
    if (paused) return measured.copy(reason = "已暂停推算")
    if (intervals.size < 3) return measured.copy(reason = "连续记录至少 4 次开始日期后才会推算")

    val shortest = intervals.min()
    val longest = intervals.max()
    val last = records.last().start
    val expected = DayRange(last.plusDays(shortest.toLong()), last.plusDays(longest.toLong()))
    val forecast = measured.copy(expected = expected)
    if (today > expected.end) return forecast.copy(reason = "已过预计日期，请核对记录，不再继续推算")
    if (shortest < 21 || longest > 35 || longest - shortest > 7) {
        return forecast.copy(reason = "最近的间隔差异较大，或有间隔短于 21 天或长于 35 天，仅显示下次开始日期范围")
    }

    // NHS 提示多数人排卵在下次开始前约 10 至 16 天，按整个可能范围向两端展开。
    val ovulation = DayRange(expected.start.minusDays(16), expected.end.minusDays(10))
    // 从预计最早排卵前 5 天至最晚排卵后 1 天，覆盖不同可能日期的窗口。
    return forecast.copy(
        ovulation = ovulation,
        fertile = DayRange(ovulation.start.minusDays(5), ovulation.end.plusDays(1)),
    )
}

/**
 * 根据 [periods] 和 [today] 计算预计最早开始前 [advance] 天的本地提醒日期。
 * @return 暂停推算 [paused]、非 1 至 3 天、无法推算或已错过时返回 null。
 */
fun nextReminder(periods: List<CyclePeriod>, today: LocalDate, paused: Boolean, advance: Int): LocalDate? {
    if (paused || advance !in 1..3) return null
    val start = cycleStats(periods, today).expected?.start ?: return null
    return start.minusDays(advance.toLong()).takeIf { it >= today }
}
