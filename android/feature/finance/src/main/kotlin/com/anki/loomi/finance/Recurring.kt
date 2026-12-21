package com.anki.loomi.finance

import androidx.compose.runtime.Immutable
import com.anki.loomi.model.Account
import com.anki.loomi.model.Membership
import com.anki.loomi.model.editableBy
import java.time.LocalDate
import java.time.YearMonth
import java.time.temporal.ChronoUnit
import kotlinx.serialization.Serializable

/** 每期从原始本地日历日计算，短月和闰日不改变下一期锚点。 */
internal enum class Frequency(val label: String) {
    Day("每天"), Week("每周"), Month("每月"), Year("每年")
}

/** 模板与本次覆盖共用账户和金额校验。 */
@Immutable @Serializable
internal data class CycleValues(
    val name: String, val amount: Long, val category: String, val income: Boolean,
    val accountId: String, val currency: String,
) {
    val direction: String get() = if (income) "收入" else "支出"

    /** 规则不随账户列表次序改投其他账户。 */
    fun validate(member: Membership, target: Account): Unit {
        require(member.writable && target.coupleId == member.pair.id && target.editableBy(member.uid))
        require(accountId.isNotBlank() && accountId == target.id && currency.isNotBlank() && currency == target.currency)
        require(name.isNotBlank() && name.length <= 100 && category.length <= 100 && amount > 0)
    }
}

/** 期次与规则标识共同唯一，未编辑的草稿直接引用不可变模板。 */
@Immutable @Serializable
internal data class CycleDraft(val number: Int, val override: CycleValues? = null, val stage: Stage = Stage.New)

/** 暂停前来不及生成的期次区间，左闭右开，恢复后优先补齐。 */
@Immutable @Serializable
internal data class CycleRange(val first: Int, val end: Int)

/** [next] 只增不减，已跳过、已确认和暂停期间的期次不再生成。 */
@Immutable @Serializable
internal data class CycleRule(
    val id: String, val anchor: String, val frequency: Frequency, val template: CycleValues,
    val paused: Boolean = false, val next: Int = 0, val pending: List<CycleDraft> = emptyList(),
    val deferred: List<CycleRange> = emptyList(),
    /** 未分完时标记上次最后获配的规则。旧归档从首条开始。 */
    val lastServed: Boolean = false,
) {
    fun values(draft: CycleDraft): CycleValues = draft.override ?: template

    fun date(number: Int): LocalDate = due(LocalDate.parse(anchor), number.toLong())

    private fun due(start: LocalDate, period: Long): LocalDate = when (frequency) {
        Frequency.Day -> start.plusDays(period)
        Frequency.Week -> start.plusWeeks(period)
        Frequency.Month -> start.plusMonths(period)
        Frequency.Year -> start.plusYears(period)
    }

    /** 首个不早于指定日期的期次。用日历差值跳过长暂停，短月按原锚点校正。 */
    private fun firstOnOrAfter(day: LocalDate): Int {
        val start = LocalDate.parse(anchor)
        if (day <= start) return 0
        val index = when (frequency) {
            Frequency.Day -> ChronoUnit.DAYS.between(start, day)
            Frequency.Week -> ChronoUnit.WEEKS.between(start, day)
            Frequency.Month -> ChronoUnit.MONTHS.between(YearMonth.from(start), YearMonth.from(day))
            Frequency.Year -> (day.year - start.year).toLong()
        }
        return index.toInt() + if (due(start, index) < day) 1 else 0
    }

    /** 先保留暂停前的欠期，再跳过暂停日。进度永远不随系统日期回拨。 */
    fun setPaused(value: Boolean, today: LocalDate): CycleRule {
        if (paused == value) return this
        if (!value) return copy(paused = false, next = maxOf(next, firstOnOrAfter(today)))
        val end = maxOf(next, firstOnOrAfter(today.plusDays(1)))
        val owed = if (end == next) deferred else deferred + CycleRange(next, end)
        return copy(paused = true, next = end, deferred = owed)
    }

    /** 只计算到期的期次数，避免在分配名额前展开多年积压。 */
    fun dueCount(today: LocalDate): Int {
        if (paused) return 0
        val end = firstOnOrAfter(today.plusDays(1))
        val owed = deferred.sumOf { (minOf(it.end, end) - it.first).coerceAtLeast(0) }
        return owed + (end - next).coerceAtLeast(0)
    }

    /** 每轮只分配可容纳的草稿，尚未生成的期次留到后续检查。 */
    fun advance(today: LocalDate, limit: Int = 256): CycleRule {
        if (paused || limit <= 0) return this
        val start = LocalDate.parse(anchor)
        val added = mutableListOf<CycleDraft>()
        val owed = deferred.toMutableList()
        while (owed.isNotEmpty() && added.size < limit) {
            val range = owed.first()
            if (due(start, range.first.toLong()) > today) break
            added.add(CycleDraft(range.first))
            if (range.first + 1 == range.end) owed.removeAt(0)
            else owed[0] = range.copy(first = range.first + 1)
        }
        var index = next
        while (added.size < limit && due(start, index.toLong()) <= today) added.add(CycleDraft(index++))
        if (added.isEmpty()) return this
        return copy(next = index, pending = pending + added, deferred = owed)
    }

    /** 用预览时的完整草稿做条件替换，避免旧弹窗覆盖后台进度或他处已保存的本次修改。 */
    fun replace(previous: CycleDraft, changed: CycleDraft?): CycleRule {
        require(previous in pending)
        return copy(pending = pending.mapNotNull { if (it == previous) changed else it })
    }
}

/** 用户输入保留原文直至保存成功。 */
@Immutable
internal data class CycleForm(
    val name: String = "", val amount: String = "", val category: String = "", val income: Boolean = false,
    val accountId: String = "", val anchor: String = "", val frequency: Frequency = Frequency.Month,
) {
    fun values(target: Account): CycleValues {
        require(amount.matches(Regex("[0-9]{1,17}(\\.[0-9]{1,2})?")))
        val value = cents(amount)
        require(value > 0 && name.isNotBlank() && name.trim().length <= 100 && category.trim().length <= 100)
        return CycleValues(name.trim(), value, category.trim().ifBlank { "其他" }, income, accountId, target.currency)
    }
}
