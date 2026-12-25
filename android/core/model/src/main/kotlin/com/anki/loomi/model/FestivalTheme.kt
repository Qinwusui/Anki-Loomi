package com.anki.loomi.model

import androidx.compose.runtime.Immutable
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.time.DateTimeException
import java.time.LocalDate
import java.time.format.DateTimeFormatter

/** 客户端内置支持的节日主题标识；未知远端标识将被安全忽略。 */
enum class FestivalId(val wire: String, val defaultName: String) {
    Christmas("christmas", "圣诞节"),
    NewYear("new_year", "元旦"),
    Valentines("valentines", "情人节"),
    SpringFestival("spring_festival", "春节");

    companion object {
        fun fromWire(raw: String): FestivalId? = entries.firstOrNull { it.wire == raw }
    }
}

/** 节日锚点日期所采用的历法类型。 */
@Serializable
enum class FestivalCalendar {
    @SerialName("gregorian") Gregorian,
    @SerialName("lunar") Lunar,
}

/** 与服务端一致的节日生效模式。 */
@Serializable
enum class FestivalMode {
    @SerialName("auto") Auto,
    @SerialName("force_on") ForceOn,
    @SerialName("off") Off,
}

/** 单个节日的自动调度规则，支持公历/农历锚点偏移及指定公历起止日期覆盖。 */
@Serializable
@Immutable
data class FestivalRule(
    val id: String,
    val name: String,
    val mode: FestivalMode = FestivalMode.Auto,
    val month: Int,
    val day: Int,
    @SerialName("days_before") val daysBefore: Int = 3,
    @SerialName("days_after") val daysAfter: Int = 3,
    @SerialName("start_date") val startDate: String = "",
    @SerialName("end_date") val endDate: String = "",
    val calendar: FestivalCalendar = FestivalCalendar.Gregorian,
)

/** 可扩展的多节日配置快照。 */
@Serializable
@Immutable
data class FestivalConfig(
    val version: Int = 1,
    @SerialName("updated_at") val updatedAt: Long = 0L,
    val festivals: List<FestivalRule> = defaultFestivalRules(),
)

/** 当前实际命中的节日主题；[restoreDate] 为预计自动恢复或切换至下一节日的日期。 */
@Immutable
data class ActiveFestival(
    val id: FestivalId,
    val name: String,
    val forced: Boolean,
    val restoreDate: LocalDate?,
    val nextFestivalName: String? = null,
)

/** 内置 2024–2051 年中国农历零依赖映射表（bit i=1 表示从正月起含闰月在内的第 i 个月为 30 天）。 */
object ChineseLunarCalendar {
    private class YearEntry(
        val cnyMonth: Int,
        val cnyDay: Int,
        val leapMonth: Int,
        val daysMask: Int,
    )

    private val table: Map<Int, YearEntry> = mapOf(
        2024 to YearEntry(2, 10, 0, 0x06D2),
        2025 to YearEntry(1, 29, 6, 0x0EA5),
        2026 to YearEntry(2, 17, 0, 0x0725),
        2027 to YearEntry(2, 6, 0, 0x064B),
        2028 to YearEntry(1, 26, 5, 0x0C97),
        2029 to YearEntry(2, 13, 0, 0x0CAB),
        2030 to YearEntry(2, 3, 0, 0x055A),
        2031 to YearEntry(1, 23, 3, 0x0AD6),
        2032 to YearEntry(2, 11, 0, 0x0B69),
        2033 to YearEntry(1, 31, 11, 0x1752),
        2034 to YearEntry(2, 19, 0, 0x0B52),
        2035 to YearEntry(2, 8, 0, 0x0B25),
        2036 to YearEntry(1, 28, 6, 0x1A4B),
        2037 to YearEntry(2, 15, 0, 0x0A4B),
        2038 to YearEntry(2, 4, 0, 0x04AB),
        2039 to YearEntry(1, 24, 5, 0x055B),
        2040 to YearEntry(2, 12, 0, 0x05AD),
        2041 to YearEntry(2, 1, 0, 0x0B6A),
        2042 to YearEntry(1, 22, 2, 0x1B52),
        2043 to YearEntry(2, 10, 0, 0x0D92),
        2044 to YearEntry(1, 30, 7, 0x1D25),
        2045 to YearEntry(2, 17, 0, 0x0D25),
        2046 to YearEntry(2, 6, 0, 0x0A55),
        2047 to YearEntry(1, 26, 5, 0x14AD),
        2048 to YearEntry(2, 14, 0, 0x04B6),
        2049 to YearEntry(2, 2, 0, 0x05B5),
        2050 to YearEntry(1, 23, 3, 0x0DAA),
        2051 to YearEntry(2, 11, 0, 0x0EC9),
    )

    /** 将支持范围内的农历非闰月日期换算为公历日期；超出范围则返回 null。 */
    fun toGregorian(lunarYear: Int, lunarMonth: Int, lunarDay: Int): LocalDate? {
        val entry = table[lunarYear] ?: return null
        if (lunarMonth !in 1..12 || lunarDay !in 1..30) return null
        var slot = 0
        var dayOffset = 0
        for (m in 1..lunarMonth) {
            val monthLen = if (((entry.daysMask ushr slot) and 1) == 1) 30 else 29
            if (m == lunarMonth) {
                val clampedDay = lunarDay.coerceAtMost(monthLen)
                return LocalDate.of(lunarYear, entry.cnyMonth, entry.cnyDay)
                    .plusDays((dayOffset + clampedDay - 1).toLong())
            }
            dayOffset += monthLen
            slot++
            if (entry.leapMonth == m) {
                val leapLen = if (((entry.daysMask ushr slot) and 1) == 1) 30 else 29
                dayOffset += leapLen
                slot++
            }
        }
        return null
    }
}

/** 默认圣诞规则：每年 12 月 22 日至 12 月 28 日生效，12 月 29 日衔接元旦。 */
fun defaultChristmasRule(): FestivalRule = FestivalRule(
    id = FestivalId.Christmas.wire,
    name = FestivalId.Christmas.defaultName,
    mode = FestivalMode.Auto,
    month = 12,
    day = 25,
    daysBefore = 3,
    daysAfter = 3,
    calendar = FestivalCalendar.Gregorian,
)

/** 默认元旦规则：每年 12 月 29 日至次年 1 月 4 日生效，1 月 5 日自动恢复。 */
fun defaultNewYearRule(): FestivalRule = FestivalRule(
    id = FestivalId.NewYear.wire,
    name = FestivalId.NewYear.defaultName,
    mode = FestivalMode.Auto,
    month = 1,
    day = 1,
    daysBefore = 3,
    daysAfter = 3,
    calendar = FestivalCalendar.Gregorian,
)

/** 默认情人节规则：每年公历 2 月 11 日至 2 月 17 日生效（重叠年份优先于春节）。 */
fun defaultValentinesRule(): FestivalRule = FestivalRule(
    id = FestivalId.Valentines.wire,
    name = FestivalId.Valentines.defaultName,
    mode = FestivalMode.Auto,
    month = 2,
    day = 14,
    daysBefore = 3,
    daysAfter = 3,
    calendar = FestivalCalendar.Gregorian,
)

/** 默认春节规则：每年农历正月初一前后各 3 天生效。 */
fun defaultSpringFestivalRule(): FestivalRule = FestivalRule(
    id = FestivalId.SpringFestival.wire,
    name = FestivalId.SpringFestival.defaultName,
    mode = FestivalMode.Auto,
    month = 1,
    day = 1,
    daysBefore = 3,
    daysAfter = 3,
    calendar = FestivalCalendar.Lunar,
)

/** 返回客户端内置全部节日的默认调度规则，列表顺序决定同级窗口重叠时的优先级。 */
fun defaultFestivalRules(): List<FestivalRule> = listOf(
    defaultChristmasRule(),
    defaultNewYearRule(),
    defaultValentinesRule(),
    defaultSpringFestivalRule(),
)

/** 默认离线回退配置。 */
fun defaultFestivalConfig(): FestivalConfig = FestivalConfig(
    version = 1,
    updatedAt = 0L,
    festivals = defaultFestivalRules(),
)

/** 保留现有规则顺序与覆盖配置（含显式关闭），并补全缺失的内置节日默认规则。 */
fun FestivalConfig.withBuiltInDefaults(): FestivalConfig {
    val existingIds = festivals.mapTo(mutableSetOf()) { it.id }
    val missing = defaultFestivalRules().filterNot { it.id in existingIds }
    return if (missing.isEmpty()) this else copy(festivals = festivals + missing)
}

/** 节日规则本地存储契约，与用户个人 ThemeConfig 严格分离。 */
interface FestivalStore {
    val festivalConfig: Flow<FestivalConfig>
    suspend fun saveFestivalConfig(value: FestivalConfig)
}

/** 节日时间窗口计算器，按设备本地日期判定并支持公历/农历、优先级重叠处理与无缝交接预告。 */
object FestivalSchedule {
    private val isoDate: DateTimeFormatter = DateTimeFormatter.ISO_LOCAL_DATE

    private data class ResolvedRule(
        val id: FestivalId,
        val name: String,
        val forced: Boolean,
        val windowEnd: LocalDate?,
    )

    /** 返回 [today] 当天应激活的节日主题；若无命中则返回 null。 */
    fun resolve(config: FestivalConfig, today: LocalDate): ActiveFestival? {
        val current = resolveRule(config, today) ?: return null
        if (current.forced) {
            return ActiveFestival(
                id = current.id,
                name = current.name,
                forced = true,
                restoreDate = null,
                nextFestivalName = null,
            )
        }
        val transitionDate = nextTransitionDate(config, today) ?: current.windowEnd?.plusDays(1)
        val nextRule = transitionDate?.let { resolveRule(config, it) }
        val nextFestivalName = nextRule?.takeIf { it.id != current.id }?.name
        return ActiveFestival(
            id = current.id,
            name = current.name,
            forced = false,
            restoreDate = transitionDate,
            nextFestivalName = nextFestivalName,
        )
    }

    /** 返回大于 [today] 的最近一次主题切换日期（进入、切换至下一节日或恢复默认），供后台调度精确唤醒。 */
    fun nextTransitionDate(config: FestivalConfig, today: LocalDate): LocalDate? {
        val current = resolveRule(config, today)
        if (current?.forced == true) return null
        val candidates = mutableListOf<LocalDate>()
        for (rule in config.festivals) {
            if (FestivalId.fromWire(rule.id) == null) continue
            if (rule.mode != FestivalMode.Auto) continue
            for (window in candidateWindows(rule, today.year)) {
                val start = window.first
                val restore = window.second.plusDays(1)
                if (start.isAfter(today)) candidates += start
                if (restore.isAfter(today)) candidates += restore
            }
        }
        val currentId = current?.id
        return candidates.distinct().sorted().firstOrNull { date ->
            resolveRule(config, date)?.id != currentId
        }
    }

    /** 两遍优先级判定：force_on 优先于 auto，同级按服务端列表顺序先命中者生效。 */
    private fun resolveRule(config: FestivalConfig, today: LocalDate): ResolvedRule? {
        for (rule in config.festivals) {
            val id = FestivalId.fromWire(rule.id) ?: continue
            if (rule.mode == FestivalMode.ForceOn) {
                return ResolvedRule(
                    id = id,
                    name = rule.name.trim().ifBlank { id.defaultName },
                    forced = true,
                    windowEnd = null,
                )
            }
        }
        for (rule in config.festivals) {
            val id = FestivalId.fromWire(rule.id) ?: continue
            if (rule.mode != FestivalMode.Auto) continue
            val window = activeWindow(rule, today) ?: continue
            return ResolvedRule(
                id = id,
                name = rule.name.trim().ifBlank { id.defaultName },
                forced = false,
                windowEnd = window.second,
            )
        }
        return null
    }

    private fun activeWindow(rule: FestivalRule, today: LocalDate): Pair<LocalDate, LocalDate>? =
        candidateWindows(rule, today.year).firstOrNull { (start, end) ->
            !today.isBefore(start) && !today.isAfter(end)
        }

    private fun candidateWindows(rule: FestivalRule, year: Int): List<Pair<LocalDate, LocalDate>> {
        val custom = parseCustomRange(rule)
        if (custom != null) return listOf(custom)
        if (rule.month !in 1..12 || rule.daysBefore < 0 || rule.daysAfter < 0) return emptyList()
        val before = rule.daysBefore.coerceAtMost(30).toLong()
        val after = rule.daysAfter.coerceAtMost(30).toLong()
        return buildList {
            for (y in (year - 1)..(year + 1)) {
                val anchor = when (rule.calendar) {
                    FestivalCalendar.Gregorian -> try {
                        LocalDate.of(y, rule.month, rule.day)
                    } catch (_: DateTimeException) {
                        continue
                    }
                    FestivalCalendar.Lunar -> ChineseLunarCalendar.toGregorian(y, rule.month, rule.day) ?: continue
                }
                add(anchor.minusDays(before) to anchor.plusDays(after))
            }
        }
    }

    private fun parseCustomRange(rule: FestivalRule): Pair<LocalDate, LocalDate>? {
        val startRaw = rule.startDate.trim()
        val endRaw = rule.endDate.trim()
        if (startRaw.isEmpty() || endRaw.isEmpty()) return null
        return try {
            val start = LocalDate.parse(startRaw, isoDate)
            val end = LocalDate.parse(endRaw, isoDate)
            if (end.isBefore(start)) null else start to end
        } catch (_: DateTimeException) {
            null
        }
    }
}
