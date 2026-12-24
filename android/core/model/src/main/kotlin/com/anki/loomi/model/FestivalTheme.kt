package com.anki.loomi.model

import androidx.compose.runtime.Immutable
import kotlinx.coroutines.flow.Flow
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.time.DateTimeException
import java.time.LocalDate
import java.time.format.DateTimeFormatter

/** 客户端内置支持的节日主题标识；未知远端标识将被安全忽略。 */
enum class FestivalId(val wire: String) {
    Christmas("christmas");

    companion object {
        fun fromWire(raw: String): FestivalId? = entries.firstOrNull { it.wire == raw }
    }
}

/** 与服务端一致的节日生效模式。 */
@Serializable
enum class FestivalMode {
    @SerialName("auto") Auto,
    @SerialName("force_on") ForceOn,
    @SerialName("off") Off,
}

/** 单个节日的自动调度规则，支持每年固定月日前后偏移或指定公历起止日期覆盖。 */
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
)

/** 可扩展的多节日配置快照。 */
@Serializable
@Immutable
data class FestivalConfig(
    val version: Int = 1,
    @SerialName("updated_at") val updatedAt: Long = 0L,
    val festivals: List<FestivalRule> = listOf(defaultChristmasRule()),
)

/** 当前实际命中的节日主题；[restoreDate] 为预计自动恢复日（闭区间结束日的次日）。 */
@Immutable
data class ActiveFestival(
    val id: FestivalId,
    val name: String,
    val forced: Boolean,
    val restoreDate: LocalDate?,
)

/** 默认圣诞规则：每年 12 月 22 日至 12 月 28 日生效，12 月 29 日自动恢复。 */
fun defaultChristmasRule(): FestivalRule = FestivalRule(
    id = FestivalId.Christmas.wire,
    name = "圣诞节",
    mode = FestivalMode.Auto,
    month = 12,
    day = 25,
    daysBefore = 3,
    daysAfter = 3,
)

/** 默认离线回退配置。 */
fun defaultFestivalConfig(): FestivalConfig = FestivalConfig(
    version = 1,
    updatedAt = 0L,
    festivals = listOf(defaultChristmasRule()),
)

/** 节日规则本地存储契约，与用户个人 ThemeConfig 严格分离。 */
interface FestivalStore {
    val festivalConfig: Flow<FestivalConfig>
    suspend fun saveFestivalConfig(value: FestivalConfig)
}

/** 节日时间窗口计算器，按设备本地日期判定并支持跨年窗口与异常值安全降级。 */
object FestivalSchedule {
    private val isoDate: DateTimeFormatter = DateTimeFormatter.ISO_LOCAL_DATE

    /** 返回 [today] 当天应激活的节日主题；若无命中则返回 null。 */
    fun resolve(config: FestivalConfig, today: LocalDate): ActiveFestival? {
        for (rule in config.festivals) {
            val id = FestivalId.fromWire(rule.id) ?: continue
            val displayName = rule.name.trim().ifBlank { "圣诞节" }
            when (rule.mode) {
                FestivalMode.Off -> continue
                FestivalMode.ForceOn -> return ActiveFestival(
                    id = id,
                    name = displayName,
                    forced = true,
                    restoreDate = null,
                )
                FestivalMode.Auto -> {
                    val window = activeWindow(rule, today) ?: continue
                    return ActiveFestival(
                        id = id,
                        name = displayName,
                        forced = false,
                        restoreDate = window.second.plusDays(1),
                    )
                }
            }
        }
        return null
    }

    /** 返回大于 [today] 的最近一次主题切换日期（进入或退出节日），供后台调度精确唤醒。 */
    fun nextTransitionDate(config: FestivalConfig, today: LocalDate): LocalDate? {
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
        val currentId = resolve(config, today)?.id
        return candidates.distinct().sorted().firstOrNull { date ->
            resolve(config, date)?.id != currentId
        }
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
                val anchor = try {
                    LocalDate.of(y, rule.month, rule.day)
                } catch (_: DateTimeException) {
                    continue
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
