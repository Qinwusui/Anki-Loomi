package com.anki.loomi.finance

import com.anki.loomi.database.Snapshot
import com.anki.loomi.model.Account
import com.anki.loomi.model.Couple
import com.anki.loomi.model.Membership
import com.anki.loomi.model.RequestFailure
import com.anki.loomi.model.Transaction
import com.anki.loomi.model.TransactionInput
import com.anki.loomi.model.codec
import kotlinx.serialization.encodeToString
import java.io.IOException
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.yield
import org.junit.Assert.*
import org.junit.Test

/** 用可重建的归档和会话模拟进程退出、配对变化和请求超时。 */
internal class CycleFixture : CycleStore {
    val member = Membership("me", Couple("pair", status = "active"))
    val account = Account("a", "pair", "me", "personal", "现金", 0, "USD")
    val owner = CycleOwner(member, "session")
    var active: CycleOwner? = owner
    var clock: Clock = Clock.fixed(Instant.parse("2024-01-31T23:00:00Z"), ZoneOffset.UTC)
    var row: Snapshot? = null
    var failWrite = false
    var afterWrite: (() -> Unit)? = null
    var afterRead: (() -> Unit)? = null
    var blocked: CompletableDeferred<Unit>? = null
    val started = CompletableDeferred<Unit>()
    var timeout = false
    var rejected = false
    val submitted = mutableListOf<TransactionInput>()

    override suspend fun current(): CycleOwner? = active
    override suspend fun read(key: String): String? {
        val payload = row?.takeIf { it.owner == key }?.payload
        yield()
        afterRead?.invoke()
        return payload
    }
    override suspend fun write(row: Snapshot): Unit {
        if (failWrite) throw IOException()
        this.row = row
        afterWrite?.invoke()
    }
    override suspend fun post(owner: CycleOwner, input: TransactionInput): Transaction {
        submitted += input
        started.complete(Unit)
        blocked?.await()
        if (rejected) throw RequestFailure(422, "invalid")
        if (timeout) throw IOException()
        return Transaction("saved", "pair", account.id, operatorId = member.uid)
    }
    fun repository(): CycleRepository = CycleRepository(this) { clock }
}

/** 从原始日历日推算，不以截断后的上一次日期为准。 */
class RecurringTest {
    private val store = CycleFixture()
    private val repository = store.repository()
    private val key = store.member.key
    private val first = CycleValues("房租", 1000, "住房", false, "a", "USD")
    private val rule = CycleRule("r", "2024-01-31", Frequency.Month, first)

    @Test fun shortMonthsAndLeapYearsReturnToOriginalAnchor(): Unit {
        val months = rule.advance(LocalDate.parse("2024-04-30"))
        assertEquals(listOf("2024-01-31", "2024-02-29", "2024-03-31", "2024-04-30"),
            months.pending.map { months.date(it.number).toString() })
        val year = rule.copy(anchor = "2024-02-29", frequency = Frequency.Year)
        assertEquals("2025-02-28", year.date(1).toString())
        assertEquals("2028-02-29", year.date(4).toString())
        val weekly = rule.copy(frequency = Frequency.Week)
        assertEquals("2024-02-07", weekly.date(1).toString())
        assertTrue(rule.advance(LocalDate.parse("2024-01-30")).pending.isEmpty())
    }

    @Test fun recoverySkipsPausedDatesAndNeverReopensProcessedPeriods(): Unit = runTest {
        val daily = rule.copy(frequency = Frequency.Day)
        repository.add(key, daily, store.account)
        repository.pause(key, rule.id, true)
        store.clock = Clock.fixed(Instant.parse("2024-02-05T10:00:00Z"), ZoneOffset.UTC)
        assertEquals(listOf(0), repository.check()!!.single().pending.map { it.number })
        val resumed = repository.pause(key, rule.id, false).single()
        assertEquals(listOf(0, 5), resumed.pending.map { it.number })
        repository.skip(key, rule.id, resumed.pending.first())
        assertEquals(listOf(5), store.repository().check()!!.single().pending.map { it.number })
        assertTrue(store.submitted.isEmpty())
    }

    @Test fun concurrentWorkerAndLedgerSurviveTimezoneRollbackAndRestart(): Unit = runTest {
        repository.add(key, rule.copy(frequency = Frequency.Day), store.account)
        val utc = store.clock
        store.clock = utc.withZone(ZoneOffset.ofHours(8))
        val background = async { repository.check() }
        val foreground = async { repository.add(key, rule.copy(id = "second"), store.account) }
        background.await()
        foreground.await()
        store.clock = utc
        val restored = store.repository().check()!!
        assertEquals(2, restored.size)
        assertEquals(listOf(0, 1), restored.first().pending.map { it.number })
        assertTrue(store.submitted.isEmpty())
    }

    @Test fun missingOrChangedSessionCannotWriteOrPost(): Unit = runTest {
        store.active = null
        assertNull(repository.check())
        store.active = store.owner
        store.afterRead = { store.active = store.owner.copy(session = "other") }
        assertTrue(runCatching { repository.add(key, rule, store.account) }.isFailure)
        assertNull(store.row)
        assertTrue(store.submitted.isEmpty())
    }

    @Test fun invalidInputsAndForeignAccountNeverCreateDrafts(): Unit = runTest {
        for (amount in listOf("0", "-1", "0.001", "1e2", "9999999999999999999999")) {
            assertTrue(runCatching { CycleForm(name = "工资", amount = amount).values(store.account) }.isFailure)
        }
        for (account in listOf(store.account.copy(ownerUserId = "them"), store.account.copy(coupleId = "wrong"),
            store.account.copy(currency = "CNY"))) {
            assertTrue(runCatching { repository.add(key, rule, account) }.isFailure)
        }
        assertNull(store.row)
    }

    @Test fun writeFailureNeverMovesCursorWithoutTheCorrespondingDraft(): Unit = runTest {
        repository.add(key, rule, store.account)
        store.clock = Clock.fixed(Instant.parse("2024-03-31T10:00:00Z"), ZoneOffset.UTC)
        store.failWrite = true
        assertTrue(runCatching { repository.check() }.isFailure)
        store.failWrite = false
        assertEquals(listOf(0, 1, 2), store.repository().check()!!.single().pending.map { it.number })
    }

    @Test fun editAndConfirmOnlyOneOccurrenceEvenOnDuplicateClick(): Unit = runTest {
        val draft = repository.add(key, rule, store.account).single().pending.single()
        val once = first.copy(amount = 1500, income = true)
        val edited = repository.edit(key, rule.id, draft, once, store.account).single().pending.single()
        assertTrue(store.submitted.isEmpty())
        val blocked = CompletableDeferred<Unit>()
        store.blocked = blocked
        val result = async { repository.confirm(key, rule.id, edited, store.account) }
        store.started.await()
        assertTrue(runCatching { repository.confirm(key, rule.id, edited, store.account) }.isFailure)
        assertEquals(Stage.Uncertain, repository.check()!!.single().pending.single().stage)
        blocked.complete(Unit)
        assertTrue(result.await().single().pending.isEmpty())
        assertEquals(1500L, store.submitted.single().amountCents)
        assertEquals("income", store.submitted.single().txType)
        store.clock = Clock.fixed(Instant.parse("2024-02-29T10:00:00Z"), ZoneOffset.UTC)
        val next = store.repository().check()!!.single()
        assertEquals(1, next.pending.single().number)
        assertEquals(first, next.values(next.pending.single()))
    }

    @Test fun interruptedConfirmationRequiresExplicitReviewAfterRestart(): Unit = runTest {
        val draft = repository.add(key, rule, store.account).single().pending.single()
        store.timeout = true
        repository.confirm(key, rule.id, draft, store.account)
        val restored = store.repository()
        val uncertain = restored.check()!!.single().pending.single()
        assertEquals(Stage.Uncertain, uncertain.stage)
        assertTrue(runCatching { restored.confirm(key, rule.id, uncertain, store.account) }.isFailure)
        val reopened = restored.reopen(key, rule.id, uncertain).single().pending.single()
        assertEquals(Stage.New, reopened.stage)
        assertEquals(1, store.submitted.size)
    }

    @Test fun cancellationKeepsReviewAndPreventsPrematureRecovery(): Unit = runTest {
        val draft = repository.add(key, rule, store.account).single().pending.single()
        store.blocked = CompletableDeferred()
        val submission = async { repository.confirm(key, rule.id, draft, store.account) }
        store.started.await()
        val uncertain = repository.load(key).single().pending.single()
        assertTrue(runCatching { repository.reopen(key, rule.id, uncertain) }.isFailure)
        assertTrue(runCatching { repository.skip(key, rule.id, uncertain) }.isFailure)
        submission.cancelAndJoin()
        assertEquals(Stage.Uncertain, store.repository().load(key).single().pending.single().stage)
        assertEquals(1, store.submitted.size)
    }

    @Test fun rejectedPaymentCanBeCorrectedAndDeletedWithoutReplayingIt(): Unit = runTest {
        val draft = repository.add(key, rule, store.account).single().pending.single()
        store.rejected = true
        val result = repository.confirm(key, rule.id, draft, store.account).single()
        assertEquals(Stage.Failed, result.pending.single().stage)
        assertTrue(runCatching { repository.remove(key, rule.id) }.isFailure)
        val changed = repository.edit(key, rule.id, result.pending.single(), first.copy(amount = 2000), store.account)
        assertTrue(runCatching { repository.confirm(key, rule.id, draft, store.account) }.isFailure)
        repository.skip(key, rule.id, changed.single().pending.single())
        assertTrue(repository.remove(key, rule.id).isEmpty())
        assertTrue(store.repository().load(key).isEmpty())
        assertEquals(1, store.submitted.size)
    }

    @Test fun fullArchiveCanBeReadPausedAndPrunedBeforeGeneratingMore(): Unit = runTest {
        val count = 88800
        val old = rule.copy(anchor = "1971-01-01", frequency = Frequency.Day, next = count,
            pending = List(count) { CycleDraft(it) })
        val payload = codec.encodeToString(listOf(old))
        assertTrue(payload.toByteArray().size in 1_490_000..1_500_000)
        store.row = Snapshot(key, "recurring", payload)
        store.clock = Clock.fixed(old.date(count + 1000).atStartOfDay(ZoneOffset.UTC).toInstant(), ZoneOffset.UTC)
        assertEquals(count, repository.load(key).single().pending.size)
        assertTrue(repository.pause(key, rule.id, true).single().paused)
        val pruned = repository.skip(key, rule.id, CycleDraft(0)).single()
        assertEquals(1, pruned.pending.first().number)
        val confirmed = repository.confirm(key, rule.id, CycleDraft(1), store.account).single()
        assertEquals(2, confirmed.pending.first().number)
        assertEquals(1, store.submitted.size)
    }

    @Test fun backfillBatchesKeepDebtAcrossPauseRestartAndResume(): Unit = runTest {
        val daily = rule.copy(frequency = Frequency.Day)
        store.clock = Clock.fixed(daily.date(1999).atStartOfDay(ZoneOffset.UTC).toInstant(), ZoneOffset.UTC)
        val firstPage = repository.add(key, daily, store.account).single()
        assertTrue(firstPage.pending.size in 1..1000)
        repository.pause(key, daily.id, true)
        store.clock = Clock.fixed(daily.date(2005).atStartOfDay(ZoneOffset.UTC).toInstant(), ZoneOffset.UTC)
        val restored = store.repository()
        restored.pause(key, daily.id, false)
        repeat(10) { restored.check() }
        assertEquals((0..1999).toList() + 2005, restored.load(key).single().pending.map { it.number })
    }

    @Test fun coldWorkerWaitsForMatchingWritablePairNotJustLoggedInUid(): Unit = runTest {
        val members = MutableStateFlow(Membership("me"))
        val waiting = async { awaitCyclePair(members, "me") }
        yield()
        assertFalse(waiting.isCompleted)
        members.value = store.member.copy(uid = "someone")
        yield()
        assertFalse(waiting.isCompleted)
        members.value = Membership("me", Couple("pair", status = "cooling_off"))
        yield()
        assertFalse(waiting.isCompleted)
        members.value = store.member
        assertEquals(key, waiting.await())
        members.value = Membership("me")
        assertNull(awaitCyclePair(members, "me"))
    }

    @Test fun timezoneRollbackDuringReservationRestoresUnsentDraft(): Unit = runTest {
        store.clock = store.clock.withZone(ZoneOffset.ofHours(8))
        val tomorrow = rule.copy(anchor = "2024-02-01")
        val draft = repository.add(key, tomorrow, store.account).single().pending.single()
        store.afterWrite = { store.clock = store.clock.withZone(ZoneOffset.UTC) }
        val result = runCatching { repository.confirm(key, rule.id, draft, store.account) }
        assertTrue(store.submitted.isEmpty())
        assertTrue(result.exceptionOrNull() is CycleNotDue)
        assertEquals(draft, store.repository().load(key).single().pending.single())
    }

    @Test fun decadesOfDailyBacklogCannotDelayRentDueToday(): Unit = runTest {
        val daily = rule.copy(id = "old", anchor = "1971-01-01", frequency = Frequency.Day)
        repository.add(key, daily, store.account)
        val rules = repository.add(key, rule, store.account)
        assertEquals(listOf("old", "r"), rules.map { it.id })
        assertEquals(listOf(0), rules.last().pending.map { it.number })
        assertEquals(511, rules.first().pending.size)
    }

    @Test fun moreDueRulesThanSlotsRotateAfterRestartWithoutChangingDisplayOrder(): Unit = runTest {
        val due = List(300) { rule.copy(id = "rule$it", anchor = "1971-01-01", frequency = Frequency.Day) }
        store.row = Snapshot(key, "recurring", codec.encodeToString(due))
        val page = repository.load(key)
        assertEquals(256, page.count { it.pending.size == 1 })
        assertEquals(256, page.sumOf { it.pending.size })
        val nextPage = store.repository().load(key)
        assertEquals(due.map { it.id }, nextPage.map { it.id })
        assertTrue(nextPage.all { it.pending.isNotEmpty() })
        assertEquals(512, nextPage.sumOf { it.pending.size })
    }
}
