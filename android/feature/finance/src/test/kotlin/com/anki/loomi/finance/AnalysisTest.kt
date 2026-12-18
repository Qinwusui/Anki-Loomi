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
    private val ready = BillSnapshot(autoChat = true, enabled = true, privatePreview = true)
    private val start = AnalysisState.open(member, ledger, month).receive(ready, null)

    /** 未返回新协议能力时只可浏览，不沿用旧令牌生成个人报告。 */
    @Test fun oldServiceCannotGenerateOrConfirm(): Unit {
        val preview = requireNotNull(start.preview())
        val legacy = start.receive(ready.copy(autoChat = false, token = "old", preview = "旧服务", requestId = "old"), preview)
        assertNull(legacy.preview())
        assertNull(legacy.confirm())
    }

    @Test fun excludesOtherOwnersAndRequiresBothScopesForCombined(): Unit {
        assertEquals(setOf("a"), start.selected)
        assertEquals(setOf("a", "s"), start.accounts.map { it.id }.toSet())
        val both = start.choose(BillScope.Combined)
        assertEquals(setOf("a", "s"), both.selected)
        assertEquals(listOf("a", "s"), both.preview()?.accounts)
        assertNull(both.copy(data = ready.copy(enabled = false)).preview())
        assertNull(both.copy(selected = setOf("a")).preview())
        assertNull(start.copy(selected = setOf("other")).preview())
        assertNull(start.copy(month = month.plusMonths(1)).preview())
    }

    @Test fun consentBindsExactPreviewAndPartialSuccessOnlyRetriesFailures(): Unit {
        val s = start.choose(BillScope.Combined).copy(details = true)
        val command = requireNotNull(s.preview())
        assertTrue(command.details)
        val pending = s.receive(ready.copy(requestId = "q", token = "t", preview = "摘要"), command)
        val confirm = requireNotNull(pending.confirm())
        assertEquals(command.copy(action = BillAction.PrivateConfirm, token = "t"), confirm)
        assertNull(pending.choose(BillScope.Shared).confirm())
        val done = pending.receive(ready.copy(tasks = listOf(partial), reports = listOf(personal)), confirm)
        assertNull(done.confirm())
        assertFalse(done.details)
        assertEquals(listOf("s"), done.preview()?.accounts)
        assertFalse(requireNotNull(done.preview()).details)
    }

    private val partial = AiTask("q", "bill", "2026-12", listOf(
        AiPart(AiScope.Mine, AiStatus.Done, listOf("a"), "r"),
        AiPart(AiScope.Shared, AiStatus.Failed, listOf("s")),
    ))
    private val personal = BillReport(id = "r", groupId = "g", accounts = listOf("a"), month = "2026-12",
        owner = true, totals = listOf(BillTotal("CNY", income = 130)))
    private val joint = personal.copy(id = "j", shared = true, accounts = listOf("s"),
        totals = listOf(BillTotal("CNY", expense = 310, split = 155), BillTotal("USD", income = 21)))

    @Test fun combinedQuestionPrivateAndHistoryCanAsk(): Unit {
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
        val history = start.receive(ready.copy(reports = listOf(personal.copy(month = "2024-01"))), null).read("r")
        assertEquals("r", history.copy(question = "再次？").preview()?.reportId)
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
        val preview = draft.receive(draft.data.copy(requestId = "q", token = "once", preview = "摘要"), draft.preview())
        assertNotNull(preview.confirm())
        assertNull(preview.copy(details = false).confirm())
        assertNull(preview.copy(question = "其他问题").confirm())
        assertNull(draft.copy(question = "试".repeat(301)).preview())
        assertFalse(preview.reset().details)
    }

    @Test fun refreshedSnapshotMarksPartialCompletionAfterLostConnection(): Unit {
        val chosen = start.choose(BillScope.Combined)
        val refreshed = chosen.receive(ready.copy(tasks = listOf(partial), reports = listOf(personal)), null)
        assertEquals(listOf("s"), refreshed.preview()?.accounts)
        assertEquals("q", refreshed.preview()?.retryId)
        assertEquals("", refreshed.choose(BillScope.Mine).preview()?.retryId)
    }

    /** 已生成报告可只覆盖有流水的账户。恢复依据失败组，不以全量账户差集推断。 */
    @Test fun partialRetryKeepsMonthAllSelectedAccountsAndOriginalRequest(): Unit {
        val extra = shared.copy(id = "s2")
        val task = partial.copy(month = "2026-10", parts = listOf(partial.parts.first(),
            partial.parts.last().copy(accounts = listOf("s", "s2"))))
        val opened = start.copy(accounts = start.accounts + extra)
        val restored = opened.receive(ready.copy(tasks = listOf(task), reports = listOf(personal.copy(month = task.month))), null)
        val preview = requireNotNull(restored.preview())
        assertEquals("2026-10", preview.month)
        assertEquals(listOf("s", "s2"), preview.accounts)
        assertEquals("q", preview.retryId)
        val pending = restored.receive(restored.data.copy(requestId = "new", token = "t", preview = "核对"), preview)
        assertEquals(preview.copy(action = BillAction.Confirm, token = "t"), pending.confirm())
        val unknown = task.copy(parts = listOf(task.parts.first(), task.parts.last().copy(status = AiStatus.Unknown)))
        assertEquals("", opened.receive(ready.copy(tasks = listOf(unknown)), null).retryId)
        assertEquals("", opened.receive(ready.copy(reports = listOf(personal)), null).retryId)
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

    /** 查无记录停止轮询并保留未知提示，不指定补单账户。 */
    @Test fun missingStatusDoesNotInferFailureOrDropOtherRequests(): Unit {
        val pending = partial.copy(requestId = "other", parts = listOf(AiPart(AiScope.Ask, AiStatus.Pending)))
        val state = start.copy(data = ready.copy(tasks = listOf(pending, partial)))
        val result = state.receive(ready, BillRequest(BillAction.Status, requestId = "other"))
        assertEquals(listOf(partial), result.data.tasks)
        assertTrue(result.notice.isNotBlank())
        assertEquals("", result.retryId)
    }

    /** 相同月份的无关报告不影响补单；同组成功后丢弃旧提示。 */
    @Test fun onlyExactGroupClearsThePreviousFailure(): Unit {
        val pending = start.copy(data = ready.copy(tasks = listOf(partial)))
        val done = AiTask("new", "bill", "2026-12",
            listOf(AiPart(AiScope.Shared, AiStatus.Done, resultId = "j")))
        val response = ready.copy(tasks = listOf(done), reports = listOf(personal, joint))
        val poll = BillRequest(BillAction.Status, requestId = "new")
        assertEquals(listOf(done), pending.receive(response, poll).data.tasks)
        val unrelated = response.copy(reports = listOf(personal, joint.copy(groupId = "unrelated")))
        assertTrue(partial in pending.receive(unrelated, poll).data.tasks)
    }

    /** 业务拒绝未创建任务，保留服务端的明确原因。 */
    @Test fun rejectionWithoutTaskRetainsServerMessage(): Unit {
        val preview = start.receive(ready.copy(requestId = "q", token = "once", preview = "摘要"), start.preview())
        val command = requireNotNull(preview.confirm())
        val result = preview.sending(command).receive(ready.copy(message = "账单范围已变更"), command)
        assertEquals("账单范围已变更", result.notice)
        assertTrue(result.data.tasks.isEmpty())
    }

    /** 原成功报告删除、任务过期或补单请求被拒后，可以直接发起独立预览。 */
    @Test fun removalOrExpiryOfSourceAllowsFreshPreview(): Unit {
        val snapshot = ready.copy(tasks = listOf(partial), reports = listOf(personal))
        val restored = start.receive(snapshot, null)
        assertEquals("q", restored.preview()?.retryId)
        val deleted = restored.read("r").receive(ready.copy(tasks = listOf(partial)),
            BillRequest(BillAction.Delete, reportId = "r"))
        assertFalse(deleted.canRetry(partial))
        assertEquals("", deleted.preview()?.retryId)
        val expired = restored.receive(snapshot.copy(tasks = emptyList()), null)
        assertFalse(expired.canRetry(partial))
        assertEquals("", expired.preview()?.retryId)
        val rejected = restored.receive(snapshot.copy(message = "原请求已过期"), restored.preview())
        assertEquals("", rejected.preview()?.retryId)
        assertEquals("原请求已过期", rejected.notice)
    }
}
