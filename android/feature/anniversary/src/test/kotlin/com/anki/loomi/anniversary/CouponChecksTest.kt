package com.anki.loomi.anniversary

import com.anki.loomi.model.*
import org.junit.Assert.*
import org.junit.Test

/** 旧候选、他人回执及非目标券不能产生成功提示。 */
class CouponChecksTest {
    private val rule = CouponRule("r", "other", "早餐", 5, approved = true)
    private val offer = CouponWallet("me", listOf(rule))
    private val buy = CouponOrder(CouponAction.Buy, ruleId = rule.id)
    private val change = HabitChange("pair", "t", 3, HabitAction.Coupon, coupon = buy)
    private val ticket = Coupon("t", "r", "me", 5, 1, false, CouponState.Ready)

    /** 首次提交尚未可见时，同内容重试沿用编号，新内容不能占用旧编号。 */
    @Test fun editedProposalCannotReuseAnUnresolvedOperation(): Unit {
        val draft = CouponDrafts()
        draft.title = "早餐"
        val old = draft.submitProposal()
        assertEquals(old, draft.submitProposal())
        draft.cost = "8"
        val changed = draft.submitProposal()
        assertNotEquals(old, changed)
        draft.reconcile(CouponWallet("me", listOf(CouponRule(old, "me", "早餐", 5))))
        assertEquals("8", draft.cost)
        assertEquals(changed, draft.submitProposal())
    }

    @Test fun receiptRequiresCorrectPurchaseAndCost(): Unit {
        assertFalse(offer.permits("t", buy, 4))
        assertTrue(offer.permits("t", buy, 5))
        assertFalse(offer.confirms(change))
        assertFalse(offer.copy(tickets = listOf(ticket.copy(buyer = "other"))).confirms(change))
        assertFalse(offer.copy(tickets = listOf(ticket.copy(cost = 1))).confirms(change))
        val next = offer.copy(tickets = listOf(ticket))
        assertTrue(next.confirms(change))
        assertFalse(next.permits("t", buy, 5))
        val gift = CouponOrder(CouponAction.Gift)
        assertTrue(next.permits("t", gift, 0))
        val gifted = next.copy(tickets = listOf(ticket.copy(gifted = true)))
        assertFalse(gifted.permits("t", gift, 0))
        assertTrue(gifted.confirms(change.copy(coupon = gift)))
    }

    @Test fun pendingVotesMustMatchCurrentState(): Unit {
        val use = CouponOrder(CouponAction.ConfirmUse)
        val refund = CouponOrder(CouponAction.ConfirmRefund)
        val other = ticket.copy(gifted = true, state = CouponState.Refunding, requestedBy = "other")
        val pending = offer.copy(tickets = listOf(other))
        assertFalse(pending.permits("t", use, 0))
        assertTrue(pending.permits("t", refund, 0))
        assertFalse(pending.confirms(change.copy(coupon = refund)))
        val done = pending.copy(tickets = listOf(other.copy(state = CouponState.Refunded)))
        assertTrue(done.confirms(change.copy(coupon = refund)))
        assertFalse(done.confirms(change.copy(coupon = use)))
        assertFalse(done.permits("t", refund, 5))
    }
}
