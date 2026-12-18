package com.anki.loomi.finance

import com.anki.loomi.database.Snapshot
import com.anki.loomi.model.codec
import com.anki.loomi.model.TravelChoice
import com.anki.loomi.model.TravelRef
import com.anki.loomi.model.TravelSource
import java.math.BigInteger
import java.time.LocalDate
import java.time.YearMonth
import java.time.temporal.ChronoUnit
import kotlinx.serialization.Serializable

/** 账号和配对由快照所有者限定，同一范围内的多个账户共用额度。 */
@Serializable
internal data class BudgetScope(val shared: Boolean, val currency: String) {
    val label: String get() = (if (shared) "共同账" else "个人账") + " · $currency"
}

/** 每次都从原始发薪日推导月界，避免短月过后日期漂移。 */
internal fun YearMonth.payday(day: Int): LocalDate = atDay(minOf(day, lengthOfMonth()))

/** 日期所属期的起始日，默认每月一日。 */
internal fun budgetStart(date: LocalDate, day: Int): LocalDate {
    val month = YearMonth.from(date)
    return if (date < month.payday(day)) month.minusMonths(1).payday(day) else month.payday(day)
}

/** 空分类键专指总额。额度调整按起算月份存版本，已结束月份沿用旧值。 */
@Serializable
internal data class BudgetTerm(val month: String, val limits: Map<String, Long>)

/** 修改发薪日后用新月界重新划分原有各期的流水。 */
@Serializable
internal data class BudgetPlan(val scope: BudgetScope, val day: Int, val terms: List<BudgetTerm>)

/** 提醒与具体支出无关，退款或编辑回落后仍需保留。 */
@Serializable
internal data class BudgetHit(val scope: BudgetScope, val start: String, val category: String, val percent: Int)

/** 单个加密快照一起提交预算规则、明确关联与已提示记录。 */
@Serializable
internal data class BudgetBook(
    val plans: List<BudgetPlan> = emptyList(),
    val refunds: Map<String, String> = emptyMap(),
    val notified: Set<BudgetHit> = emptySet(),
) {
    /** 修改本期时覆盖本期版本，较早期的预算仍按原额结转。 */
    fun update(scope: BudgetScope, today: LocalDate, day: Int, total: Long,
        categories: Map<String, Long> = emptyMap()): BudgetBook {
        require(day in 1..31 && total > 0 && categories.all { it.key.isNotBlank() && it.value > 0 })
        val month = YearMonth.from(budgetStart(today, day)).toString()
        val previous = plans.find { it.scope == scope }?.terms.orEmpty().filter { it.month < month }
        val term = BudgetTerm(month, mapOf("" to total) + categories)
        val plan = BudgetPlan(scope, day, previous + term)
        return copy(plans = plans.filterNot { it.scope == scope } + plan)
    }

    /** 只记录已向当前前台身份交付的阈值。 */
    fun delivered(hits: Set<BudgetHit>): BudgetBook = copy(notified = notified + hits)

    /** 解绑不会删除或更改到账流水。 */
    fun unlink(income: String): BudgetBook = copy(refunds = refunds - income)

    /** 仅经现有配对写入锁保存。 */
    fun snapshot(key: String): Snapshot = Snapshot(key, "budgets", codec.encodeToString(this))
}

/** 所有聚合值仍是分，跨月、多账户和阈值乘法不受 Long 上限影响。 */
internal data class BudgetLine(
    val category: String, val limit: Long, val carry: BigInteger, val spent: BigInteger,
    val carryRefund: BigInteger, val currentRefund: BigInteger,
) {
    val available: BigInteger = carry + limit.toBigInteger()
    val remaining: BigInteger = available - spent
}

/** 一个范围独立计算，分类行不会相加后再次扣减总额。 */
internal data class BudgetCard(val start: LocalDate, val end: LocalDate, val lines: List<BudgetLine>)

/** 本轮新触发的阈值与待落盘的完整快照。 */
internal data class BudgetReport(val cards: Map<BudgetScope, BudgetCard>, val fresh: Set<BudgetHit>, val updated: BudgetBook,
    val returned: Map<String, Long>)

/** 合并同一额度的连续版本，用相隔月数计算历史额，分类停用后重新启用从零开始。 */
internal fun BudgetPlan.card(today: LocalDate, expenses: List<Consumption>): BudgetCard? {
    val start = budgetStart(today, day)
    val month = YearMonth.from(start)
    val versions = terms.filter { YearMonth.parse(it.month) <= month }
    val active = versions.lastOrNull() ?: return null
    val lines = active.limits.map { (category, limit) ->
        var first = month
        var carry = BigInteger.ZERO
        for (term in versions.asReversed()) {
            val amount = term.limits[category] ?: break
            val since = YearMonth.parse(term.month)
            carry += amount.toBigInteger() * ChronoUnit.MONTHS.between(since, first).toBigInteger()
            first = since
        }
        val from = first.payday(day)
        var spent = BigInteger.ZERO
        var pastRefund = BigInteger.ZERO
        var currentRefund = BigInteger.ZERO
        for (item in expenses) {
            if (item.date < from || (category.isNotEmpty() && item.category != category)) continue
            if (item.date < start) {
                carry -= item.net.toBigInteger()
                pastRefund += item.refunded.toBigInteger()
            } else {
                spent += item.net.toBigInteger()
                currentRefund += item.refunded.toBigInteger()
            }
        }
        BudgetLine(category, limit, carry, spent, pastRefund, currentRefund)
    }
    return BudgetCard(start, month.plusMonths(1).payday(day).minusDays(1), lines)
}

/** 由生活页传入当前账号与配对的本机快照。只显示旅行开始日所属发薪期的基础总额。 */
fun travelBudgets(snapshot: String?, day: LocalDate): List<TravelChoice> {
    val book = snapshot?.let { codec.decodeFromString<BudgetBook>(it) } ?: return emptyList()
    return book.plans.mapNotNull { plan ->
        val start = budgetStart(day, plan.day)
        val month = YearMonth.from(start)
        val limit = plan.terms.lastOrNull { YearMonth.parse(it.month) <= month }?.limits?.get("") ?: return@mapNotNull null
        val scope = plan.scope
        val ref = TravelRef(TravelSource.Budget, "${scope.shared}/${scope.currency}/$start")
        TravelChoice(ref, "${scope.label} · $start 起 · 基础额度 ${money(limit)} · 仅本机")
    }
}
