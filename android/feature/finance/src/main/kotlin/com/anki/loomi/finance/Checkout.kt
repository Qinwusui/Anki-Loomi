package com.anki.loomi.finance

import androidx.compose.runtime.Immutable
import com.anki.loomi.model.*
import java.time.ZoneId

/** 拆分为显式操作，默认把全部实付记在一个分类。 */
@Immutable
internal data class Part(val category: String = "", val amount: String = "")

/** 仅在本次核对中保留金额和通知候选，关联本身不会改动收件箱。 */
@Immutable
internal data class CheckoutForm(
    val total: String = "", val time: String = "", val account: String = "",
    val category: String = "购物", val parts: List<Part> = emptyList(), val notice: Bill? = null, val link: Transaction? = null,
) {
    /** 以整数分相减，拒绝空分类、不足一分、跨清单和混用本机与共享项。 */
    fun plan(rows: List<TodoItem>, owner: Membership, accounts: List<Account>, zone: ZoneId): List<Bill>? {
        if (rows.size !in 1..50 || rows.distinctBy { it.id }.size != rows.size ||
            rows.any { !it.purchasable(owner.uid) } || rows.any { (it.revision == 0L) != (rows.first().revision == 0L) ||
                it.task.shopping?.list != rows.first().task.shopping?.list }) return null
        if (accounts.none { it.id == account && it.canImport(owner) }) return null
        val seconds = time.ledgerSeconds(zone, notice?.seconds) ?: return null
        var remaining = parseReceiptCents(total) ?: return null
        if (notice != null && (!notice.normal || notice.kind != "expense" || notice.amount != remaining)) return null
        // 已有流水仅建立关联，使用真实分类和时间，不改写该笔流水。
        if (link != null) {
            if (!link.canLinkPurchase(owner, account, remaining, seconds)) return null
            return listOf(Bill("购物关联", "购物", link.occurredAt.ledgerTime(zone), link.occurredAt,
                "支出", remaining, link.category, "", notice?.digest.orEmpty(), selected = true,
                eventDigest = notice?.eventDigest.orEmpty()))
        }
        if (parts.isNotEmpty() && parts.size !in 2..20) return null
        val entries = parts.ifEmpty { listOf(Part(category, total)) }.mapIndexed { i, part ->
            val value = parseReceiptCents(part.amount) ?: return null
            val name = part.category.trim()
            if (value !in 1..remaining || name.length !in 1..100 || name.any(Char::isISOControl)) return null
            remaining -= value
            val source = notice?.takeIf { i == 0 }
            Bill("购物", "购物", time, seconds, "支出", value, name, "", source?.digest.orEmpty(),
                selected = true, eventDigest = source?.eventDigest.orEmpty())
        }
        return entries.takeIf { remaining == 0L }
    }
}

/** 只接受本次操作的全部回执，按服务端记录的顺序核对每行。 */
internal fun CheckoutRequest.receipt(book: TodoBook, owner: Membership, live: List<Transaction>): List<Transaction> {
    require(couple == owner.pair.id && owner.writable && book.couple == couple && book.shopping)
    val items = book.items.associateBy { it.id }
    val ids = checkout.items.map { ref ->
        val item = items.getValue(ref.id)
        require(item.revision == ref.revision + 1 && item.task.done && item.assignee == owner.uid && item.order == checkout.order)
        item.transactions
    }.distinct().single()
    require(ids.size == checkout.parts.size && ids.distinct().size == ids.size)
    val posted = live.associateBy { it.id }
    return ids.mapIndexed { index, id ->
        val line = checkout.parts[index]
        val tx = posted.getValue(id)
        require(tx.coupleId == couple && tx.operatorId == owner.uid && tx.accountId == checkout.account &&
            tx.category == line.category && tx.amountCents == line.amount && tx.occurredAt == checkout.seconds &&
            tx.txType == "expense" && (if (checkout.link.isEmpty()) tx.note == "购物" else tx.id == checkout.link) && tx.id.isNotEmpty())
        tx
    }
}

/** 同配对同账户的同额支出均应提醒，共同账户可能已由伴侣记账。 */
internal fun Transaction.matches(owner: Membership, account: String, total: Long, seconds: Long): Boolean =
    id.isNotBlank() && owner.writable && coupleId == owner.pair.id &&
        (operatorId == owner.uid || (operatorId.isNotBlank() && operatorId == owner.pair.partnerId)) &&
        accountId == account && txType == "expense" && amountCents == total && occurredAt in (seconds - 3600)..(seconds + 3600)


/** 只有本人支出才能作为购物关联和恢复的凭证。 */
internal fun Transaction.canLinkPurchase(owner: Membership, account: String, total: Long, seconds: Long): Boolean =
    operatorId == owner.uid && matches(owner, account, total, seconds)
