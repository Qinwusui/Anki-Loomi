package com.anki.loomi.finance

import androidx.compose.runtime.Immutable
import com.anki.loomi.model.Account
import com.anki.loomi.model.Membership
import com.anki.loomi.model.Transaction
import com.anki.loomi.model.ledgerTime
import java.time.Instant
import java.time.YearMonth
import java.time.ZoneId
import kotlinx.serialization.Serializable

/** 只把真实消费计入分类和预算，现金流仍按原流水收支方向和时间计算。 */
internal val nonConsumption = setOf("opening", "期初", "分摊结清", "还款本金", "还款", "信用卡还款", "转账", "转入", "转出", "对账补差")

/** [returned] 来自预算校验后的到账分数，按原单月份和分类扣减，已退完的分类不画空条。 */
internal fun categoryTotals(rows: List<Transaction>, returned: Map<String, Long>, month: YearMonth,
    zone: ZoneId): List<Pair<String, Long>> = rows.filter {
    it.txType == "expense" && it.category.trim() !in nonConsumption &&
        YearMonth.from(Instant.ofEpochSecond(it.occurredAt).atZone(zone)) == month
}.groupBy { it.category.trim().ifBlank { "其他" } }.mapValues { (_, group) ->
    group.sumOf { it.amountCents - (returned[it.id] ?: 0L) }
}.filterValues { it > 0L }.toList().sortedByDescending { it.second }.take(5)

/** 仅在本机原批次保留本人确认的原单和文件目标，不按备注推断关联。 */
@Immutable @Serializable
internal data class BillRepair(val original: Transaction, val source: Bill)

/** 只有两端快照都仍有效才调整原单。撤销补差时自动恢复原额，现金流水始终保留两笔。 */
internal fun adjustedLedger(history: List<Transaction>, journal: List<BillLine>): List<Transaction> {
    val repairs = journal.filter { it.repair != null && it.stage == Stage.Saved }
    if (repairs.isEmpty()) return history
    val live = history.associateBy { it.id }.toMutableMap()
    for (line in repairs) {
        val (original, source) = requireNotNull(line.repair)
        val offset = line.transaction ?: continue
        if (live[original.id] != original || live[offset.id] != offset || offset.accountId != original.accountId ||
            offset.coupleId != original.coupleId || offset.id == original.id) continue
        live.remove(offset.id)
        live[original.id] = original.copy(amountCents = source.amount)
    }
    return live.values.toList()
}

/** 同一候选只能确认一次，信息不足和重复订单仅供核对。 */
internal enum class Finding(val label: String) {
    Difference("差额"), Missing("漏记候选"), Unmatched("未匹配"), Matched("已匹配")
}

/** 所有确认依据含余额一起冻结。每次只允许确认当前展示的一行。 */
@Immutable
internal data class Comparison(
    val bill: Bill, val account: Account?, val finding: Finding, val reason: String,
    val original: Transaction? = null, val posting: Bill? = null,
) {
    /** 继续走导入批次的配对锁、回执核对和撤销流程。 */
    fun line(id: String, created: Long, target: Account, owner: Membership): BillLine {
        require(target == account && target.canImport(owner))
        val selected = requireNotNull(posting).copy(selected = true)
        val line = newBatch(id, created, listOf(selected), target, owner).single()
        return line.copy(batch = if (original != null) "reconcile-$id" else id,
            repair = original?.let { BillRepair(it, bill) }, reconciled = true)
    }
}

/** 金额刻意不入键，避免把同一原单的金额差异误判为整笔漏记。 */
private data class Bucket(val shop: String, val day: Long, val type: String)

/** 按账户内商户、方向、本地日期查找原单，精确时间允许前后一分钟。歧义只展示。 */
internal fun BillState.compare(bills: List<Bill>, zone: ZoneId): List<Comparison> {
    val target = accounts.singleOrNull { it.id == account && it.canImport(owner) }
    fun bucket(shop: String, seconds: Long, type: String): Bucket =
        Bucket(shop.trim().lowercase(), Instant.ofEpochSecond(seconds).atZone(zone).toLocalDate().toEpochDay(), type)
    fun key(bill: Bill): Bucket = bucket(bill.merchant, bill.seconds, bill.kind)
    val active = journal.filter { it.stage != Stage.Removed && it.stage != Stage.Skipped }
    val live = history.filter { it.coupleId == owner.pair.id && it.accountId == account }
    val rows = adjustedLedger(live, active).filter { it.txType == "income" || it.txType == "expense" }
    val byId = rows.associateBy { it.id }
    val byDay = rows.groupBy { bucket(it.note, it.occurredAt, it.txType) }
    val saved = active.filter { it.stage == Stage.Saved }
    val orders = saved.filter { it.bill.digest.isNotBlank() }.associateBy { it.bill.digest }
    val raw = live.associateBy { it.id }
    val orphaned = saved.filter { line ->
        val repair = line.repair ?: return@filter false
        line.account == account && (raw[repair.original.id] != repair.original || raw[line.transaction?.id] != line.transaction)
    }
    val blockedKeys = orphaned.mapTo(mutableSetOf()) { key(requireNotNull(it.repair).source) }
    val blockedOrders = orphaned.mapTo(mutableSetOf()) { it.bill.digest }
    val repaired = saved.mapNotNullTo(mutableSetOf()) { it.repair?.original?.id }
    val pending = active.filter { it.stage != Stage.Saved }.map { it.repair?.source ?: it.bill }
    val pendingOrders = pending.mapTo(mutableSetOf()) { it.digest }
    val pendingKeys = pending.mapTo(mutableSetOf(), ::key)
    val fileOrders = bills.groupingBy { it.digest }.eachCount()
    val fileKeys = bills.groupingBy(::key).eachCount()
    return bills.map { bill ->
        val k = key(bill)
        val order = orders[bill.digest]
        val exact = byId[order?.repair?.original?.id ?: order?.transaction?.id]
        val sameDay = byDay[k].orEmpty()
        val tx = exact ?: sameDay.singleOrNull()
        fun blocked(reason: String): Comparison = Comparison(bill, target, Finding.Unmatched, reason, tx)
        val result = when {
            target == null -> blocked("请选择可编辑的人民币账户")
            !bill.selectable -> blocked(bill.problem)
            bill.digest.isNotBlank() && fileOrders[bill.digest] != 1 -> blocked("文件内订单重复，请核对来源")
            k in pendingKeys || (bill.digest.isNotBlank() && bill.digest in pendingOrders) ->
                blocked("导入批次尚待核对，请先处理回执")
            k in blockedKeys || (bill.digest.isNotBlank() && bill.digest in blockedOrders) ->
                blocked("原单或补差已变化，请在导入记录核对本批次")
            order != null && (exact == null || exact.txType != bill.kind) -> blocked("原订单账户或方向不一致")
            tx != null && tx.amountCents == bill.amount && (exact != null || ':' !in bill.time ||
                tx.occurredAt in bill.seconds - 60..bill.seconds + 60) ->
                Comparison(bill, target, Finding.Matched, "金额一致", tx)
            bill.merchant.isBlank() || fileKeys[k] != 1 || sameDay.size > 1 && exact == null ->
                blocked("商户缺失或有多笔相近交易，请逐笔核对")
            bill.special && !(bill.kind == "income" && ("退款" in bill.status || "退款" in bill.category)) ->
                blocked("特殊交易请在导入中核对")
            tx == null -> Comparison(bill, target, Finding.Missing, "未找到同日同商户流水", posting = bill)
            tx.id in refundIds -> blocked("原单已关联退款，如需补差请先在对账中解绑")
            tx.id in repaired || tx.category.trim() in nonConsumption -> blocked("已有补差或属于非消费流水，请核对批次")
            exact == null && ':' in bill.time && tx.occurredAt !in bill.seconds - 60..bill.seconds + 60 ->
                blocked("同日流水时间不同，请核对原单")
            else -> {
                val delta = bill.amount - tx.amountCents
                val direction = if ((delta > 0) == (bill.kind == "income")) "收入" else "支出"
                val offset = bill.copy(merchant = "对账补差 · 原单尾号 " + tx.id.takeLast(6),
                    time = tx.occurredAt.ledgerTime(zone), seconds = tx.occurredAt, amount = kotlin.math.abs(delta),
                    direction = direction, category = "对账补差", status = "补差")
                Comparison(bill, target, Finding.Difference, "保留原单，只补差额", tx, offset)
            }
        }
        val posting = result.posting ?: return@map result
        val balance = requireNotNull(result.account).balanceCents
        val overflow = if (posting.kind == "income") balance > Long.MAX_VALUE - posting.amount
            else balance < Long.MIN_VALUE + posting.amount
        if (overflow) blocked("修正后余额超出范围，请核对账户") else result
    }
}

/** 确认前重新读取完整流水，余额、权限、原单或同订单批次变化都要重新确认。 */
internal fun BillState.stillCurrent(item: Comparison, zone: ZoneId): Boolean =
    item.posting != null && compare(listOf(item.bill), zone).single() == item
