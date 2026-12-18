package com.anki.loomi.finance

import com.anki.loomi.database.Snapshot
import com.anki.loomi.model.Account
import com.anki.loomi.model.Couple
import com.anki.loomi.model.Membership
import com.anki.loomi.model.Transaction
import java.time.Clock
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneOffset
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.launchIn
import kotlinx.coroutines.flow.onEach
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.Assert.*
import org.junit.Test

/** 保持写盘挂起，让第二次刷新与配对变更在可控位置插入。 */
@OptIn(ExperimentalCoroutinesApi::class)
class BudgetModelTest {
    @Test fun replacingCacheDuringWriteKeepsSingleAlert(): Unit = checkRefresh(false)
    @Test fun changingPairDuringWriteSuppressesOldAlertAndState(): Unit = checkRefresh(true)

    private fun checkRefresh(changePair: Boolean): Unit = runTest {
        val worker = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(worker)
        try {
            val member = Membership("me", Couple("pair", status = "active"))
            val clock = Clock.fixed(Instant.parse("2024-02-03T10:00:00Z"), ZoneOffset.UTC)
            val state = State(accounts = listOf(Account("m", "pair", "me", "personal", currency = "CNY")),
                transactions = listOf(Transaction("e", "pair", "m", txType = "expense", amountCents = 81,
                    occurredAt = clock.instant().epochSecond)))
            val allowWrite = CompletableDeferred<Unit>()
            var saved = BudgetBook().update(BudgetScope(false, "CNY"), LocalDate.now(clock), 1, 100).snapshot(member.key)
            val store = object : BudgetStore {
                override suspend fun read(key: String): String? = saved.takeIf { it.owner == key }?.payload
                override suspend fun write(row: Snapshot): Unit {
                    allowWrite.await()
                    saved = row
                }
            }
            val model = BudgetModel(store, worker, clock)
            val alerts = mutableListOf<String>()
            model.effects.onEach { alerts.add(it) }.launchIn(backgroundScope)
            model.accept(BudgetAction.Refresh(member, state))
            runCurrent()
            assertTrue(model.state.value.busy)
            val next = if (changePair) member.copy(pair = member.pair.copy(id = "new")) else member
            model.accept(BudgetAction.Refresh(next, state.copy(loaded = true)))
            allowWrite.complete(Unit)
            runCurrent()
            assertEquals(if (changePair) 0 else 1, alerts.size)
            assertEquals(next.key, model.state.value.key)
            assertEquals(changePair, model.state.value.card == null)
        } finally {
            Dispatchers.resetMain()
        }
    }
}
