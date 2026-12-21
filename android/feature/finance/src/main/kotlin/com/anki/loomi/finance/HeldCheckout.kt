package com.anki.loomi.finance

import androidx.compose.runtime.Immutable
import com.anki.loomi.model.*
import kotlinx.serialization.Serializable

/** 本人当前配对的加密收件箱只允许一笔未决共享购物，避免重启后丢失通知与订单的对应关系。 */
@Immutable @Serializable
internal data class HeldCheckout(val uid: String, val request: CheckoutRequest, val lines: List<BillLine>,
    val notice: Bill?) {
    /** 只传操作号，不重传原金额或触发记账。 */
    fun query(): TodoChange = TodoChange(request.couple, request.checkout.order, 0, TodoAction.ResolveCheckout)

    companion object {
        /** 本机保留所选版本与金额，商品内容和通知原文不进入请求。 */
        fun create(owner: Membership, rows: List<TodoItem>, lines: List<BillLine>, notice: Bill?,
            link: Transaction?): HeldCheckout {
            val first = lines.first()
            val cart = Checkout(first.batch, rows.map { CartItem(it.id, it.revision) }, first.account, first.bill.seconds,
                lines.sumOf { it.bill.amount }, lines.map { ExpensePart(it.bill.category, it.bill.amount) }, link?.id.orEmpty())
            return HeldCheckout(owner.uid, CheckoutRequest(owner.pair.id, cart, "Checkout"), lines, notice)
        }
    }
}

/** 取走关联通知，包括同一系统事件的重复更新，旧页面的 consume 也会因缺少记录而拒绝。 */
internal fun PaymentInbox.reserve(order: HeldCheckout): PaymentInbox {
    require(held == null)
    val notice = order.notice ?: return copy(held = order)
    require(notice in pending)
    return copy(pending = pending.filterNot { notice.sameEvent(it) }, held = order)
}

/** 只接受当前买家和同一操作号的确定答复，已撤销分项清空内容，绝不创建可重发的分项。 */
internal fun PaymentInbox.finish(book: TodoBook, owner: Membership): Pair<PaymentInbox, List<BillLine>> {
    val order = requireNotNull(held)
    val cart = order.request.checkout
    require(owner.writable && owner.uid == order.uid && owner.pair.id == order.request.couple &&
        book.couple == owner.pair.id && book.shopping && book.resolved == cart.order)
    if (!book.committed) {
        require(book.receipt.isEmpty() && book.posted.isEmpty())
        return copy(held = null, pending = listOfNotNull(order.notice) + pending) to emptyList()
    }
    require(book.receipt.size == order.lines.size)
    val live = book.posted.associateBy { it.id }
    val lines = order.lines.mapIndexed { index, line ->
        val id = book.receipt[index]
        if (id.isEmpty()) return@mapIndexed line.removed()
        val tx = requireNotNull(live[id])
        require(tx.canLinkPurchase(owner, line.account, line.bill.amount, line.bill.seconds) &&
            tx.occurredAt == line.bill.seconds && tx.category == line.bill.category &&
            if (cart.link.isEmpty()) tx.note == "购物" else tx.id == cart.link)
        line.copy(stage = Stage.Saved, transaction = tx, existing = cart.link.isNotEmpty())
    }
    return copy(held = null) to lines
}
