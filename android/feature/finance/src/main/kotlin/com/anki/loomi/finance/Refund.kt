package com.anki.loomi.finance

import com.anki.loomi.model.Account
import com.anki.loomi.model.Membership
import com.anki.loomi.model.Transaction
import com.anki.loomi.model.editableBy
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/** 只把用户明确选中的到账额回冲原消费，现金流继续直接读取原始流水。 */
internal data class Consumption(val date: LocalDate, val category: String, val net: Long, val refunded: Long)

/** 账户池和币种均以当前配对的账户为准，不用交易操作人、备注或相同金额推断归属。 */
internal class BudgetLedger(member: Membership, accounts: List<Account>, rows: List<Transaction>, private val zone: ZoneId) {
    private val scopes = accounts.filter {
        it.coupleId == member.pair.id && it.editableBy(member.uid) && it.currency.isNotBlank()
    }.associate { it.id to BudgetScope(it.pool(member.uid) == Pool.Shared, it.currency) }
    val choices: List<BudgetScope> = scopes.values.distinct().sortedWith(compareBy({ it.shared }, { it.currency }))
    private val transactions = rows.filter {
        it.coupleId == member.pair.id && it.accountId in scopes && it.amountCents > 0 &&
            it.category.trim() !in nonConsumption && (it.txType == "expense" || it.txType == "income")
    }.associateBy { it.id }

    /** 账户即使没有流水也在预算额度覆盖范围内。 */
    fun accountIds(scope: BudgetScope): Set<String> = scopes.filterValues { it == scope }.keys

    /** 选择器只包含本范围内至今已经发生的流水。 */
    fun candidates(scope: BudgetScope, type: String, today: LocalDate): List<Transaction> =
        transactions.values.filter { scopes[it.accountId] == scope && it.txType == type && date(it) <= today }

    private fun date(row: Transaction): LocalDate = Instant.ofEpochSecond(row.occurredAt).atZone(zone).toLocalDate()

    /** 原单必须早于到账且同池同币种，整笔到账只能使用一次。 */
    private fun matches(income: Transaction, expense: Transaction): Boolean =
        income.txType == "income" && expense.txType == "expense" && income.occurredAt >= expense.occurredAt &&
            scopes[income.accountId] == scopes[expense.accountId]

    /** 剩余可退分数通过逐项扣减得到，避免加法溢出。 */
    fun refundable(book: BudgetBook, expense: Transaction): Long {
        var left = expense.amountCents
        for ((id, original) in book.refunds) {
            if (original != expense.id) continue
            val income = transactions[id] ?: continue
            if (matches(income, expense) && income.amountCents <= left) left -= income.amountCents
        }
        return left
    }

    /** 主动确认后才可建立关联，拒绝过期、重复和超额选择。 */
    fun link(book: BudgetBook, incomeId: String, expenseId: String): BudgetBook {
        val income = requireNotNull(transactions[incomeId])
        val expense = requireNotNull(transactions[expenseId])
        require(incomeId !in book.refunds && matches(income, expense) && income.amountCents <= refundable(book, expense))
        return book.copy(refunds = book.refunds + (incomeId to expenseId))
    }

    /** 从原单重算所有后续结转。流水缺失时丢弃失效关联，未来到账不能提前冲减。 */
    fun evaluate(book: BudgetBook, today: LocalDate): BudgetReport {
        val refunds = mutableMapOf<String, Long>()
        val valid = book.refunds.filter { (id, original) ->
            val income = transactions[id] ?: return@filter false
            val expense = transactions[original] ?: return@filter false
            val previous = refunds[original] ?: 0
            if (!matches(income, expense) || income.amountCents > expense.amountCents - previous) return@filter false
            if (date(income) <= today) refunds[original] = previous + income.amountCents
            true
        }
        val cards = mutableMapOf<BudgetScope, BudgetCard>()
        val fresh = mutableSetOf<BudgetHit>()
        for (plan in book.plans) {
            if (plan.scope !in choices) continue
            val expenses = candidates(plan.scope, "expense", today).map { row ->
                val refund = refunds[row.id] ?: 0
                Consumption(date(row), row.category.trim().ifEmpty { "其他" }, row.amountCents - refund, refund)
            }
            val card = plan.card(today, expenses) ?: continue
            cards[plan.scope] = card
            for (line in card.lines) for (percent in listOf(80, 100)) {
                val hit = BudgetHit(plan.scope, card.start.toString(), line.category, percent)
                if (hit !in book.notified && line.spent * 100.toBigInteger() >= line.available * percent.toBigInteger()) {
                    fresh += hit
                }
            }
        }
        return BudgetReport(cards, fresh, book.copy(refunds = valid), refunds)
    }
}
