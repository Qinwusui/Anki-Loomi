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
    val partner = account.copy(id = "b", ownerUserId = "other")
    val ledger = State(accounts = listOf(account, partner), ledgerKey = member.key, loaded = true)
    var owner = CycleOwner(member, "login")
    var saved: Snapshot? = null
    var server: Map<String, List<AssetEntry>>? = null
    var posts = 0
    var fail = false
    var lostReply = false
    override suspend fun current(): CycleOwner = owner
    override suspend fun read(key: String): String? = saved?.takeIf { it.owner == key }?.payload
    override suspend fun write(row: Snapshot): Unit {
        if (fail) throw IOException()
        saved = row
    }
    override suspend fun request(session: String, change: AssetChange?): AssetBooks {
        if (change != null) posts++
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
