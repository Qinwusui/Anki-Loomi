package com.anki.loomi.finance

import com.anki.loomi.model.*
import java.io.IOException
import java.time.*
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

/** 本地配对与可升级、可断线的服务。 */
internal class HeatFixture : PlaceStore {
    val member = Membership("me", Couple("pair", status = "active"))
    val account = Account("a", "pair", "me", "personal", "工资", 5000, "CNY")
    val tx = Transaction("pay", "pair", "a", operatorId = "me", txType = "expense",
        category = "餐饮", amountCents = 500, occurredAt = Instant.parse("2024-02-29T15:59:00Z").epochSecond)
    val ledger = State(listOf(account), listOf(tx), YearMonth.of(2024, 2), loaded = true, ledgerKey = member.key)
    var owner = CycleOwner(member, "s")
    var remote: PlaceBook? = null
    var local = emptyMap<String, PlaceDraft>()
    var posts = 0
    var offline = false
    var permitted = true
    var sampled = 0
    var afterWrite: (suspend () -> Unit)? = null
    var waitForFix: (suspend () -> Unit)? = null
    override suspend fun current(): CycleOwner = owner
    override suspend fun read(key: String): Map<String, PlaceDraft> = local
    override suspend fun save(key: String, id: String, value: PlaceDraft?): Unit {
        local = if (value == null) local - id else local + (id to value)
    }
    override fun permitted(): Boolean = permitted
    override suspend fun sample(): String { sampled++; waitForFix?.invoke(); return "约 30.00, 120.00" }
    override suspend fun request(session: String, change: PlaceChange?): PlaceBook {
        if (offline) throw IOException()
        val old = remote ?: throw RequestFailure(404, "")
        if (change != null) {
            posts++
            if ((old.items.singleOrNull()?.revision ?: 0L) != change.revision) throw RequestFailure(409, "")
            remote = old.copy(items = listOf(change.copy(revision = change.revision + 1)))
            afterWrite?.invoke()
        }
        return requireNotNull(remote)
    }
}

/** 日期、所有分类、金额口径、定位授权和旧服务迁移。 */
class HeatTest {
    private val store = HeatFixture()
    private val repo = PlaceRepository(store)
    private val manual = PlaceDraft("市场")
    private val old = PlaceChange("pair", "pay", 1, "线上")
    private suspend fun load(ledger: State = store.ledger): PlaceWallet = repo.load(store.member, ledger)

    @Test fun leapDayUsesLocalTimeNetRefundsAllCategoriesAndSeparateCurrencies(): Unit {
        val t = store.tx
        val ledger = store.ledger.copy(accounts = listOf(store.account, store.account.copy(id = "b", currency = "USD")),
            transactions = listOf(t, t.copy(id = "usd", accountId = "b"), t.copy(id = "late", occurredAt = t.occurredAt + 60),
                t.copy(id = "prev", occurredAt = t.occurredAt - 31 * 86400), t.copy(id = "income", txType = "income"),
                t.copy(id = "other", coupleId = "other"), t.copy(id = "transfer", txType = "transfer")) +
                nonConsumption.map { t.copy(id = it, category = it) } +
                (1..6).map { t.copy(id = "id$it", amountCents = 1, category = "c$it") })
        val charts = heatCharts(store.member, ledger, mapOf("pay" to 200L), mapOf("pay" to "市场"), ZoneId.of("Asia/Shanghai"))
        val chart = charts.getValue("CNY")
        assertEquals(29, chart.days.size)
        assertEquals(306L, chart.days.last())
        assertEquals(7, chart.categories.size)
        assertEquals(500L, chart.previous["餐饮"])
        assertEquals(300L, chart.places["市场"])
        assertEquals(500L, charts.getValue("USD").days.last())
    }

    @Test fun localPreviewConflictAndUnlinkRequireCurrentOwner(): Unit = runTest {
        val local = repo.submit(load(), "pay", manual)
        assertEquals("市场", local.labels["pay"])
        store.remote = PlaceBook("pair", listOf(old))
        val preview = load()
        assertEquals(0, store.posts)
        assertEquals("线上", preview.labels["pay"])
        assertEquals(manual, preview.pending["pay"])
        store.remote = PlaceBook("pair", listOf(old.copy(revision = 2)))
        assertTrue(runCatching { repo.submit(preview, "pay", manual) }.isFailure)
        assertEquals(manual, store.local["pay"])
        val saved = repo.submit(load(), "pay", manual)
        assertTrue(store.local.isEmpty())
        assertEquals("市场", saved.labels["pay"])
        assertTrue(repo.submit(saved, "pay", null).labels.isEmpty())
        val current = load()
        store.owner = store.owner.copy(session = "new")
        assertTrue(runCatching { repo.submit(current, "pay", manual) }.isFailure)
    }

    @Test fun noImplicitSamplingAndRevocationBlocksSavingAndMigration(): Unit = runTest {
        val wallet = load()
        assertEquals(0, store.sampled)
        store.permitted = false
        assertNull(repo.sample(wallet, "pay"))
        assertEquals(0, store.sampled)
        store.permitted = true
        val point = requireNotNull(repo.sample(wallet, "pay"))
        store.permitted = false
        assertTrue(runCatching { repo.submit(wallet, "pay", point) }.isFailure)
        store.permitted = true
        repo.submit(wallet, "pay", point)
        store.permitted = false
        store.remote = PlaceBook("pair", emptyList())
        assertTrue(runCatching { repo.submit(load(), "pay", point) }.isFailure)
        assertEquals(0, store.posts)
        assertTrue(repo.discard(load(), "pay").pending.isEmpty())
    }

    @Test fun cachedLedgerOfflineAndPartnerTransactionsCannotBeEdited(): Unit = runTest {
        assertFalse(load(store.ledger.copy(loaded = false)).editable("pay"))
        val other = load(store.ledger.copy(transactions = listOf(store.tx.copy(operatorId = "other"))))
        assertFalse(other.editable("pay"))
        assertTrue(runCatching { repo.submit(other, "pay", manual) }.isFailure)
        assertTrue(runCatching { load(store.ledger.copy(ledgerKey = "other")) }.isFailure)
        store.offline = true
        assertFalse(load().editable("pay"))
    }
}
