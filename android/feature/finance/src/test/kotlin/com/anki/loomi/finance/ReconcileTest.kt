package com.anki.loomi.finance

import com.anki.loomi.model.Account
import com.anki.loomi.model.Couple
import com.anki.loomi.model.Membership
import com.anki.loomi.model.Transaction
import com.anki.loomi.model.codec
import java.time.Instant
import java.time.LocalDate
import java.time.YearMonth
import java.time.ZoneOffset
import org.junit.Assert.*
import org.junit.Test

/** 对账仅以当前身份加密批次和实时流水为准，候选不能代替确认。 */
class ReconcileTest {
    private val zone = ZoneOffset.UTC
    private val member = Membership("me", Couple("pair", status = "active"))
    private val account = Account("m", "pair", "me", "personal", "现金", 1200, "CNY")
    private val seconds = Instant.parse("2025-01-31T23:59:01Z").epochSecond
    private val tx = Transaction("t", "pair", "m", operatorId = "me", txType = "expense", amountCents = 1000,
        category = "餐饮", note = "饭店", occurredAt = seconds)
    private val bill = Bill("微信", "饭店", "2025-01-31 23:59:01", seconds, "支出", 800, "餐饮", "支付成功", "digest")
    private val state = BillState(member, listOf(account), listOf(tx), account = account.id)

    @Test fun crossMonthRefundsReduceOriginalCategoryButCashMovesWhenReceived(): Unit {
        val income = tx.copy(id = "r", occurredAt = seconds + 3600, txType = "income", amountCents = 150)
        val second = income.copy(id = "s", amountCents = 250)
        val rows = listOf(tx, income, second, tx.copy(id = "a", category = "还款本金"),
            tx.copy(id = "b", category = "分摊结清"), tx.copy(id = "c", txType = "transfer"),
            tx.copy(id = "d", category = "转账"))
        val ledger = BudgetLedger(member, listOf(account), rows, zone)
        val links = ledger.link(ledger.link(BudgetBook(), "r", "t"), "s", "t")
        val report = ledger.evaluate(links, LocalDate.of(2025, 2, 2))
        assertEquals(listOf("餐饮" to 600L), categoryTotals(rows, report.returned, YearMonth.of(2025, 1), zone))
        assertEquals(400L, summarize(rows, listOf(account), "me", YearMonth.of(2025, 2), zone).single().income)
        assertEquals(600L, ledger.refundable(links, tx))
    }

    @Test fun ambiguousDuplicateAndUnsuccessfulRowsNeverOfferFullAmount(): Unit {
        val ambiguous = state.copy(history = listOf(tx, tx.copy(id = "other")))
        assertEquals(Finding.Unmatched, ambiguous.compare(listOf(bill), zone).single().finding)
        val rows = state.compare(listOf(bill, bill, bill.copy(problem = "失败")), zone)
        assertTrue(rows.none { it.posting != null })
        assertEquals(Finding.Missing, state.copy(history = emptyList()).compare(listOf(bill), zone).single().finding)
        assertEquals(Finding.Matched, state.compare(listOf(bill.copy(amount = 1000)), zone).single().finding)
    }

    @Test fun oneCorrectionOnlyAndUndoRestoresDifference(): Unit {
        val item = state.compare(listOf(bill), zone).single()
        assertEquals(Finding.Difference, item.finding)
        val line = item.line("batch", 1L, account, member)
        val posting = line.input()
        assertEquals("income", posting.txType)
        assertEquals(200L, posting.amountCents)
        assertEquals(tx.occurredAt, posting.occurredAt)
        assertEquals("t", line.repair?.original?.id)
        val receipt = tx.copy(id = "offset", txType = posting.txType, amountCents = 200,
            note = posting.note, category = posting.category)
        val saved = line.copy(stage = Stage.Saved, transaction = receipt)
        val persisted = codec.decodeFromString<BillLine>(saved.snapshot(member.key).payload)
        val latest = state.copy(history = listOf(tx, receipt), journal = listOf(persisted))
        assertEquals(800L, adjustedLedger(latest.history, latest.journal).single().amountCents)
        assertEquals(Finding.Matched, latest.compare(listOf(bill), zone).single().finding)
        assertEquals(Finding.Matched, latest.compare(listOf(bill.copy(digest = "")), zone).single().finding)
        assertNull(saved.removed().repair)
        assertEquals(Finding.Difference, state.copy(journal = listOf(saved.removed())).compare(listOf(bill), zone).single().finding)
    }

    @Test fun differentKnownOrderNeverOffsetsTheFirstEvenWithSameAmount(): Unit {
        val first = bill.copy(digest = "A", amount = 1000)
        val journal = listOf(BillLine("a", 1, 0, first, "m", Stage.Saved, tx))
        val imported = state.copy(journal = journal)
        for (amount in listOf(800L, 1000L)) {
            val second = bill.copy(digest = "B", amount = amount, seconds = seconds + 30)
            val row = imported.compare(listOf(second), zone).single()
            assertEquals(Finding.Missing, row.finding)
            assertNull(row.original)
            assertEquals(amount, row.posting!!.amount)
            assertEquals("支出", row.posting.direction)
            val both = imported.compare(listOf(second, first), zone)
            assertEquals(Finding.Matched, both.last().finding)
            assertEquals(Finding.Missing, both.first().finding)
        }
    }

    @Test fun twoRowsCannotClaimOneManualEntry(): Unit {
        val first = bill.copy(digest = "A", amount = 1000)
        val second = first.copy(digest = "B", seconds = seconds + 30)
        val ambiguous = state.compare(listOf(second, first), zone)
        assertTrue(ambiguous.all { it.finding == Finding.Unmatched && it.posting == null })
        val imported = state.copy(journal = listOf(BillLine("a", 1, 0, first, "m", Stage.Saved, tx)))
        val mixed = imported.compare(listOf(second.copy(digest = ""), first), zone)
        assertEquals(Finding.Unmatched, mixed.first().finding)
        assertEquals(Finding.Matched, mixed.last().finding)
    }

    @Test fun exactClaimTakesPriorityAndUnclaimedOriginalRemainsAvailable(): Unit {
        val first = bill.copy(digest = "A", amount = 1000)
        val second = bill.copy(digest = "B", seconds = seconds + 30)
        val other = tx.copy(id = "u", amountCents = 900, occurredAt = second.seconds)
        val imported = state.copy(history = listOf(tx, other),
            journal = listOf(BillLine("a", 1, 0, first, "m", Stage.Saved, tx)))
        val rows = imported.compare(listOf(second, first), zone)
        assertEquals(Finding.Matched, rows.last().finding)
        assertEquals(Finding.Difference, rows.first().finding)
        assertEquals("u", rows.first().original?.id)
        assertEquals(100L, rows.first().posting?.amount)
    }

    @Test fun signedDeltaRespectsOriginalDirectionAndDoesNotAlterPrincipal(): Unit {
        val higher = state.compare(listOf(bill.copy(amount = 1400)), zone).single()
        assertEquals(400L, higher.posting!!.amount)
        assertEquals("支出", higher.posting.direction)
        val incoming = state.copy(history = listOf(tx.copy(txType = "income")))
        val lower = incoming.compare(listOf(bill.copy(direction = "收入")), zone).single()
        assertEquals("支出", lower.posting!!.direction)
        assertEquals(200L, lower.posting.amount)
        assertNull(state.copy(history = listOf(tx.copy(category = "还款本金"))).compare(listOf(bill), zone).single().posting)
    }

    @Test fun lostReceiptWithNoOrderIdCannotBeReappliedFromImport(): Unit {
        val item = state.compare(listOf(bill.copy(digest = "")), zone).single()
        val line = item.line("batch", 1L, account, member)
        val posted = tx.copy(id = "other", txType = line.bill.kind, amountCents = line.bill.amount,
            category = line.bill.category, note = line.bill.merchant)
        val history = listOf(tx, posted)
        val uncertain = line.copy(stage = Stage.Uncertain)
        val linked = uncertain.link(posted, history, member, listOf(uncertain))
        val resolved = state.copy(history = history, journal = listOf(linked))
        assertEquals(Finding.Matched, resolved.compare(listOf(item.bill), zone).single().finding)
        assertNotNull(resolved.previewFiles(listOf(item.bill), zone).single().match)
        val orphan = linked.afterOnlineRefresh(setOf(posted.id))
        assertEquals(Transaction(), orphan.repair!!.original)
        assertEquals(Stage.Removed, linked.afterOnlineRefresh(setOf(tx.id)).stage)
        val deleted = resolved.copy(history = listOf(posted), journal = listOf(orphan))
        assertNull(deleted.compare(listOf(item.bill), zone).single().posting)
        assertFalse(deleted.previewFiles(listOf(item.bill), zone).selectNormal().single().bill.selected)
        val changed = resolved.copy(history = listOf(tx, posted.copy(amountCents = 300)))
        assertFalse(changed.previewFiles(listOf(item.bill), zone).selectNormal().single().bill.selected)
    }

    @Test fun repeatedOrderAfterOriginalMutationCannotReapplyOrClaimMatched(): Unit {
        val item = state.compare(listOf(bill), zone).single()
        val line = item.line("batch", 1L, account, member)
        val posted = tx.copy(id = "other", txType = line.bill.kind, amountCents = line.bill.amount,
            category = line.bill.category, note = line.bill.merchant)
        val latest = state.copy(history = listOf(tx.copy(amountCents = 800), posted),
            journal = listOf(line.copy(stage = Stage.Saved, transaction = posted)))
        assertEquals(Finding.Unmatched, latest.compare(listOf(bill), zone).single().finding)
    }

    @Test fun adjustedRefundAndOverflowRequireManualReview(): Unit {
        val linked = state.copy(refundIds = setOf(tx.id))
        assertNull(linked.compare(listOf(bill), zone).single().posting)
        val tooHigh = state.copy(accounts = listOf(account.copy(balanceCents = Long.MAX_VALUE)))
        assertNull(tooHigh.compare(listOf(bill), zone).single().posting)
        val tooLow = state.copy(accounts = listOf(account.copy(balanceCents = Long.MIN_VALUE)), history = emptyList())
        assertNull(tooLow.compare(listOf(bill), zone).single().posting)
    }

    @Test fun uncertainRepairCannotBeAutoSelectedByRegularImport(): Unit {
        val line = state.compare(listOf(bill), zone).single().line("batch", 1L, account, member)
        val uncertain = state.copy(journal = listOf(line.copy(stage = Stage.Uncertain)))
        assertFalse(uncertain.previewFiles(listOf(bill), zone).selectNormal().single().bill.selected)
    }

    @Test fun noRepeatAfterLostResponseOrChangedOriginal(): Unit {
        val item = state.compare(listOf(bill), zone).single()
        val line = item.line("batch", 1L, account, member)
        val unknown = state.copy(journal = listOf(line.copy(stage = Stage.Uncertain)))
        assertNull(unknown.compare(listOf(bill), zone).single().posting)
        val changed = state.copy(history = listOf(tx.copy(amountCents = 1200)))
        assertFalse(changed.stillCurrent(item, zone))
        assertFalse(state.copy(history = emptyList()).stillCurrent(item, zone))
        assertFalse(state.copy(accounts = listOf(account.copy(balanceCents = 42))).stillCurrent(item, zone))
        assertTrue(state.stillCurrent(item, zone))
    }
}
