package com.anki.loomi.finance

import com.anki.loomi.model.*
import java.time.ZoneOffset
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

/** 购物确认不能隐式分享商户、购物内容或通知原文。 */
class CheckoutTest {
    private val owner = Membership("me", Couple("pair", status = "active"))
    private val account = Account("id", "pair", "me", "personal", "钱包", 0, "CNY")
    private val item = TodoItem("a", "me", 0, Todo("面包", shopping = Product("早市", "2", "包", 500)))
    private val form = CheckoutForm("3.01", "2026-12-18 12:00:00", "id")
    private fun plan(input: CheckoutForm, rows: List<TodoItem> = listOf(item), target: Account = account) =
        input.plan(rows, owner, listOf(target), ZoneOffset.UTC)

    /** 已成交但回执断开，只接受原操作号、原账户和本人分项，不再发起第二笔。 */
    @Test fun missingReplyRecoversOnlyMatchingOrderWithoutRetry(): Unit = runTest {
        val tx = Transaction("t", "pair", "id", operatorId = "me", txType = "expense", amountCents = 301,
            category = "日用", note = "购物", occurredAt = 99)
        val request = CheckoutRequest("pair", Checkout("o", listOf(CartItem("a", 2)), "id", 99, 301,
            listOf(ExpensePart("日用", 301))), "Checkout")
        val done = item.copy(revision = 3, task = item.task.copy(done = true), assignee = "me",
            order = "o", transactions = listOf("t"))
        val book = TodoBook("pair", listOf(done), true)
        var attempts = 0
        val found = request.commit(owner, { attempts++; throw IOException() }, { book }, { listOf(tx) })
        assertEquals(listOf(tx), found)
        assertEquals(1, attempts)
        listOf(done.copy(order = "other"), done.copy(assignee = "other"), done.copy(transactions = emptyList())).forEach {
            assertThrows(IllegalArgumentException::class.java) { request.receipt(book.copy(items = listOf(it)), owner, listOf(tx)) }
        }
        assertThrows(IllegalArgumentException::class.java) { request.receipt(book, owner, listOf(tx.copy(amountCents = 300))) }
        try {
            request.commit(owner, { throw CancellationException() }, { error("cancelled") }, { error("cancelled") })
            fail()
        } catch (_: CancellationException) {}
    }

    @Test fun singlePaymentHidesPrivateFieldsAndLinksOnlyAfterChoice(): Unit {
        val notice = Bill("微信", "私有", "", 1, "支出", 301, "食品", "", "digest")
        val posted = plan(form.copy(notice = notice))!!.single()
        assertEquals(301L, posted.amount)
        assertEquals("购物", posted.merchant)
        assertEquals("digest", posted.digest)
        assertTrue(plan(form)!!.single().digest.isEmpty())
        assertNull(plan(form.copy(notice = notice.copy(amount = 302))))
        assertNull(plan(form.copy(notice = notice.copy(direction = "收入"))))
    }

    @Test fun splitsArePositiveAndExactToTheCent(): Unit {
        val input = form.copy(parts = listOf(Part("早饭","1"),Part("日用","2.01")))
        assertEquals(listOf(100L,201L), plan(input)!!.map { it.amount })
        listOf("3.00","3.02","3.010","-3.01","1e2","0").forEach { assertNull(plan(input.copy(total = it))) }
        assertNull(plan(input.copy(parts = listOf(Part("a","0"),Part("b","3.01")))))
        assertNull(plan(form.copy(time = "2026-02-30 12:00:00")))
    }

    @Test fun onlyClaimedSharedOrOwnPrivateSameListCanBeBought(): Unit {
        val shared = item.copy(revision = 1, owner = "partner", assignee = "me")
        assertNotNull(plan(form,listOf(shared)))
        listOf(shared.copy(assignee = ""),shared.copy(assignee = "partner"), item.copy(owner = "partner"),
            shared.copy(task = shared.task.copy(done = true))).forEach { assertNull(plan(form,listOf(it))) }
        assertNull(plan(form,listOf(item,item)))
        assertNull(plan(form,listOf(item,shared.copy(id = "b"))))
        assertNull(plan(form,listOf(item,item.copy(id = "b",task = item.task.copy(shopping = Product("另一店","1","件"))))))
        assertNull(plan(form,target = account.copy(currency = "USD")))
        assertNull(plan(form,target = account.copy(ownerUserId = "partner")))
        assertNull(plan(form,target = account.copy(coupleId = "old")))
    }
}
