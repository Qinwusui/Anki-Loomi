package com.anki.loomi.finance

import com.anki.loomi.database.Snapshot
import com.anki.loomi.model.*
import java.io.IOException
import java.time.LocalDate
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

/** 仿真旧接口、丢回执及换号。 */
internal class JarFixture : JarStore {
    val member = Membership("me", Couple("pair", status = "active"))
    private val from = Account("a", "pair", "me", "personal", "工资", 5000, "CNY")
    private val to = Account("b", "pair", null, "shared", "基金", 0, "CNY")
    val tx = Transaction("pay", "pair", "a", "b", operatorId = "me", txType = "transfer", amountCents = 500)
    val ledger = State(listOf(from, to), listOf(tx), loaded = true, ledgerKey = member.key)
    var active = CycleOwner(member, "login")
    var row: Snapshot? = null
    var server: JarBook? = null
    var posts = 0
    var fail: Exception? = null
    var lost = false
    override suspend fun current(): CycleOwner = active
    override suspend fun read(key: String): String? = row?.takeIf { it.owner == key }?.payload
    override suspend fun write(row: Snapshot): Unit { this.row = row }
    override suspend fun sources(session: String): JarSources = JarSources()
    override suspend fun request(session: String, patch: JarPatch?): JarBook {
        fail?.let { throw it }
        val old = server ?: throw RequestFailure(404, "")
        if (patch != null) {
            posts++
            if (old.history.size != patch.revision) throw RequestFailure(409, "")
            server = old.copy(history = old.history + patch.items.map { it.id }, items = old.items + patch.items)
            if (lost) throw IOException()
        }
        return requireNotNull(server)
    }
}

class JarTest {
    private val store = JarFixture()
    private val repo = JarRepository(store)
    private val open = JarItem("jar", "me", JarKind.Open, name = "旅行", amount = 1200, monthly = 300, currency = "CNY")
    private val pay = JarItem("tx", "me", JarKind.Deposit, "jar", amount = 500, transfer = "pay")
    private val now = LocalDate.of(2026, 12, 31)
    private suspend fun load(): JarWallet = repo.load(store.member, store.ledger)

    @Test fun contributionAndForecastReflectBothPartnersAndWithdrawals(): Unit {
        val other = pay.copy(id = "other", user = "other", transfer = "second", amount = 200)
        val out = other.copy(id = "third", kind = JarKind.Withdraw, transfer = "third", amount = 100)
        val jar = jars(listOf(open, pay, other, out), "me", now).single()
        assertEquals(500L, jar.mine)
        assertEquals(200L, jar.partner)
        assertEquals(100L, jar.withdrawn)
        assertEquals(600L, jar.balance)
        assertEquals("2027-02-28", jar.estimate)
        assertNull(jars(listOf(open.copy(monthly = 0)), "me", now).single().estimate)
        assertNull(jars(listOf(open.copy(amount = Long.MAX_VALUE, monthly = 1)), "me", now).single().estimate)
    }

    @Test fun localRejectsDuplicatesOverdraftCrossPairAndMixedCurrency(): Unit = runTest {
        val start = repo.save(load(), open)
        assertThrows(IllegalArgumentException::class.java) { start.apply(pay.copy(kind = JarKind.Withdraw)) }
        assertThrows(IllegalArgumentException::class.java) { start.apply(pay.copy(user = "other")) }
        assertThrows(IllegalArgumentException::class.java) { start.apply(pay.copy(amount = 501)) }
        val next = repo.save(start, pay)
        assertThrows(IllegalArgumentException::class.java) { next.apply(pay.copy(id = "again")) }
        val usd = repo.save(next, open.copy(id = "usd", currency = "USD"))
        assertTrue(usd.available("USD").isEmpty())
        val removed = repo.load(store.member, store.ledger.copy(transactions = emptyList()))
        assertTrue(removed.missing)
        val unlink = JarItem("undo", "me", JarKind.Unlink, "jar", transfer = "pay")
        assertFalse(repo.save(removed, unlink).missing)
        store.active = store.active.copy(session = "other")
        assertTrue(runCatching { repo.save(usd, unlink) }.isFailure)
    }

    @Test fun reviewedMigrationRecoversLostReplyAndFreezesOnRollback(): Unit = runTest {
        repo.save(repo.save(load(), open), pay)
        store.server = JarBook("pair", emptyList(), emptyList())
        val review = load()
        assertEquals(0, store.posts)
        assertTrue(review.canConfirm)
        store.lost = true
        assertTrue(repo.confirm(review).archive.submitted)
        assertTrue(load().archive.pending.isEmpty())
        assertEquals(1, store.posts)
        store.server = null
        assertTrue(load().missing)
        store.fail = IOException()
        assertTrue(load().offline)
        store.fail = RequestFailure(403, "")
        assertTrue(runCatching { load() }.isFailure)
    }

    @Test fun conflictKeepsBothCopiesAndNoImplicitUpload(): Unit = runTest {
        repo.save(repo.save(load(), open), pay)
        store.server = JarBook("pair", listOf("second", "other"),
            listOf(open.copy(id = "second"), pay.copy(id = "other", jar = "second")))
        val review = load()
        assertFalse(review.canConfirm)
        assertEquals(2, review.items.size)
        assertEquals(2, review.archive.pending.size)
        assertEquals(0, store.posts)
    }

    @Test fun goalPreviewExcludesSavedNotesAndForeignOrTestDrafts(): Unit {
        val draft = LifeDraft("goal", "wish", title = "计划", body = "正文", owner = true,
            goalCents = 2000, monthlyCents = 100, note = "隐私", savedCents = 400)
        val state = LifeState(drafts = listOf(draft, draft.copy(owner = false), draft.copy(feature = "daily")))
        val source = jarGoals(state).single()
        assertTrue(jarGoals(state.copy(testing = true)).isEmpty())
        val item = JarForm().select(source).entry("me")
        assertEquals("goal", item.goal)
        assertEquals(2000, item.amount)
        assertEquals("CNY", item.currency)
        assertEquals(100, item.monthly)
        assertEquals(0L, jars(listOf(item), "me", now).single().balance)
        assertFalse(item.toString().contains("隐私"))
    }

    @Test fun unconfirmedWriteMustRefreshBeforeDiscardOrRetry(): Unit = runTest {
        store.server = JarBook("pair", emptyList(), emptyList())
        store.lost = true
        val uncertain = repo.save(load(), open)
        assertFalse(uncertain.canConfirm)
        assertTrue(runCatching { repo.discard(uncertain) }.isFailure)
        val recovered = load()
        assertEquals(listOf(open), recovered.items)
        assertTrue(recovered.archive.pending.isEmpty())
        store.server = JarBook("pair", emptyList(), emptyList())
        assertTrue(load().historyMissing)
    }

    @Test fun staleSessionReturnsAuthorizationFailureInsteadOfEditableSnapshot(): Unit = runTest {
        val before = load()
        store.active = store.active.copy(session = "other")
        val error = runCatching { repo.save(before, open) }.exceptionOrNull()
        assertEquals(401, (error as? RequestFailure)?.status)
        assertNull(store.row)
    }

    @Test fun repairOnlyPendingItemAndRespectDependentWithdrawals(): Unit = runTest {
        val out = pay.copy(id = "out", transfer = "out", kind = JarKind.Withdraw, amount = 100)
        val second = open.copy(id = "second", wish = "gone", name = "第二罐")
        val secondPay = pay.copy(id = "paid", transfer = "secondTx", jar = "second")
        val ledger = store.ledger.copy(transactions = listOf(store.tx,
            store.tx.copy(id = "out", amountCents = 100), store.tx.copy(id = "secondTx")))
        var pending = repo.load(store.member, ledger)
        for (item in listOf(open, second, pay, secondPay, out)) pending = repo.save(pending, item)
        store.server = JarBook("pair", emptyList(), emptyList())
        val missing = repo.load(store.member, ledger.copy(transactions = ledger.transactions.drop(1)))
        assertFalse(missing.canConfirm)
        assertTrue(runCatching { repo.repair(missing, pay) }.isFailure)
        val withoutOut = repo.repair(missing, out)
        val fixed = repo.repair(repo.repair(withoutOut, pay), second)
        assertEquals(listOf(open, second.copy(wish = ""), secondPay), fixed.archive.pending)
        assertTrue(fixed.canConfirm)
        assertEquals(0, store.posts)
        assertEquals(fixed.archive.pending, repo.confirm(fixed).items)
    }

    @Test fun conflictingTransferOrGoalCanBeDetachedWithoutChangingRemote(): Unit = runTest {
        val source = open.copy(goal = "goal")
        repo.save(repo.save(load(), source), pay)
        val shared = listOf(source.copy(id = "other"), pay.copy(id = "used", jar = "other"))
        store.server = JarBook("pair", shared.map { it.id }, shared)
        val review = load()
        assertFalse(review.canConfirm)
        assertTrue(runCatching { repo.repair(review, shared.last()) }.isFailure)
        val fixed = repo.repair(repo.repair(review, source), pay)
        assertTrue(fixed.canConfirm)
        assertEquals(shared, store.server?.items)
        assertEquals(listOf(open), fixed.archive.pending)
        assertEquals(0, store.posts)
        store.lost = true
        val lost = repo.confirm(fixed)
        assertTrue(runCatching { repo.repair(lost, open) }.isFailure)
        assertTrue(load().archive.pending.isEmpty())
    }
}
