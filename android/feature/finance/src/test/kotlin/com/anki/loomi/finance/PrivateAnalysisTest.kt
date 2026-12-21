package com.anki.loomi.finance

import com.anki.loomi.model.*
import java.math.BigInteger
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import java.time.LocalDate
import java.time.YearMonth
import org.junit.Assert.*
import org.junit.Test

/** 新分析不沿用旧版自动公开协议，预算只在完整范围比较。 */
class PrivateAnalysisTest {
    private val member = Membership("me", Couple("p", status = "active"))
    private val mine = Account("m", "p", "me", "personal", currency = "CNY")
    private val month = YearMonth.parse("2026-12")
    private val state = State(listOf(mine), month = month, ledgerKey = member.key)
    private val initial = AnalysisState.open(member, state, month)
    private val service = BillSnapshot(enabled = true, autoChat = true, privatePreview = true)
    private val current = initial.receive(service, null)
    private val today = LocalDate.parse("2027-01-10")
    private val now = today.atStartOfDay(billZone).toInstant()
    private val book = BudgetBook().update(BudgetScope(false, "CNY"), month.atEndOfMonth(), 15, 500)
        .copy(refunds = mapOf("r" to "e"))

    private fun row(id: String, amount: Long, day: String = "2026-12-20"): Transaction =
        Transaction(id, "p", "m", operatorId = "me", txType = "expense", amountCents = amount,
            occurredAt = LocalDate.parse(day).atStartOfDay(billZone).toEpochSecond(), category = "餐饮")

    @Test fun newReportNeverDowngradesAndResetsDetails(): Unit {
        val old = service.copy(privatePreview = false)
        assertNull(initial.receive(old, null).preview())
        assertEquals(false, current.preview()?.details)
        val consent = current.copy(details = true)
        val req = requireNotNull(consent.preview())
        assertEquals(BillAction.PrivatePreview, req.action)
        val preview = service.copy(requestId = "q", token = "once", preview = "核对")
        assertNull(consent.receive(preview.copy(privatePreview = false), req).confirm())
        val pending = consent.receive(preview, req)
        val confirm = requireNotNull(pending.confirm())
        assertEquals(BillAction.PrivateConfirm, confirm.action)
        assertFalse(pending.sending(confirm).details)
        assertEquals("q", pending.sending(confirm).confirming)
        assertFalse(pending.reset().details)
    }

    @Test fun neverSharesPartnerTestOrCombinedReport(): Unit {
        val report = BillReport(id = "r", privateReview = true, owner = true, shared = true, answer = "结论")
        fun read(r: BillReport) = initial.receive(service.copy(reports = listOf(r)), null).read(r.id)
        val reading = read(report)
        assertNull(reading.copy(question = "草稿").preview())
        assertNull(reading.copy(combined = true).share())
        assertNull(read(report.copy(owner = false)).share())
        assertNull(read(report.copy(published = true)).share())
        assertNull(reading.copy(data = reading.data.copy(testing = true)).share())
        assertEquals(BillRequest(BillAction.Share, reportId = "r"), reading.share())
        assertNotNull(reading.delete(""))
    }

    @Test fun salaryPeriodRefundAndAnomalyAreSeparatedByScope(): Unit {
        val rows = listOf(row("a", 100), row("b", 100), row("e", 800),
            row("r", 200, "2027-01-02").copy(txType = "income"), row("x", 400).copy(category = "还款本金"),
            row("extra", 100, "2027-01-05"), row("z", 200, "2026-12-03"),
            row("other", 2000).copy(accountId = "j"), row("u", 700).copy(accountId = "u"))
        val all = state.copy(accounts = listOf(mine, mine.copy(id = "u", currency = "USD"),
            mine.copy(id = "j", ownerUserId = null, poolType = "shared")), transactions = rows)
        val reports = localReviews(member, all, book, setOf("m","u","j"), now, billZone)
        assertEquals(3, reports.size)
        val report = reports.single { it.scope == BudgetScope(false, "CNY") }
        assertEquals(BigInteger.valueOf(1000), report.spent)
        assertEquals(listOf(600L), report.unusual)
        assertEquals(BigInteger.valueOf(-400), report.budget!!.lines.first().remaining)
        assertEquals(LocalDate.parse("2026-12-15"), report.budget.start)
        assertEquals("餐饮", report.category)
        assertEquals(BigInteger.valueOf(100), report.saving)
        assertNull(reports.single { it.scope.shared }.budget)
        assertTrue(reports.single { it.scope.shared }.unusual.isEmpty())
        val part = all.copy(accounts = all.accounts + mine.copy(id = "m2"))
        val restricted = localReviews(member, part, book, setOf("m"), now, billZone).single()
        assertNull(restricted.budget)
        assertFalse(restricted.completeScope)
    }

    @Test fun privateReportDoesNotFlagRepaymentAsUnusual(): Unit {
        val report = BillReport(id = "local", privateReview = true, month = month.toString(), accounts = listOf("m"))
        val opened = initial.receive(service.copy(reports = listOf(report)), null).read(report.id)
        val rows = listOf(row("e", 10), row("f", 10), row("p", 1000).copy(category = "还款本金"))
        val live = opened.live(rows, now.epochSecond).single()
        assertTrue(live.large.isEmpty())
        assertEquals(20L, live.expense)
    }

    @Test fun refundFromAnotherAccountReducesOnlyOriginalAndNoFutureRefund(): Unit {
        val all = state.copy(accounts = listOf(mine, mine.copy(id = "another")), transactions = listOf(
            row("e", 1000), row("r", 250, "2027-01-05").copy(accountId = "another", txType = "income"),
            row("later", 500, "2027-01-11").copy(accountId = "another", txType = "income")))
        val linked = book.copy(refunds = mapOf("r" to "e", "later" to "e"))
        val report = localReviews(member, all, linked, setOf("m"), now, billZone).single()
        assertEquals(BigInteger.valueOf(750), report.spent)
        assertNull(report.budget)
        assertThrows(IllegalArgumentException::class.java) {
            localReviews(member, all.copy(ledgerKey = "someone"), linked, setOf("m"), now, billZone)
        }
    }

    @Test fun tokyoNewYearKeepsLocalJanuaryButNeverSendsDecemberForJanuary(): Unit {
        val clock = Clock.fixed(Instant.parse("2026-12-31T15:30:00Z"), ZoneId.of("Asia/Tokyo"))
        val january = YearMonth.of(2027, 1)
        val opened = AnalysisState.open(member, state.copy(month = january), clock)
        assertEquals(january, opened.month)
        assertEquals(january, opened.lastSelectable)
        assertEquals(month, opened.cloudLatest)
        assertNull(opened.receive(service, null).preview())
        val december = opened.copy(month = month).receive(service, null)
        val command = requireNotNull(december.preview())
        assertEquals("2026-12", command.month)
        val pending = december.receive(service.copy(token = "once", requestId = "q", preview = "核对"), command)
        assertNull(pending.copy(month = january).confirm())
    }

    @Test fun beijingNewYearAllowsOnlyCloudJanuaryAndKeepsLocalDecember(): Unit {
        val clock = Clock.fixed(Instant.parse("2026-12-31T16:30:00Z"), ZoneId.of("Europe/London"))
        val january = YearMonth.of(2027, 1)
        val opened = AnalysisState.open(member, state, clock)
        assertEquals(month, opened.month)
        assertEquals(month, opened.localLatest)
        assertEquals(month, opened.lastSelectable)
        val online = opened.receive(service, null)
        assertEquals(january, online.lastSelectable)
        assertEquals("2026-12", online.preview()?.month)
        assertEquals("2027-01", online.copy(month = january).preview()?.month)
    }
}
