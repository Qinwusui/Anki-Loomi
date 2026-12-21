package com.anki.loomi.finance

import com.anki.loomi.database.Snapshot
import com.anki.loomi.model.*
import java.time.YearMonth
import java.time.ZoneId
import kotlinx.serialization.Serializable

/** 仅保留预算和明确尚未入账的草稿。无批次操作、对账修复、收据、交易或退款引用。 */
@Serializable
class LedgerBackup private constructor(
    private val plans: List<BudgetPlan>, private val drafts: List<BillLine>,
) {
    val size: Int get() = plans.size + drafts.size

    /** 只允许本人能编辑的有效账户。相同批次行不能重复恢复。 */
    fun validate(): Unit {
        require(size <= 3000 && plans.distinctBy { it.scope }.size == plans.size)
        for (plan in plans) {
            require(plan.day in 1..31 && plan.scope.currency.length in 1..16 && plan.terms.isNotEmpty())
            require(plan.terms.zipWithNext().all { it.first.month < it.second.month })
            for (term in plan.terms) {
                require(YearMonth.parse(term.month).year in 1900..9999 && "" in term.limits)
                require(term.limits.all { (category, limit) -> category.length <= 100 && limit > 0 })
            }
        }
        require(drafts.distinctBy { it.batch to it.index }.size == drafts.size && drafts.all { it.safe() })
    }

    /** 只向现有档案追加，不重新绑定账户，服务器疑似重复一律保留现状。 */
    fun restore(member: Membership, accounts: List<Account>, transactions: List<Transaction>,
        budgets: String?, imports: List<String>, excluded: Set<String>): LedgerRestore {
        validate()
        val before = budgets?.let { codec.decodeFromString<BudgetBook>(it) } ?: BudgetBook()
        val journal = imports.map { codec.decodeFromString<BillLine>(it) }
        val targets = accounts.filter { it.coupleId == member.pair.id && it.editableBy(member.uid) }
        val scopes = targets.map { BudgetScope(it.poolType == "shared", it.currency) }.toSet()
        val fresh = plans.filter { plan -> plan.scope in scopes && before.plans.none { it.scope == plan.scope } }
        val updates = mutableListOf<Snapshot>()
        if (fresh.isNotEmpty()) updates.add(before.copy(plans = before.plans + fresh).snapshot(member.key))
        val ids = targets.filter { it.canImport(member) }.mapTo(mutableSetOf()) { it.id }
        val existing = journal.mapTo(mutableSetOf()) { it.batch to it.index }
        val candidates = drafts.filter { it.account in ids && it.chatTarget !in excluded && (it.batch to it.index) !in existing }
        val seen = journal.mapTo(mutableSetOf()) { it.input() }
        val rows = reviewRetry(candidates, transactions, journal, ZoneId.systemDefault())
            .filter { it.pending && seen.add(it.input()) }
        updates.addAll(rows.map { it.snapshot(member.key) })
        return LedgerRestore(updates, fresh.size + rows.size)
    }

    companion object {
        /** 全字段校验也用于拒绝伪造的备份。 */
        private fun BillLine.safe(): Boolean = batch.matches(Regex("[a-zA-Z0-9_-]{1,100}")) &&
            index in 0..100000 && created > 0 && account.isNotBlank() && account.length <= 100 &&
            stage == Stage.New && transaction == null && !existing && !reconciled && repair == null &&
            (bill.source in setOf("支付宝", "微信") || PaymentSource.entries.any { bill.source == it.label + "通知" }) && bill.selectable && bill.selected &&
            bill.amount > 0 && bill.direction in setOf("收入", "支出") && bill.category.length <= 100 &&
            bill.seconds in 1..253402300799 && bill.merchant.length <= 500 && bill.source.length <= 50 &&
            bill.time.length <= 80 && bill.status.length <= 100 && bill.digest.length <= 128 && bill.eventDigest.length <= 128

        /** [excluded] 包含聊天关联的目标。失败不确定的旧任务永远不回放。 */
        fun capture(member: Membership, accounts: List<Account>, budgets: String?,
            imports: List<String>, excluded: Set<String>): LedgerBackup {
            val old = budgets?.let { codec.decodeFromString<BudgetBook>(it) }
            val targets = accounts.filter { it.coupleId == member.pair.id && it.editableBy(member.uid) }
            val scopes = targets.map { BudgetScope(it.poolType == "shared", it.currency) }.toSet()
            val ids = targets.filter { it.canImport(member) }.mapTo(mutableSetOf()) { it.id }
            val rows = imports.map { codec.decodeFromString<BillLine>(it) }.filter {
                it.chatTarget !in excluded && it.account in ids && it.safe()
            }
            return LedgerBackup(old?.plans.orEmpty().filter { it.scope in scopes }, rows)
        }
    }
}

/** 复核后由同一 Room 事务提交。 */
data class LedgerRestore(val rows: List<Snapshot>, val count: Int)
