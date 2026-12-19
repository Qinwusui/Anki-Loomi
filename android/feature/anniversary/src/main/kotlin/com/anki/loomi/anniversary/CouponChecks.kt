package com.anki.loomi.anniversary

import com.anki.loomi.model.*

/** 只允许当前账本仍支持的动作。最终权限与余额由配对事务裁定。 */
internal fun CouponWallet.permits(id: String, op: CouponOrder, available: Long): Boolean {
    val rule = rules.firstOrNull { it.id == id }
    val ticket = tickets.firstOrNull { it.id == id }
    return when (op.kind) {
        CouponAction.Propose -> rule == null && ticket == null && op.title.isNotBlank() && op.title.length <= 80 && op.cost > 0
        CouponAction.Approve -> rule != null && !rule.closed && !rule.approved && rule.author != viewer
        CouponAction.Close -> rule != null && !rule.closed
        CouponAction.Buy -> rule == null && ticket == null && rules.any {
            it.id == op.ruleId && it.approved && !it.closed && it.cost in 1L..available
        }
        CouponAction.Use, CouponAction.Gift, CouponAction.Refund, CouponAction.AskRefund,
        CouponAction.ConfirmUse, CouponAction.ConfirmRefund, CouponAction.Dismiss ->
            ticket != null && op.kind in ticket.actions(viewer)
    }
}

/** 成功必须有目标回执，不能把旧服回包或另一次操作的状态当作本次成功。 */
internal fun CouponWallet.confirms(change: HabitChange): Boolean {
    val op = change.coupon ?: return false
    val rule = rules.firstOrNull { it.id == change.id }
    val ticket = tickets.firstOrNull { it.id == change.id }
    return when (op.kind) {
        CouponAction.Propose -> rule?.author == viewer && rule.title == op.title && rule.cost == op.cost
        CouponAction.Approve -> rule?.approved == true && !rule.closed && rule.author != viewer
        CouponAction.Close -> rule?.closed == true
        CouponAction.Buy -> ticket?.buyer == viewer && ticket.ruleId == op.ruleId && ticket.state == CouponState.Ready &&
            !ticket.gifted && rules.any { it.id == op.ruleId && it.cost == ticket.cost }
        CouponAction.Gift -> ticket?.gifted == true && ticket.buyer == viewer
        CouponAction.Use -> ticket?.state == CouponState.Using && ticket.requestedBy == viewer
        CouponAction.AskRefund -> ticket?.state == CouponState.Refunding && ticket.requestedBy == viewer
        CouponAction.ConfirmUse -> ticket?.state == CouponState.Used && ticket.requestedBy != viewer
        CouponAction.Refund -> ticket?.state == CouponState.Refunded && !ticket.gifted && ticket.buyer == viewer
        CouponAction.ConfirmRefund -> ticket?.state == CouponState.Refunded && ticket.gifted && ticket.requestedBy != viewer
        CouponAction.Dismiss -> ticket?.state == CouponState.Ready
    }
}
