package com.anki.loomi.model

import org.junit.Assert.*
import org.junit.Test

/** 赠送改变持有人，退款记录仍属于原兑换人。 */
class CouponTest {
    private val ticket = Coupon("t", "r", "me", 3, 20, false, CouponState.Ready)

    @Test fun holderAndRefundAreIndependent(): Unit {
        assertTrue(CouponAction.Refund in ticket.actions("me"))
        assertTrue(ticket.actions("other").isEmpty())
        val sent = ticket.copy(gifted = true)
        assertEquals(listOf(CouponAction.AskRefund), sent.actions("me"))
        assertTrue(CouponAction.Use in sent.actions("other"))
        val refund = sent.copy(state = CouponState.Refunding, requestedBy = "other")
        assertEquals(listOf(CouponAction.Dismiss), refund.actions("other"))
        assertTrue(CouponAction.ConfirmRefund in refund.actions("me"))
        val use = sent.copy(state = CouponState.Using, requestedBy = "other")
        assertTrue(CouponAction.ConfirmUse in use.actions("me"))
        assertFalse(CouponAction.ConfirmUse in use.actions("other"))
        assertTrue(use.copy(state = CouponState.Used).actions("me").isEmpty())
        val done = refund.copy(state = CouponState.Refunded, endedAt = 42)
        assertTrue(done.actions("other").isEmpty())
        assertEquals(listOf(20L to -3L, 42L to 3L), done.entries("me"))
        assertTrue(done.entries("other").isEmpty())
        assertEquals(listOf(20L to -3L), use.entries("me"))
    }

    @Test fun pendingRequiresDifferentParticipant(): Unit {
        val proposal = CouponRule("r", "me", "周末早餐", 3)
        val wallet = CouponWallet("other", listOf(proposal), listOf(ticket.copy(state = CouponState.Using, requestedBy = "me")))
        assertEquals(2, wallet.pending)
        assertEquals(0, wallet.copy(viewer = "me").pending)
        assertEquals(1, wallet.copy(rules = listOf(proposal.copy(approved = true))).pending)
    }
}
