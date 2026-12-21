package com.anki.loomi.finance

import androidx.compose.runtime.Immutable
import com.anki.loomi.model.Account
import com.anki.loomi.sync.ChatPayment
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
    val amount: Long, val direction: String, val category: String, val account: String = "", val transactionId: String = "",
)

@Immutable
internal data class BillReview(
    val bill: Bill, val match: BillMatch? = null, val candidate: Bill? = null, val linked: Boolean = false,
)

/** 在文件与在线流水之间共用商户、方向、金额索引；缺时分时以本地自然日为精度。 */
private data class Fingerprint(val shop: String, val kind: String, val cents: Long, val day: Long)

/** 历史摘要仅在原流水仍存在时生效，撤销后的交易可重新导入。 */
internal fun reviewBills(
    rows: List<Bill>, history: List<Transaction>, journal: List<BillLine>, zone: ZoneId, includeBatch: Boolean = true,
): List<BillReview> {
    val orders = mutableMapOf<String, BillMatch>()
    // 更新后的通知发布时间会变。没有商户时按事件摘要提示，不能静默丢弃同额新交易。
    val updates = mutableMapOf<String, BillMatch>()
    val dates = mutableMapOf<Fingerprint, BillMatch>()
    val coarse = mutableMapOf<Fingerprint, BillMatch>()
    val minutes = mutableMapOf<Pair<Fingerprint, Long>, BillMatch>()
    val fractions = mutableMapOf<Triple<Fingerprint, Long, String>, BillMatch>()
    val previous = journal.filter { it.stage == Stage.Saved }.associateBy { it.transaction?.id }
    fun index(entry: BillMatch, seconds: Long, digest: String, event: String, add: Boolean = true): BillMatch? {
        val exact = if (digest.isEmpty()) null else if (add) orders.putIfAbsent(digest, entry) else orders[digest]
        if (entry.merchant.isBlank() || seconds <= 0) {
            val eventKey = "$event/${entry.direction}/${entry.amount}"
            val update = if (event.isEmpty()) null else if (add) updates.putIfAbsent(eventKey, entry) else updates[eventKey]
            return exact?.copy(exact = true) ?: update
        }
        val day = Instant.ofEpochSecond(seconds).atZone(zone).toLocalDate().toEpochDay()
        val key = Fingerprint(entry.merchant.trim().lowercase(), entry.direction, entry.amount, day)
        val sameDay = if (add) dates.putIfAbsent(key, entry) else dates[key]
        // 多笔流水落在同一秒时，优先展示小数秒一致的原单，再按既有时间窗口提示。
        val fraction = entry.time.substringAfter('.', "")
        val precise = if (fraction.isEmpty()) null else {
            val stamp = Triple(key, seconds, fraction.padEnd(9, '0'))
            if (add) fractions.putIfAbsent(stamp, entry) else fractions[stamp]
        }
        val minute = seconds / 60
        val possible = if (':' !in entry.time) {
            if (add) coarse.putIfAbsent(key, entry)
            sameDay
        } else {
            val near = if (add) minutes.putIfAbsent(key to minute, entry) else minutes[key to minute]
            near ?: minutes[key to minute - 1] ?: minutes[key to minute + 1] ?: coarse[key]
        }
        return exact?.copy(exact = true) ?: precise ?: possible
    }
    // 中断或原单失效时，补差可能仍在账本。先按文件原金额建索引，防止普通导入重复全额记账。
    val live = if (journal.any { it.repair != null }) history.associateBy { it.id } else emptyMap()
    for (line in journal) {
        val incomplete = line.reconciled && (line.pending || line.stage == Stage.Uncertain)
        if (!incomplete && !line.staleRepair(live)) continue
        val source = line.repair?.source ?: line.bill
        val pending = BillMatch(false, "对账待核对", source.merchant, source.time, source.amount,
            source.direction, source.category, line.account)
        index(pending, source.seconds, source.digest, source.eventDigest)
    }
    // 已确认的补差应匹配原文件金额，不能把补差流水本身当成采购或退款。
    val repaired = previous.values.mapNotNull { it.repair }.associateBy { it.original.id }
    for (tx in adjustedLedger(history, journal)) {
        if (tx.txType !in setOf("income", "expense")) continue
        val old = repaired[tx.id]?.source ?: previous[tx.id]?.bill
        val time = old?.time?.takeIf { old.seconds == tx.occurredAt } ?: tx.occurredAt.ledgerTime(zone)
        val entry = BillMatch(false, old?.source ?: "账本", tx.note, time, tx.amountCents,
            if (tx.txType == "income") "收入" else "支出", tx.category, tx.accountId, tx.id)
        index(entry, tx.occurredAt, old?.digest.orEmpty(), old?.eventDigest.orEmpty())
    }
    val result = mutableListOf<BillReview>()
    for ((i, bill) in rows.withIndex()) {
        val entry = BillMatch(false, "第 ${i + 1} 笔 · ${bill.source}", bill.merchant, bill.time,
            bill.amount, bill.direction, bill.category)
        val duplicate = if (bill.selectable) index(entry, bill.seconds, bill.digest, bill.eventDigest, includeBatch) else null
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
    New("待同步"), Failed("失败"), Uncertain("待核对"), Conflict("重复待核对"), Saved("已同步"), Skipped("已跳过"), Removed("已撤销")
}

/** 每行独立写入加密档案，交易回包用于撤销前比较。 */
@Immutable @Serializable
internal data class BillLine(
    val batch: String, val created: Long, val index: Int, val bill: Bill, val account: String,
    val stage: Stage = Stage.New, val transaction: Transaction? = null,
    val repair: BillRepair? = null, val reconciled: Boolean = false, val existing: Boolean = false,
) {
    val pending: Boolean get() = stage == Stage.New || stage == Stage.Failed
    /** 只有尚未发送或明确失败的独立聊天单笔允许放弃。 */
    val chat: Boolean get() = bill.source == "聊天" && index == 0 && !existing && !reconciled && repair == null
    val discardable: Boolean get() = chat && pending && transaction == null

    /** 重试与人工核对使用同一组最新流水。另一人录入的共同支出也必须提示。 */
    fun chatMatch(history: List<Transaction>, zone: ZoneId): BillMatch? {
        if (!chat) return null
        val key = ChatPayment(account, bill.kind, bill.amount, bill.seconds)
        val tx = history.firstOrNull { key.matches(it.accountId, it.txType, it.amountCents, it.occurredAt) } ?: return null
        return BillMatch(false, "账本", tx.note, tx.occurredAt.ledgerTime(zone), tx.amountCents,
            bill.direction, tx.category, tx.accountId, tx.id)
    }

    /** 远端已删除或已撤销，批次只留状态与位置，不保留账单内容。 */
    fun removed(): BillLine = copy(stage = Stage.Removed, transaction = null, repair = null,
        bill = Bill("", "", "", 0, "", 0, "", "", ""))

    /** 只在完整在线查询后清除已删除流水。补差尚在时保留文件核对依据，但不留旧原单快照。 */
    fun afterOnlineRefresh(live: Set<String>): BillLine = when {
        stage == Stage.Saved && transaction?.id !in live -> removed()
        repair != null && repair.original.id.isNotEmpty() && repair.original.id !in live ->
            copy(repair = repair.copy(original = Transaction()))
        else -> this
    }

    /** 服务器备注只写商户，时间按服务器支持的秒精度发送。 */
    fun input(): TransactionInput = TransactionInput(accountId = account, txType = bill.kind,
        amountCents = bill.amount, category = bill.category, note = bill.merchant, occurredAt = bill.seconds)

    /** 仅供本人选择，已被其他批次认领的流水不能再次归入本批。 */
    fun linkable(live: List<Transaction>, owner: Membership, journal: List<BillLine>): List<Transaction> {
        if (!owner.writable || stage != Stage.Uncertain) return emptyList()
        val claimed = journal.mapNotNullTo(mutableSetOf()) { it.transaction?.id }
        return live.filter { tx ->
            tx.id.isNotBlank() && tx.id !in claimed && tx.coupleId == owner.pair.id && tx.operatorId == owner.uid &&
                tx.accountId == account && tx.occurredAt == bill.seconds && tx.txType == bill.kind &&
                tx.amountCents == bill.amount && tx.category == bill.category && tx.note == bill.merchant &&
                tx.toAccountId.isNullOrEmpty() && tx.receiptMediaId.isNullOrEmpty()
        }
    }

    /** 用户指认的完整快照必须仍在最新候选中，才恢复订单摘要与撤销权。 */
    fun link(chosen: Transaction, live: List<Transaction>, owner: Membership, journal: List<BillLine>): BillLine {
        require(chosen in linkable(live, owner, journal))
        return copy(stage = Stage.Saved, transaction = chosen)
    }

    /** 结果不确定须本人对照在线流水后明确选择。 */
    fun checked(missing: Boolean): BillLine {
        require(stage == Stage.Uncertain || stage == Stage.Conflict)
        return copy(stage = if (missing) Stage.New else Stage.Skipped)
    }
}

/** 中断后其他批次可能已入账。只与最新在线流水比对，待重试行之间不互相占位。 */
internal fun reviewRetry(
    lines: List<BillLine>, live: List<Transaction>, journal: List<BillLine>, zone: ZoneId,
): List<BillLine> {
    val reviewed = reviewBills(lines.map { it.bill }, live, journal, zone, includeBatch = false)
    return lines.mapIndexed { index, line ->
        val match = if (line.chat) line.chatMatch(live, zone) else reviewed[index].match
        if (line.pending && match != null) line.copy(stage = Stage.Conflict) else line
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
        if (line.existing || line.stage != Stage.Saved || live.operatorId != owner.uid || live.coupleId != owner.pair.id ||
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
