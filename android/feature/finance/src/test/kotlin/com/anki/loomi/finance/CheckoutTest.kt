package com.anki.loomi.finance

import com.anki.loomi.model.*
import java.time.ZoneOffset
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
        val found = request.receipt(book,owner,listOf(tx))
        assertEquals(listOf(tx), found)
        listOf(done.copy(order = "other"), done.copy(assignee = "other"), done.copy(transactions = emptyList())).forEach {
            assertThrows(IllegalArgumentException::class.java) { request.receipt(book.copy(items = listOf(it)), owner, listOf(tx)) }
        }
        assertThrows(IllegalArgumentException::class.java) { request.receipt(book, owner, listOf(tx.copy(amountCents = 300))) }
    }

    /** 重启后按原号核实拆分，原通知无法再进入普通导入、文件关联和第二个购物清单。 */
    @Test fun heldNoticeSurvivesRestartUntilDefinitiveOutcome(): Unit {
        val notice = Bill("微信", "商户", form.time, 99, "支出", 3000, "食品", "", "digest", eventDigest = "event")
        val input = form.copy(total = "30", notice = notice, parts = listOf(Part("食品","10"),Part("日用","20")))
        val rows = listOf(item.copy(revision = 2, assignee = owner.uid))
        val lines = newBatch("o", 99, plan(input, rows)!!, account, owner)
        val held = HeldCheckout.create(owner, rows, lines, notice, null)
        val box = PaymentInbox().add(notice).reserve(held).snapshot(owner.key).payload.toInbox()
        assertEquals(held, box.held)
        assertTrue(box.pending.isEmpty())
        assertTrue(box.add(notice.copy(digest = "update")).pending.isEmpty())
        assertThrows(IllegalArgumentException::class.java) { box.consume(setOf(notice.digest)) }
        assertThrows(IllegalArgumentException::class.java) { box.reserve(held) }
        val no = TodoBook("pair", emptyList(), shopping = true, resolved = "o")
        assertEquals(listOf(notice), box.finish(no, owner).first.pending)
        assertThrows(IllegalArgumentException::class.java) { box.finish(no.copy(resolved = "other"), owner) }
        val txs = lines.map { line -> Transaction("t"+line.index, "pair","id", operatorId = "me", txType = "expense",
            amountCents = line.bill.amount, category = line.bill.category, occurredAt = line.bill.seconds, note = "购物") }
        val yes = no.copy(committed = true, receipt = listOf("t0","t1"), posted = txs)
        listOf(txs[0].copy(operatorId = "partner"), txs[0].copy(category = "变更"), txs[0].copy(note = "变更")).forEach {
            assertThrows(IllegalArgumentException::class.java) { box.finish(yes.copy(posted = listOf(it,txs[1])),owner) }
        }
        val result = box.finish(yes,owner)
        assertNull(result.first.held)
        assertTrue(result.first.pending.isEmpty())
        assertEquals(txs,result.second.map { it.transaction })
        val removed = box.finish(yes.copy(receipt = listOf("", "t1"), posted = txs.drop(1)),owner)
        assertEquals(listOf(Stage.Removed,Stage.Saved), removed.second.map { it.stage })
        assertThrows(IllegalArgumentException::class.java) { box.finish(yes,owner.copy(uid = "other")) }
    }

    /** 共同账户双方的同额支出都要提示，但伴侣流水不能作为本人购物回执。 */
    @Test fun sharedPartnerExpenseTriggersWarningButNeverGrantsLink(): Unit {
        val member = owner.copy(pair = owner.pair.copy(partnerId = "partner"))
        val shared = account.copy(poolType = "shared", ownerUserId = null)
        val time = plan(form)!!.single().seconds
        val tx = Transaction("partner-tx","pair","id",operatorId = "partner",txType = "expense",amountCents = 301,
            category = "日用",note = "购物",occurredAt = time)
        assertTrue(tx.matches(member, shared.id, 301, time))
        assertFalse(tx.copy(coupleId = "old").matches(member, shared.id, 301, time))
        assertFalse(tx.copy(occurredAt = time - 3601).matches(member, shared.id, 301, time))
        assertNull(form.copy(link = tx).plan(listOf(item), member, listOf(shared), ZoneOffset.UTC))
        val self = tx.copy(operatorId = owner.uid)
        assertNotNull(form.copy(link = self).plan(listOf(item), member, listOf(shared), ZoneOffset.UTC))
    }

    @Test fun priorExpenseLinkIsRecheckedAndNotOwnedByImportUndo(): Unit {
        val line = newBatch("o", 99, plan(form)!!,account,owner).single()
        val tx = Transaction("t","pair","id",operatorId = "me",txType = "expense",amountCents = 301,
            category = "旧账",note = "原备注",occurredAt = line.bill.seconds)
        val linked = form.copy(link = tx)
        assertEquals("旧账", plan(linked)!!.single().category)
        assertNull(plan(linked.copy(link = tx.copy(operatorId = "partner"))))
        assertNull(plan(linked.copy(link = tx.copy(amountCents = 300))))
        assertNull(plan(linked.copy(link = tx.copy(accountId = "other"))))
        assertNull(plan(linked.copy(link = tx.copy(coupleId = "old"))))
        val historical = line.copy(stage = Stage.Saved,transaction = tx, existing = true)
        assertTrue(undoReview(listOf(historical),listOf(tx),listOf(account),owner).isEmpty())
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
