package com.anki.loomi.finance

import com.anki.loomi.model.Account
import com.anki.loomi.model.Couple
import com.anki.loomi.model.Membership
import com.anki.loomi.model.RequestFailure
import com.anki.loomi.model.Transaction
import java.io.IOException
import java.time.ZoneId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

/** 从双来源输入一直覆盖到远端流水与结果不确定时的重新进入。 */
class BillBatchTest {
    private val zone = ZoneId.of("Asia/Shanghai")
    private val owner = Membership("me", Couple(id = "pair", status = "active"))
    private val account = Account("own", "pair", "me", "personal", "个人", 5000, "CNY")
    private val wechat = "交易时间,交易类型,交易对方,收/支,金额(元),当前状态,交易单号\n"
    private val alipay = "交易时间,交易分类,交易对方,收/支,金额(元),交易状态,交易订单号\n"
    private fun sample(id: String, time: String = "2026-12-01 08:15:30", provider: String = wechat): Bill =
        readBills((provider + "$time,餐饮,店,支出,5.50,支付成功,$id").toByteArray(), zone).single()

    @Test fun sameOrderIsExactAcrossDatesButOtherProvidersNeedMerchantTimeAndAmount() {
        val row = sample("a")
        val other = sample("a", "2026-12-01 08:15", alipay)
        val plan = reviewBills(listOf(row, sample("a", "2026-12-02"), other,
            other.copy(merchant = "店2", digest = ""), other.copy(direction = "收入", digest = ""), other.copy(amount = 777, digest = "")),
            emptyList(), emptyList(), zone)
        assertNull(plan.first().match)
        assertTrue(plan[1].match!!.exact)
        assertFalse(plan[2].match!!.exact)
        assertEquals(4, plan.selectNormal().count { it.bill.selected })
        assertEquals("店", plan[2].match!!.merchant)
        assertEquals("地铁", plan.selectNormal().categorize("地铁").first().bill.category)
        assertEquals("餐饮", plan.selectNormal().categorize("地铁")[1].bill.category)
    }

    @Test fun historicalMatchesAreScopedAndRememberOriginalTimePrecision() {
        val first = lines().first()
        val tx = completed(first)
        val saved = first.copy(stage = Stage.Saved, transaction = tx)
        val review = reviewBills(listOf(sample("a"), sample("b", "2026-12-01", alipay)),
            listOf(tx), listOf(saved), zone)
        assertTrue(review.first().match!!.exact)
        assertFalse(review.last().match!!.exact)
        assertFalse(review.selectNormal().any { it.bill.selected })
        assertTrue(reviewBills(listOf(sample("a")), emptyList(), listOf(saved), zone).single().match == null)
        assertFalse(account.copy(ownerUserId = "partner").canImport(owner))
        assertFalse(account.copy(coupleId = "other").canImport(owner))
        assertFalse(account.copy(currency = "USD").canImport(owner))
        assertTrue(account.canImport(owner))
    }

    private fun lines() = newBatch("batch", 100, listOf(sample("a"), sample("b"), sample("c"))
        .map { it.copy(selected = true) }, account, owner)
    private fun completed(line: BillLine) = Transaction(id = "tx" + line.index, coupleId = "pair", accountId = "own",
        operatorId = "me", txType = "expense", amountCents = 550, category = "餐饮", note = "店",
        occurredAt = line.bill.seconds)

    @Test fun ambiguousFailureNeverRetriesUntilCheckedAndRejectedOnlyRetriesOnce() = runTest {
        val journal = lines().toMutableList()
        val sent = mutableListOf<Int>()
        suspend fun submit(): Unit = submitBills(journal.toList(), { true }, { journal[it.index] = it }) { line ->
            assertEquals(Stage.Uncertain, journal[line.index].stage)
            assertEquals("店", line.input().note)
            assertEquals(line.bill.seconds, line.input().occurredAt)
            sent += line.index
            if (sent.size == 2) throw RequestFailure(400, "无效")
            if (sent.size == 3) throw IOException()
            completed(line)
        }
        submit()
        assertEquals(listOf(Stage.Saved, Stage.Failed, Stage.Uncertain), journal.map { it.stage })
        submit()
        submit()
        assertEquals(listOf(0, 1, 2, 1), sent)
        journal[2] = journal[2].checked(missing = true)
        submit()
        assertEquals(listOf(0, 1, 2, 1, 2), sent)
        assertTrue(journal.all { it.stage == Stage.Saved })
    }

    @Test fun retryOfInterruptedBatchDoesNotChargeAnOrderSavedInAnotherBatch() = runTest {
        val failed = lines()[1].copy(stage = Stage.Failed)
        val other = failed.copy(batch = "newer", stage = Stage.Saved, transaction = completed(failed))
        val live = listOf(completed(failed))
        val partial = listOf(lines()[0].copy(stage = Stage.Skipped), failed)
        val checked = reviewRetry(partial, live, partial + other, zone)
        assertEquals(Stage.Conflict, checked[1].stage)
        submitBills(checked, { true }, { fail("不得发送或标记正在发送") }) { error("重复扣款") }
        val fresh = failed.copy(bill = failed.bill.copy(digest = "", merchant = "不同商家"))
        assertTrue(reviewRetry(listOf(fresh), live, partial + other, zone).single().pending)
        assertEquals(Stage.Conflict, reviewRetry(listOf(failed), live, partial, zone).single().stage)
    }

    @Test fun uncertainCanOnlyLinkAnUnclaimedMatchingTransactionByItsOwner() {
        val line = lines().first().copy(stage = Stage.Uncertain)
        val original = completed(line)
        val candidates = listOf(original, original.copy(id = "other", operatorId = "other"),
            original.copy(id = "old", coupleId = "old"), original.copy(id = "diff", note = "不一致"),
            original.copy(id = "time", occurredAt = original.occurredAt + 1),
            original.copy(id = "category", category = "不一致"), original.copy(id = "claimed"))
        val claimed = line.copy(batch = "different", transaction = candidates.last(), stage = Stage.Saved)
        val eligible = line.linkable(candidates, owner, listOf(line, claimed))
        assertEquals(listOf(original), eligible)
        val linked = line.link(original, candidates, owner, listOf(line, claimed))
        assertEquals(Stage.Saved, linked.stage)
        assertEquals(original, undoReview(listOf(linked), candidates, listOf(account), owner).single().live)
        assertTrue(reviewBills(listOf(sample("a")), candidates, listOf(linked), zone).single().match!!.exact)
        assertEquals(Stage.Skipped, line.checked(false).stage)
        assertThrows(IllegalArgumentException::class.java) { line.link(original, emptyList(), owner, listOf(line)) }
        assertTrue(line.copy(stage = Stage.Conflict).linkable(candidates, owner, emptyList()).isEmpty())
        assertTrue(line.linkable(candidates, owner.copy(uid = "ex"), emptyList()).isEmpty())
    }

    @Test fun pairingChangeOrCancellationStopsWritesImmediately() = runTest {
        var valid = true
        val saved = mutableListOf<BillLine>()
        submitBills(lines(), { valid }, { saved += it }) {
            valid = false
            completed(it)
        }
        assertEquals(listOf(Stage.Uncertain), saved.map { it.stage })
        try {
            submitBills(lines(), { true }, { saved += it }) { throw CancellationException() }
            fail()
        } catch (_: CancellationException) {
            assertEquals(Stage.Uncertain, saved.last().stage)
        }
    }

    @Test fun deletedTransactionsLeaveNoMerchantOrDigestInJournal() {
        val line = lines().first()
        val saved = line.copy(stage = Stage.Saved, transaction = completed(line))
        val removed = saved.removed()
        assertEquals(Stage.Removed, removed.stage)
        assertNull(removed.transaction)
        assertTrue(removed.bill.digest.isEmpty())
        assertTrue(removed.bill.merchant.isEmpty())
        assertEquals(0L, removed.bill.amount)
    }

    @Test fun undoRequiresSpecificConsentForChangedRowsAndIgnoresAlreadyDeletedOnes() {
        val saved = lines().map { it.copy(stage = Stage.Saved, transaction = completed(it)) }
        val live = listOf(completed(saved.first()), completed(saved[1]).copy(amountCents = 2000))
        val preview = undoReview(saved, live, listOf(account), owner)
        assertEquals(2, preview.size)
        assertFalse(preview.first().changed)
        assertTrue(preview.last().changed)
        assertEquals(5550L, preview.balanceAfter(account, emptySet()))
        assertEquals(7550L, preview.balanceAfter(account, setOf("tx1")))
        assertEquals(listOf("tx0"), preview.approved(emptySet()).map { it.live.id })
    }

    @Test fun chatRetryUsesAnHourAndSameAccountEvenAfterMerchantRename(): Unit {
        val line = lines().first()
        val chat = line.copy(bill = line.bill.copy(source = "聊天"))
        val tx = completed(chat).copy(note = "另一名称", occurredAt = chat.bill.seconds + 600)
        for (operator in listOf("me", "other")) {
            val match = tx.copy(operatorId = operator)
            assertEquals(Stage.Conflict, reviewRetry(listOf(chat), listOf(match), listOf(chat), zone).single().stage)
        }
        assertEquals(Stage.New, reviewRetry(listOf(chat), listOf(tx.copy(accountId = "其他")), listOf(chat), zone).single().stage)
        assertEquals(Stage.New, reviewRetry(listOf(chat), listOf(tx.copy(occurredAt = chat.bill.seconds + 3601)),
            listOf(chat), zone).single().stage)
    }
}
