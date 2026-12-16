package com.anki.loomi.finance

import com.anki.loomi.model.*
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant
import java.time.YearMonth

/** 覆盖收支范围、两方可见性和授权的一次性边界。 */
class AnalysisTest {
    private val member = Membership("me", Couple("pair", status = "active"))
    private val mine = Account("a", "pair", "me", "personal", currency = "CNY")
    private val shared = mine.copy(id = "s", ownerUserId = null, poolType = "shared")
    private val month = YearMonth.of(2026, 12)
    private val ledger = State(
        listOf(mine, mine.copy(id = "other", ownerUserId = "partner"), shared, mine.copy(id = "old", coupleId = "old")),
        month = month,
    )
    private val ready = BillSnapshot(enabled = true, mineAvailable = true, sharedAvailable = true)
    private val start = AnalysisState.open(member, ledger, month).receive(ready, null)

    @Test fun excludesOtherOwnersAndRequiresBothQuotasForCombined(): Unit {
        assertEquals(setOf("a"), start.selected)
        assertEquals(setOf("a", "s"), start.accounts.map { it.id }.toSet())
        val both = start.choose(BillScope.Combined)
        assertEquals(setOf("a", "s"), both.selected)
        assertEquals(listOf("a", "s"), both.preview()?.accounts)
        assertNull(both.copy(data = ready.copy(sharedAvailable = false)).preview())
        assertNull(both.copy(selected = setOf("a")).preview())
        assertNull(start.copy(selected = setOf("other")).preview())
        assertNull(start.copy(month = month.plusMonths(1)).preview())
    }

    @Test fun consentBindsExactPreviewAndPartialSuccessOnlyRetriesFailures(): Unit {
        val s = start.choose(BillScope.Combined).copy(details = true)
        val command = requireNotNull(s.preview())
        assertTrue(command.details)
        val pending = s.receive(ready.copy(token = "t", preview = "摘要"), command)
        val confirm = requireNotNull(pending.confirm())
        assertEquals(command.copy(action = BillAction.Confirm, token = "t"), confirm)
        assertNull(pending.choose(BillScope.Shared).confirm())
        val done = pending.receive(ready.copy(reports = listOf(personal), message = "共同分析失败"), confirm)
        assertNull(done.confirm())
        assertFalse(done.details)
        assertEquals(listOf("s"), done.preview()?.accounts)
        assertFalse(requireNotNull(done.preview()).details)
    }

    private val personal = BillReport(id = "r", groupId = "g", accounts = listOf("a"), month = "2026-12",
        owner = true, remaining = 2, totals = listOf(BillTotal("CNY", income = 130)))
    private val joint = personal.copy(id = "j", shared = true, accounts = listOf("s"),
        totals = listOf(BillTotal("CNY", expense = 310, split = 155), BillTotal("USD", income = 21)))

    @Test fun combinedQuestionPrivateAndHistoryReadOnly(): Unit {
        val s = start.receive(ready.copy(reports = listOf(personal, joint)), null).read("r")
        val both = s.copy(combined = true, question = "本月如何节流？")
        val command = requireNotNull(both.preview())
        assertEquals("r", command.reportId)
        assertTrue(command.combined)
        assertFalse(command.details)
        assertEquals(130L, both.aggregate().first { it.currency == "CNY" }.income)
        assertEquals(310L, both.aggregate().first { it.currency == "CNY" }.expense)
        assertEquals(21L, both.aggregate().first { it.currency == "USD" }.income)
        val partner = start.receive(ready.copy(reports = listOf(joint.copy(owner = false))), null).read("j")
        assertEquals(-155L, partner.aggregate().first { it.currency == "CNY" }.split)
        assertNull(partner.copy(combined = true, question = "合并？").preview())
        assertEquals("j", partner.copy(question = "共同？").preview()?.reportId)
        val history = start.receive(ready.copy(reports = listOf(personal.copy(remaining = 0))), null).read("r")
        assertNull(history.copy(question = "再次？").preview())
    }

    @Test fun liveStatsRespectBeijingBoundaryAndExcludeTransfers(): Unit {
        val instant = Instant.parse("2026-11-30T16:00:00Z").epochSecond
        val expense = Transaction(id = "e", accountId = "a", txType = "expense", amountCents = 801,
            occurredAt = instant, createdAt = instant + 1)
        val rows = listOf(expense, expense.copy(id = "small", amountCents = 100, createdAt = instant),
            expense.copy(id = "small2", amountCents = 100, createdAt = instant),
            expense.copy(id = "t", txType = "transfer"),
            expense.copy(id = "old", occurredAt = instant - 1), expense.copy(id = "other", accountId = "other"))
        val state = start.receive(ready.copy(reports = listOf(personal.copy(createdAt = instant))), null)
        val stats = state.read("r").live(rows, instant + 2).single()
        assertEquals(3, stats.count)
        assertEquals(1001L, stats.expense)
        assertEquals(1, stats.added)
        assertEquals("e", stats.large.single().id)
    }

    @Test fun deletionIsBoundToQuestionAuthorAndOtherApprover(): Unit {
        val waiting = joint.copy(pendingDelete = true, requestedByMe = true, questions = listOf(
            BillQuestion("mine", mine = true), BillQuestion("partner", mine = false)))
        val s = start.receive(ready.copy(reports = listOf(waiting)), null).read("j")
        assertNull(s.delete(""))
        assertNull(s.delete("partner"))
        assertEquals(BillRequest(BillAction.DeleteQuestion, reportId = "j", questionId = "mine"), s.delete("mine"))
        val approved = s.receive(ready.copy(reports = listOf(waiting.copy(requestedByMe = false))), null)
        assertEquals(BillRequest(BillAction.Delete, reportId = "j"), approved.delete(""))
    }

    @Test fun previewRejectsChangedConsentAndOverlongQuestions(): Unit {
        val report = start.receive(ready.copy(reports = listOf(personal)), null).read("r")
        val draft = report.copy(question = "试".repeat(300), details = true)
        val preview = draft.receive(draft.data.copy(token = "once", preview = "摘要"), draft.preview())
        assertNotNull(preview.confirm())
        assertNull(preview.copy(details = false).confirm())
        assertNull(preview.copy(question = "其他问题").confirm())
        assertNull(draft.copy(question = "试".repeat(301)).preview())
        assertFalse(preview.reset().details)
    }

    @Test fun refreshedSnapshotMarksPartialCompletionAfterLostConnection(): Unit {
        val chosen = start.choose(BillScope.Combined)
        val refreshed = chosen.receive(ready.copy(mineAvailable = false, reports = listOf(personal)), null)
        assertEquals(listOf("s"), refreshed.preview()?.accounts)
    }

    @Test fun combinedLiveStatsUseEachPartsOwnSnapshotTime(): Unit {
        val instant = Instant.parse("2026-12-05T03:00:00Z").epochSecond
        val first = personal.copy(createdAt = instant)
        val retried = joint.copy(createdAt = instant + 60)
        val state = start.receive(ready.copy(reports = listOf(first, retried)), null).read("r")
            .copy(combined = true)
        val tx = Transaction(id = "new", accountId = "a", txType = "expense", amountCents = 100,
            occurredAt = instant, createdAt = instant + 20)
        val live = state.live(listOf(tx, tx.copy(accountId = "s")), instant + 120).single()
        assertEquals(1, live.added)
        assertEquals(200L, live.expense)
    }
}
