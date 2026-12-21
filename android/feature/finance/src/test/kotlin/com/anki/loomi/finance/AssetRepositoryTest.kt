package com.anki.loomi.finance

import com.anki.loomi.database.Snapshot
import com.anki.loomi.model.*
import java.io.IOException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

/** 模拟旧接口、服务升级、丢回执和切换登录，不替代真实归档清理测试。 */
internal class AssetFixture : AssetStore {
    val member = Membership("me", Couple("pair", status = "active"))
    val account = Account("a", "pair", "me", "personal", "储蓄", 5000, "USD")
    val partner = account.copy(id = "b", ownerUserId = "other", balanceCents = 0)
    val ledger = State(accounts = listOf(account, partner), ledgerKey = member.key, loaded = true)
    var owner = CycleOwner(member, "login")
    var saved: Snapshot? = null
    var server: Map<String, List<AssetEntry>>? = null
    var posts = 0
    var fail = false
    var lostReply = false
    var outage: Exception? = null
    override suspend fun current(): CycleOwner = owner
    override suspend fun read(key: String): String? = saved?.takeIf { it.owner == key }?.payload
    override suspend fun write(row: Snapshot): Unit {
        if (fail) throw IOException()
        saved = row
    }
    override suspend fun request(session: String, change: AssetChange?): AssetBooks {
        if (change != null) posts++
        outage?.let { throw it }
        val books = server ?: throw RequestFailure(404, "")
        if (change != null) {
            val entries = books[change.account].orEmpty()
            if (entries.size != change.revision) throw RequestFailure(409, "")
            server = books + (change.account to (entries + change.entries))
            if (lostReply) throw IOException()
        }
        return AssetBooks("pair", requireNotNull(server))
    }
}

class AssetRepositoryTest {
    private val source = AssetFixture()
    private val repository = AssetRepository(source)
    private val buy = AssetForm("a", AssetAction.Buy, name = "证券", amount = "10", units = "2", date = "2026-01-01")
    private suspend fun load(): AssetWallet = repository.load(source.member, source.ledger)

    @Test fun oldServerSurvivesRestartDeletionAndUpgradeWithoutAutomaticUpload(): Unit = runTest {
        val first = repository.save(load(), buy)
        assertEquals(20000L, first.report.positions.getValue("a").single().units)
        val next = AssetRepository(source)
        val deleted = next.load(source.member, source.ledger.copy(accounts = emptyList()))
        assertEquals(1, deleted.pending.getValue("a").entries.size)
        assertTrue(deleted.report.positions.isEmpty())
        source.server = mapOf("a" to listOf(buy.copy(units = "1").entry()))
        val review = next.load(source.member, source.ledger)
        assertEquals(0, source.posts)
        assertEquals(10000L, review.report.positions.getValue("a").single().units)
        assertEquals(1, review.pending.size)
        val synced = next.confirm(review, "a")
        assertEquals(30000L, synced.report.positions.getValue("a").single().units)
        assertTrue(load().pending.isEmpty())
        assertEquals(1, source.posts)
    }

    @Test fun lostReplyIsReconciledByOriginalIdAndConflictKeepsBoth(): Unit = runTest {
        source.server = emptyMap()
        source.lostReply = true
        val pending = repository.save(load(), buy)
        assertTrue(pending.pending.isNotEmpty())
        assertTrue(load().pending.isEmpty())
        source.lostReply = false
        val stale = load()
        source.server = mapOf("a" to source.server!!.getValue("a") + buy.entry())
        repository.save(stale, buy)
        val conflict = load()
        assertEquals(1, conflict.pending.size)
        assertEquals(2, conflict.remote?.get("a")?.size)
        assertTrue(repository.discard(conflict, "a").pending.isEmpty())
        assertEquals(2, source.server?.get("a")?.size)
    }

    @Test fun rollbackDoesNotReplayASaleWithoutItsOnlinePurchase(): Unit = runTest {
        source.server = mapOf("a" to listOf(buy.entry()))
        source.lostReply = true
        repository.save(load(), buy.copy(action = AssetAction.Sell))
        val accepted = source.server
        source.server = null
        val old = load()
        assertEquals(AssetAction.Sell, old.pending.getValue("a").entries.single().action)
        assertNull(old.report.totals.getValue("USD").net)
        assertEquals(1, source.posts)
        source.server = accepted
        assertTrue(load().pending.isEmpty())
    }

    @Test fun acknowledgedMarketSurvivesRestartWithoutReportingBalanceAsNet(): Unit = runTest {
        source.server = emptyMap()
        val purchased = repository.save(load(), buy)
        val priced = repository.save(purchased, buy.copy(action = AssetAction.Value, amount = "20"))
        assertEquals("7000", priced.report.totals.getValue("USD").net.toString())
        assertTrue(priced.pending.isEmpty())
        val latest = source.server
        source.server = null
        val old = AssetRepository(source).load(source.member, source.ledger)
        assertNull(old.report.totals.getValue("USD").net)
        assertTrue("a" in old.unresolved)
        try { repository.save(old, buy); fail("历史缺失时不可新建交易") } catch (_: IllegalArgumentException) { }
        assertEquals(2, source.posts)
        source.server = mapOf("a" to latest!!.getValue("a").take(1))
        assertTrue("a" in load().unresolved)
        source.server = latest
        assertEquals("7000", load().report.totals.getValue("USD").net.toString())
    }

    @Test fun readOnlyPartnerPrefixAlsoBlocksOnlyAffectedCurrency(): Unit = runTest {
        val account = source.partner.copy(currency = "CNY", balanceCents = 5000)
        val ledger = source.ledger.copy(accounts = listOf(source.account, account))
        source.server = mapOf("b" to listOf(buy.entry(), buy.copy(action = AssetAction.Value, amount = "20").entry()))
        assertEquals("7000", repository.load(source.member, ledger).report.totals.getValue("CNY").net.toString())
        source.server = null
        val old = AssetRepository(source).load(source.member, ledger)
        assertNull(old.report.totals.getValue("CNY").net)
        assertEquals("5000", old.report.totals.getValue("USD").net.toString())
        assertEquals(0, source.posts)
        // 空缓存不是删除证据。确认账户消失后不再永久阻塞其他币种。
        val cached = repository.load(source.member, ledger.copy(accounts = emptyList(), loaded = false))
        assertTrue("b" in cached.unresolved)
        val deleted = repository.load(source.member, ledger.copy(accounts = listOf(source.account)))
        assertTrue(deleted.unresolved.isEmpty())
    }

    @Test fun offlineLocalRecordsAreReadableButNeverWritable(): Unit = runTest {
        repository.save(load(), buy)
        val initial = source.saved
        source.outage = IOException()
        val offline = AssetRepository(source).load(source.member, source.ledger.copy(loaded = false))
        assertEquals(20000L, offline.report.positions.getValue("a").single().units)
        try { repository.save(offline, buy); fail("离线新增") } catch (_: IllegalArgumentException) { }
        try { repository.discard(offline, "a"); fail("离线删除") } catch (_: IllegalArgumentException) { }
        assertEquals(initial, source.saved)
        assertEquals(0, source.posts)
        for (code in listOf(401, 403)) {
            source.outage = RequestFailure(code, "")
            try { load(); fail("未授权不得展示缓存") } catch (e: RequestFailure) { assertEquals(code, e.status) }
        }
    }

    @Test fun sessionPairOwnerAndStalePreviewCannotWrite(): Unit = runTest {
        suspend fun reject(block: suspend () -> Unit): Unit {
            try { block(); fail("应拦截") } catch (_: IllegalArgumentException) { }
        }
        val first = load()
        reject { repository.save(first, buy.copy(account = "b")) }
        reject { repository.load(source.member, source.ledger.copy(ledgerKey = "other")) }
        repository.save(first, buy)
        reject { repository.save(first, buy) }
        val changed = load()
        source.owner = source.owner.copy(session = "another")
        reject { repository.save(changed, buy) }
        assertEquals(1, load().pending.getValue("a").entries.size)
    }
}
