package com.anki.loomi.finance

import com.anki.loomi.database.Snapshot
import com.anki.loomi.model.Account
import com.anki.loomi.model.Couple
import com.anki.loomi.model.Membership
import com.anki.loomi.model.Transaction
import com.anki.loomi.model.codec
import java.io.IOException
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.YearMonth
import java.time.ZoneOffset
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.*
import org.junit.Test

/** 虚拟时间控制持久化挂起、切页、恢复和账本归属变更。 */
@OptIn(ExperimentalCoroutinesApi::class)
class BudgetModelTest {
    private val member = Membership("me", Couple("pair", status = "active"))
    private var instant = Instant.parse("2024-02-03T10:00:00Z")
    private val clock = object : Clock() {
        override fun instant(): Instant = instant
        override fun getZone(): ZoneId = ZoneOffset.UTC
        override fun withZone(zone: ZoneId): Clock = Clock.fixed(instant, zone)
    }
    private val expense = Transaction("e", "pair", "m", txType = "expense", amountCents = 100,
        occurredAt = instant.epochSecond)
    private val refund = expense.copy(id = "r", txType = "income", amountCents = 30)
    private val accounts = listOf(Account("m", "pair", "me", "personal", currency = "CNY"))
    private val ledger = State(accounts, listOf(expense), loaded = true, ledgerKey = member.key)
    private val initial = BudgetBook().update(BudgetScope(false, "CNY"), LocalDate.now(clock), 4, 100)
    private val store = object : BudgetStore {
        override fun owns(key: String): Boolean = key == member.key
        var block: CompletableDeferred<Unit>? = null
        var failMark = false
        val books = mutableMapOf(member.key to initial)
        override suspend fun read(key: String): String? = books[key]?.snapshot(key)?.payload
        override suspend fun write(row: Snapshot): Unit {
            block?.await()
            val book = codec.decodeFromString<BudgetBook>(row.payload)
            if (failMark && book.notified.isNotEmpty()) throw IOException()
            books[row.owner] = book
        }
    }
    private lateinit var model: BudgetModel
    private val alerts = mutableListOf<String>()

    private fun scenario(block: TestScope.() -> Unit): Unit = runTest {
        val worker = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(worker)
        try {
            model = BudgetModel(store, worker, clock)
            model.accept(BudgetAction.Visible(member.key) { alerts += it })
            block()
        } finally {
            Dispatchers.resetMain()
        }
    }

    private fun TestScope.refresh(state: State = ledger, owner: Membership = member) {
        model.accept(BudgetAction.Refresh(owner, state))
        runCurrent()
    }

    @Test fun categoriesStayInOriginalCurrencyAcrossRefundAndUnlink(): Unit = scenario {
        val eur = accounts.first().copy(id = "euro", currency = "EUR")
        val rows = listOf(expense, refund, expense.copy(id = "coffee", accountId = "euro"))
        val current = ledger.copy(accounts = accounts + eur, transactions = rows,
            month = YearMonth.from(LocalDate.now(clock)))
        refresh(current)
        model.accept(BudgetAction.Link("r", "e"))
        runCurrent()
        assertEquals(mapOf("CNY" to listOf("其他" to 70L), "EUR" to listOf("其他" to 100L)), model.state.value.categories)
        model.accept(BudgetAction.Unlink("r"))
        runCurrent()
        assertEquals(mapOf("CNY" to listOf("其他" to 100L), "EUR" to listOf("其他" to 100L)), model.state.value.categories)
    }

    /** 业务快照已经保存，后续提醒标记写失败也不能回退金额或重新提示。 */
    @Test fun failedReminderWritePreservesSavedUnlinkAndRetriesWithoutRepeating(): Unit = scenario {
        store.books[member.key] = initial.copy(refunds = mapOf("r" to "e"))
        val rows = ledger.copy(transactions = listOf(expense, refund))
        refresh(rows)
        assertEquals("70", model.state.value.card!!.lines.single().spent.toString())
        store.failMark = true
        model.accept(BudgetAction.Unlink("r"))
        runCurrent()
        assertTrue(store.books.getValue(member.key).refunds.isEmpty())
        assertTrue(store.books.getValue(member.key).notified.isEmpty())
        assertEquals("100", model.state.value.card!!.lines.single().spent.toString())
        assertTrue(model.state.value.refunds.isEmpty())
        assertFalse(model.state.value.busy)
        assertTrue(model.state.value.error.isNotEmpty())
        assertEquals(1, alerts.size)
        refresh(rows)
        assertEquals(1, alerts.size)
        store.failMark = false
        refresh(rows)
        assertEquals(1, alerts.size)
        assertTrue(model.state.value.error.isEmpty())
        assertEquals(2, store.books.getValue(member.key).notified.size)
    }

    @Test fun replacingCacheDuringWriteKeepsSingleAlert(): Unit = scenario {
        store.block = CompletableDeferred()
        refresh()
        assertTrue(model.state.value.busy)
        refresh()
        store.block!!.complete(Unit)
        runCurrent()
        assertEquals(1, alerts.size)
        assertEquals(2, store.books.getValue(member.key).notified.size)
    }

    @Test fun changingPairDuringWriteSuppressesOldAlertAndState(): Unit = scenario {
        store.block = CompletableDeferred()
        store.books[member.key] = initial.copy(refunds = mapOf("missing" to "e"))
        refresh()
        val next = member.copy(pair = member.pair.copy(id = "new"))
        refresh(ledger, next)
        store.block!!.complete(Unit)
        runCurrent()
        assertTrue(alerts.isEmpty())
        assertTrue(store.books.getValue(member.key).notified.isEmpty())
        assertEquals(next.key, model.state.value.key)
        assertNull(model.state.value.card)
    }

    @Test fun closeAndReopenDuringWriteDeliversOnceAfterRecovery(): Unit = scenario {
        store.block = CompletableDeferred()
        store.books[member.key] = initial.copy(refunds = mapOf("missing" to "e"))
        refresh()
        model.accept(BudgetAction.Close)
        model.accept(BudgetAction.Visible(member.key) { alerts += it })
        refresh()
        store.block!!.complete(Unit)
        runCurrent()
        refresh()
        assertEquals(1, alerts.size)
        assertEquals(2, store.books.getValue(member.key).notified.size)
    }

    @Test fun cachedLedgerMissingRefundCannotConsumeThresholds(): Unit = scenario {
        val linked = initial.copy(refunds = mapOf("r" to "e"))
        store.books[member.key] = linked
        refresh(ledger.copy(loaded = false))
        assertTrue(alerts.isEmpty())
        assertEquals(linked, store.books[member.key])
        refresh(ledger.copy(transactions = listOf(expense, refund)))
        assertTrue(alerts.isEmpty())
        assertEquals("70", model.state.value.card!!.lines.single().spent.toString())
        refresh()
        assertEquals(1, alerts.size)
    }

    @Test fun oldOrUnownedEmptyLedgerCannotPurgeNewPairRefunds(): Unit = scenario {
        val next = member.copy(uid = "another", pair = member.pair.copy(id = "new"))
        val linked = initial.copy(refunds = mapOf("r" to "e"))
        store.books[next.key] = linked
        refresh(ledger, next)
        refresh(State(loaded = true), next)
        refresh(ledger.copy(ledgerKey = next.key), next)
        assertEquals(linked, store.books[next.key])
        refresh(State(loaded = true, ledgerKey = next.key), next)
        assertTrue(store.books.getValue(next.key).refunds.isEmpty())
    }

    @Test fun reopeningAcrossPaydayUsesNewPeriodWithoutLedgerChange(): Unit = scenario {
        refresh(ledger.copy(transactions = emptyList()))
        assertEquals("2024-01-04", model.state.value.card!!.start.toString())
        instant = instant.plusSeconds(86400)
        model.accept(BudgetAction.Recheck)
        runCurrent()
        assertEquals("2024-02-04", model.state.value.card!!.start.toString())
        assertEquals("100", model.state.value.card!!.lines.single().carry.toString())
    }

    @Test fun hiddenHostDoesNotAcknowledgeUntilVisibleAndCannotLeakAcrossAccounts(): Unit = scenario {
        model.accept(BudgetAction.Hidden)
        refresh()
        assertTrue(store.books.getValue(member.key).notified.isEmpty())
        model.accept(BudgetAction.Visible("other/pair") { alerts += it })
        runCurrent()
        assertTrue(alerts.isEmpty())
        model.accept(BudgetAction.Visible(member.key) { alerts += it })
        runCurrent()
        assertEquals(1, alerts.size)
        assertEquals(2, store.books.getValue(member.key).notified.size)
    }
}
