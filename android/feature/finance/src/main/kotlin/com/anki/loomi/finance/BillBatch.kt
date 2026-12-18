package com.anki.loomi.finance

import androidx.compose.runtime.Immutable
import com.anki.loomi.model.Account
import com.anki.loomi.model.Membership
import com.anki.loomi.model.RequestFailure
import com.anki.loomi.model.Transaction
import com.anki.loomi.model.TransactionInput
import com.anki.loomi.model.editableBy
import com.anki.loomi.model.ledgerTime
import java.time.Instant
import java.time.ZoneId
import kotlinx.coroutines.CancellationException
import kotlinx.serialization.Serializable

/** 账单以人民币计价，不按汇率猜测目标账户。 */
internal fun Account.canImport(owner: Membership): Boolean =
    owner.writable && coupleId == owner.pair.id && currency == "CNY" && editableBy(owner.uid)

/** 原单信息仅用于对照，绝不自动将疑似重复绑定到已有流水。 */
@Immutable
internal data class BillMatch(
    val exact: Boolean, val source: String, val merchant: String, val time: String,
    val amount: Long, val direction: String, val category: String, val account: String = "",
)

@Immutable
internal data class BillReview(val bill: Bill, val match: BillMatch? = null)

/** 在文件与在线流水之间共用商户、方向、金额索引；缺时分时以本地自然日为精度。 */
private data class Fingerprint(val shop: String, val kind: String, val cents: Long, val day: Long)

/** 历史摘要仅在原流水仍存在时生效，撤销后的交易可重新导入。 */
internal fun reviewBills(
    rows: List<Bill>, history: List<Transaction>, journal: List<BillLine>, zone: ZoneId,
): List<BillReview> {
    val orders = mutableMapOf<String, BillMatch>()
    val dates = mutableMapOf<Fingerprint, BillMatch>()
    val coarse = mutableMapOf<Fingerprint, BillMatch>()
    val minutes = mutableMapOf<Pair<Fingerprint, Long>, BillMatch>()
    val previous = journal.filter { it.stage == Stage.Saved }.associateBy { it.transaction?.id }
    fun index(entry: BillMatch, seconds: Long, digest: String): BillMatch? {
        val exact = if (digest.isEmpty()) null else orders.putIfAbsent(digest, entry)
        if (entry.merchant.isBlank() || seconds <= 0) return exact?.copy(exact = true)
        val day = Instant.ofEpochSecond(seconds).atZone(zone).toLocalDate().toEpochDay()
        val key = Fingerprint(entry.merchant.trim().lowercase(), entry.direction, entry.amount, day)
        val sameDay = dates.putIfAbsent(key, entry)
        val minute = seconds / 60
        val possible = if (':' !in entry.time) {
            coarse.putIfAbsent(key, entry)
            sameDay
        } else {
            val near = minutes.putIfAbsent(key to minute, entry)
            near ?: minutes[key to minute - 1] ?: minutes[key to minute + 1] ?: coarse[key]
        }
        return exact?.copy(exact = true) ?: possible
    }
    for (tx in history) {
        if (tx.txType !in setOf("income", "expense")) continue
        val old = previous[tx.id]?.bill
        val time = old?.time?.takeIf { old.seconds == tx.occurredAt } ?: tx.occurredAt.ledgerTime(zone)
        val entry = BillMatch(false, old?.source ?: "账本", tx.note, time, tx.amountCents,
            if (tx.txType == "income") "收入" else "支出", tx.category, tx.accountId)
        index(entry, tx.occurredAt, old?.digest.orEmpty())
    }
    val result = mutableListOf<BillReview>()
    for ((i, bill) in rows.withIndex()) {
        val entry = BillMatch(false, "第 ${i + 1} 笔 · ${bill.source}", bill.merchant, bill.time,
            bill.amount, bill.direction, bill.category)
        val duplicate = if (bill.selectable) index(entry, bill.seconds, bill.digest) else null
        result += BillReview(bill, duplicate)
    }
    return result
}

/** 一键选择始终重置旧的手动决定。 */
internal fun List<BillReview>.selectNormal(): List<BillReview> =
    map { it.copy(bill = it.bill.copy(selected = it.bill.normal && it.match == null)) }

/** 只替换已选行，不改变状态与匹配结果。 */
internal fun List<BillReview>.categorize(category: String): List<BillReview> =
    map { if (it.bill.selected) it.copy(bill = it.bill.copy(category = category.trim())) else it }

/** 只有 New、Failed 可以直接发起请求。进程中断时 Uncertain 不自动重发。 */
internal enum class Stage(val label: String) {
    New("待同步"), Failed("失败"), Uncertain("待核对"), Saved("已同步"), Skipped("已跳过"), Removed("已撤销")
}

/** 每行独立写入加密档案，交易回包用于撤销前比较。 */
@Immutable @Serializable
internal data class BillLine(
    val batch: String, val created: Long, val index: Int, val bill: Bill, val account: String,
    val stage: Stage = Stage.New, val transaction: Transaction? = null,
) {
    val pending: Boolean get() = stage == Stage.New || stage == Stage.Failed

    /** 远端已删除或已撤销，批次只留状态与位置，不保留账单内容。 */
    fun removed(): BillLine = copy(stage = Stage.Removed, transaction = null,
        bill = Bill("", "", "", 0, "", 0, "", "", ""))

    /** 服务器备注只写商户，时间按服务器支持的秒精度发送。 */
    fun input(): TransactionInput = TransactionInput(accountId = account, txType = bill.kind,
        amountCents = bill.amount, category = bill.category, note = bill.merchant, occurredAt = bill.seconds)

    /** 结果不确定须本人对照在线流水后明确选择。 */
    fun checked(missing: Boolean): BillLine {
        require(stage == Stage.Uncertain)
        return copy(stage = if (missing) Stage.New else Stage.Skipped)
    }
}

/** 确认前最后一道权限与字段校验。 */
internal fun newBatch(id: String, created: Long, rows: List<Bill>, account: Account, owner: Membership): List<BillLine> {
    require(account.canImport(owner))
    val selected = rows.filter { it.selected }
    require(selected.isNotEmpty() && selected.all { it.selectable && it.category.length <= 100 })
    return selected.mapIndexed { i, bill -> BillLine(id, created, i, bill, account.id) }
}

/** 先落盘再发请求，超时、服务异常与中止均保留待核对状态。 */
internal suspend fun submitBills(
    lines: List<BillLine>, valid: suspend () -> Boolean,
    persist: suspend (BillLine) -> Unit, send: suspend (BillLine) -> Transaction,
): Unit {
    for (line in lines) {
        if (!line.pending) continue
        if (!valid()) return
        val uncertain = line.copy(stage = Stage.Uncertain)
        persist(uncertain)
        if (!valid()) return
        val result = try {
            val tx = send(line)
            if (tx.id.isBlank() || tx.accountId != line.account) return
            line.copy(stage = Stage.Saved, transaction = tx)
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (failure: RequestFailure) {
            if (failure.status !in listOf(400, 401, 403, 404, 409, 422, 429)) return
            line.copy(stage = Stage.Failed)
        } catch (_: Exception) {
            return
        }
        if (!valid()) return
        persist(result)
    }
}

/** 不在本批、已删除、不可写或改为转账的流水不可撤销。 */
@Immutable
internal data class UndoBill(val line: BillLine, val live: Transaction) {
    val changed: Boolean get() = line.transaction != live
}

internal fun undoReview(
    lines: List<BillLine>, transactions: List<Transaction>, accounts: List<Account>, owner: Membership,
): List<UndoBill> {
    val byId = transactions.associateBy { it.id }
    val editable = accounts.filter { it.canImport(owner) }.map { it.id }.toSet()
    return lines.mapNotNull { line ->
        val live = byId[line.transaction?.id] ?: return@mapNotNull null
        if (line.stage != Stage.Saved || live.operatorId != owner.uid || live.coupleId != owner.pair.id ||
            live.accountId !in editable || live.txType !in setOf("income", "expense")) return@mapNotNull null
        UndoBill(line, live)
    }
}

/** 修改过的流水必须逐条勾选。 */
internal fun List<UndoBill>.approved(checked: Set<String>): List<UndoBill> =
    filter { !it.changed || it.live.id in checked }

/** 按实时金额反向计算目标账户余额。 */
internal fun List<UndoBill>.balanceAfter(account: Account, checked: Set<String>): Long =
    account.balanceCents + approved(checked).filter { it.live.accountId == account.id }
        .sumOf { if (it.live.txType == "expense") it.live.amountCents else -it.live.amountCents }
