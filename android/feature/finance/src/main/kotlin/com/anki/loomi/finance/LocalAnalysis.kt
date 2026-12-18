package com.anki.loomi.finance

import androidx.compose.runtime.Immutable
import com.anki.loomi.model.Membership
import java.math.BigInteger
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneId

/** 本机分析独立于可序列化的 AI 请求与聊天卡片。金额均以分计。 */
@Immutable
internal data class LocalAnalysis(
    val reports: List<LocalReview> = emptyList(), val cached: Boolean = false, val error: Boolean = false,
)

/** 自然月仅统计所选账户。预算属于完整的账本范围，有缺选时不计算偏差。 */
@Immutable
internal data class LocalReview(
    val scope: BudgetScope, val completeScope: Boolean, val spent: BigInteger,
    val count: Int, val unusual: List<Long>, val category: String?, val saving: BigInteger,
    val budget: BudgetCard?,
)

/** 按选月月底（本月至今天）定位发薪周期。已到账的后续退款仍回冲原单。 */
private fun BudgetPlan.reviewPeriod(reference: LocalDate, expenses: List<Consumption>): BudgetCard? {
    val start = budgetStart(reference, day)
    val next = YearMonth.from(start).plusMonths(1).payday(day)
    return card(reference, expenses.filter { it.date < next })
}

/** 有三笔以上有效净消费时，标出严格超过三倍中位数的单笔，奇偶均不舍入。 */
private fun unusualAmounts(expenses: List<Consumption>): List<Long> {
    val amounts = expenses.map { it.net }.sorted()
    val count = amounts.size
    if (count < 3) return emptyList()
    val medianTwice = amounts[(count - 1) / 2].toBigInteger() + amounts[count / 2].toBigInteger()
    val threshold = medianTwice * 3.toBigInteger() / 2.toBigInteger()
    return amounts.asReversed().takeWhile { it.toBigInteger() > threshold }
}

/** 先按完整账本校验退款，再筛选原消费账户，避免漏掉另一账户到账的退款。 */
internal fun localReviews(member: Membership, ledger: State, book: BudgetBook, selected: Set<String>,
    now: Instant, zone: ZoneId): List<LocalReview> {
    require(ledger.ledgerKey == member.key && member.writable)
    val today = now.atZone(zone).toLocalDate()
    val reference = minOf(ledger.month.atEndOfMonth(), today)
    val source = BudgetLedger(member, ledger.accounts, ledger.transactions.filter { it.occurredAt <= now.epochSecond }, zone)
    val returned = source.evaluate(book, today).returned
    return source.choices.mapNotNull { scope ->
        val ids = source.accountIds(scope)
        if (ids.none { it in selected }) return@mapNotNull null
        val complete = selected.containsAll(ids)
        val expenses = source.candidates(scope, "expense", today).mapNotNull { row ->
            if (row.accountId !in selected) return@mapNotNull null
            val refund = returned[row.id] ?: 0L
            val date = Instant.ofEpochSecond(row.occurredAt).atZone(zone).toLocalDate()
            Consumption(date, row.category.trim().ifEmpty { "其他" }, row.amountCents - refund, refund)
        }
        val monthly = expenses.filter { YearMonth.from(it.date) == ledger.month && it.net > 0L }
        val spent = monthly.sumOf { it.net.toBigInteger() }
        val largest = monthly.groupBy { it.category }.mapValues { (_, rows) ->
            rows.sumOf { it.net.toBigInteger() }
        }.maxByOrNull { it.value }
        val plan = book.plans.find { it.scope == scope && complete && ledger.month <= YearMonth.from(today) }
        LocalReview(scope, complete, spent, monthly.size, unusualAmounts(monthly), largest?.key,
            (largest?.value ?: BigInteger.ZERO) / BigInteger.TEN, plan?.reviewPeriod(reference, expenses))
    }
}
