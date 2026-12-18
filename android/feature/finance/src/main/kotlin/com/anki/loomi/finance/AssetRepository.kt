package com.anki.loomi.finance

import androidx.compose.runtime.Immutable
import com.anki.loomi.database.Snapshot
import com.anki.loomi.model.*
import com.anki.loomi.network.Api
import com.anki.loomi.sync.Sync
import java.io.IOException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.decodeFromJsonElement
import kotlinx.serialization.json.jsonObject

/** 归档与远端共用登录身份。 */
internal interface AssetStore {
    suspend fun current(): CycleOwner?
    suspend fun read(key: String): String?
    suspend fun write(row: Snapshot): Unit
    suspend fun request(session: String, change: AssetChange?): AssetBooks
}

/** 复用周期账单的身份校验、SQLCipher 及同步层配对锁。 */
internal class LocalAssetStore(private val sync: Sync, private val api: Api) : AssetStore {
    private val auth = LocalCycleStore(sync, api)
    override suspend fun current(): CycleOwner? = auth.current()
    override suspend fun read(key: String): String? = sync.archive().read(key, "assets")
    override suspend fun write(row: Snapshot): Unit = sync.saveBillImports(row.owner, listOf(row))
    override suspend fun request(session: String, change: AssetChange?): AssetBooks = api.assets(session, change)
}

/** 账户删除后保留本人未同步内容，但不重绑同名账户、不再参与汇总。 */
@Immutable @Serializable
internal data class AssetDraft(val account: Account, val entries: List<AssetEntry>, val submitted: Boolean = false)

/** 在线历史只追加。用已见版本及末条 ID 核对历史，不另存伴侣交易明文。 */
@Immutable @Serializable
internal data class AssetPrefix(val revision: Int, val last: String) {
    fun matches(entries: List<AssetEntry>?): Boolean = entries?.getOrNull(revision - 1)?.id == last
}

/** 与待核对记录使用同一 SQLCipher 行，确认同步和更新版本一同落盘。 */
@Immutable @Serializable
internal data class AssetArchive(val pending: Map<String, AssetDraft>, val prefixes: Map<String, AssetPrefix>)

/** 本机只读模式与明确不支持接口的旧版分开。 */
@Immutable
internal data class AssetWallet(
    val owner: CycleOwner, val accounts: List<Account>, val cached: Boolean,
    val remote: Map<String, List<AssetEntry>>?, val pending: Map<String, AssetDraft>,
    val prefixes: Map<String, AssetPrefix> = emptyMap(), val offline: Boolean = false,
) {
    val local: Boolean get() = remote == null
    val archive: AssetArchive get() = AssetArchive(pending, prefixes)
    // 丢回执、回退或历史截断都不能当作空仓。其他币种仍按各自完整历史汇总。
    val unresolved: Set<String> = prefixes.filterNot { (id, prefix) -> prefix.matches(remote?.get(id)) }.keys +
        (if (local) pending.filterValues { it.submitted }.keys else emptySet())
    val books: Map<String, List<AssetEntry>> = (remote ?: pending.mapValues { it.value.entries }) - unresolved
    val report: AssetReport = assetReport(accounts, books, unresolved)
    val mergeable: Set<String> = pending.keys.filterTo(mutableSetOf(), ::canMerge)

    /** 预览绑定原账户、原币种及权限。重放不合法时保留双方原始版本。 */
    private fun canMerge(id: String): Boolean {
        val draft = pending[id] ?: return false
        if (local || cached || id in unresolved || accounts.none { it.id == id && it.currency == draft.account.currency &&
                it.editableBy(owner.member.uid) }) return false
        return try {
            holdings(books[id].orEmpty() + draft.entries)
            true
        } catch (_: IllegalArgumentException) { false }
    }
}

/** 同一进程所有资产面板串行操作。退出和解除时无需等待此锁。 */
internal class AssetRepository(private val store: AssetStore) {
    private val gate = Mutex()

    /** 每次跨越异步边界都重新核对登录及配对。 */
    private suspend fun verify(owner: CycleOwner): Unit {
        currentCoroutineContext().ensureActive()
        val active = requireNotNull(store.current())
        require(owner.session.isNotBlank() && active.session == owner.session &&
            active.member.key == owner.member.key && active.member.writable && active.member.pair.id.isNotBlank())
    }

    private suspend fun read(owner: CycleOwner): AssetArchive {
        verify(owner)
        val raw = store.read(owner.member.key)
        verify(owner)
        if (raw == null) return AssetArchive(emptyMap(), emptyMap())
        // 旧归档以账户 UUID 为键，首次写入时再升级。
        val data = codec.parseToJsonElement(raw).jsonObject
        return if ("pending" in data) codec.decodeFromJsonElement<AssetArchive>(data)
            else AssetArchive(codec.decodeFromJsonElement<Map<String, AssetDraft>>(data), emptyMap())
    }

    /** 限制单行归档，超限时旧内容保持原样。 */
    private suspend fun persist(wallet: AssetWallet): AssetWallet {
        // 为旧版接近单行上限的草稿预留版本标记空间。
        val raw = codec.encodeToString(wallet.archive)
        check(raw.toByteArray().size <= 1_800_000 && codec.encodeToString(wallet.pending).toByteArray().size <= 1_500_000)
        verify(wallet.owner)
        store.write(Snapshot(wallet.owner.member.key, "assets", raw))
        verify(wallet.owner)
        return wallet
    }

    /** 读到伴侣持仓或收到本人提交回执，都记住逐账户的已知前缀。历史缺失时不降级版本。 */
    private fun rememberHistory(known: Map<String, AssetPrefix>, books: Map<String, List<AssetEntry>>?,
        live: Set<String>?): Map<String, AssetPrefix> {
        val result = known.toMutableMap()
        // 缓存空列表不能证明账户已删除。完整账本且远端也无此账户时才清除。
        if (live != null) result.keys.retainAll(live + books.orEmpty().keys)
        for ((id, entries) in books.orEmpty()) {
            if (entries.isNotEmpty() && known[id]?.matches(entries) != false) {
                result[id] = AssetPrefix(entries.size, entries.last().id)
            }
        }
        return result
    }

    /** 仅 GET 探测能力，不在读取、重启或升级时发送本机资产。 */
    suspend fun load(member: Membership, ledger: State): AssetWallet = gate.withLock {
        val owner = requireNotNull(store.current())
        require(member.writable && member.key == owner.member.key && ledger.ledgerKey == member.key &&
            ledger.accounts.all { it.coupleId == member.pair.id })
        val archive = read(owner)
        val pending = archive.pending
        val books = try {
            val result = store.request(owner.session, null)
            require(result.couple == member.pair.id)
            result.books
        } catch (e: RequestFailure) {
            if (e.status != 404 && e.status != 405) throw e
            null
        } catch (_: IOException) {
            verify(owner)
            return@withLock AssetWallet(owner, ledger.accounts, !ledger.loaded, null, pending,
                archive.prefixes, offline = true)
        }
        verify(owner)
        val live = if (ledger.loaded) ledger.accounts.mapTo(mutableSetOf()) { it.id } else null
        val prefixes = rememberHistory(archive.prefixes, books, live)
        // 超时后只按原标识和完整内容核销，不能因同名、同价误删本机记录。
        val remaining = pending.filterNot { (id, draft) ->
            val entries = books?.get(id)
            entries != null && prefixes[id]?.matches(entries) == true && entries.toSet().containsAll(draft.entries)
        }
        val wallet = AssetWallet(owner, ledger.accounts, !ledger.loaded, books, remaining, prefixes)
        if (wallet.archive == archive) wallet else persist(wallet)
    }

    /** 先落盘再尝试发送。旧版仅保存本机，升级后未确认的记录不可搭新操作发送。 */
    suspend fun save(wallet: AssetWallet, form: AssetForm): AssetWallet = gate.withLock {
        require(!wallet.offline && read(wallet.owner) == wallet.archive)
        val account = requireNotNull(wallet.accounts.singleOrNull { it.id == form.account })
        require(account.editableBy(wallet.owner.member.uid) && account.coupleId == wallet.owner.member.pair.id)
        require(form.account !in wallet.unresolved && (wallet.local || (!wallet.cached && form.account !in wallet.pending)))
        val entry = form.entry()
        holdings(wallet.books[form.account].orEmpty() + entry)
        val draft = AssetDraft(account, wallet.pending[form.account]?.entries.orEmpty() + entry, submitted = !wallet.local)
        val saved = persist(wallet.copy(pending = wallet.pending + (account.id to draft)))
        if (wallet.local) saved else send(saved, account.id)
    }

    /** 仅提交本人已查看的账户差异，服务端再次原子校验版本及所有权。 */
    suspend fun confirm(wallet: AssetWallet, id: String): AssetWallet = gate.withLock {
        require(!wallet.offline && read(wallet.owner) == wallet.archive && id in wallet.mergeable)
        val draft = wallet.pending.getValue(id)
        val saved = if (draft.submitted) wallet else persist(wallet.copy(
            pending = wallet.pending + (id to draft.copy(submitted = true))))
        send(saved, id)
    }

    /** 用户确认后仅删除本机待同步副本。 */
    suspend fun discard(wallet: AssetWallet, id: String): AssetWallet = gate.withLock {
        require(!wallet.offline && read(wallet.owner) == wallet.archive && id in wallet.pending)
        persist(wallet.copy(pending = wallet.pending - id))
    }

    /** 丢回执或冲突均保留原副本并要求刷新后核对。 */
    private suspend fun send(wallet: AssetWallet, id: String): AssetWallet {
        val owner = wallet.owner
        val before = wallet.books[id].orEmpty()
        val change = AssetChange(owner.member.pair.id, id, before.size, wallet.pending.getValue(id).entries)
        verify(owner)
        return try {
            val result = store.request(owner.session, change)
            require(result.couple == change.couple &&
                result.books[id].orEmpty().take(before.size + change.entries.size) == before + change.entries)
            val prefixes = rememberHistory(wallet.prefixes, result.books, null)
            persist(wallet.copy(remote = result.books, pending = wallet.pending - id, prefixes = prefixes))
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (e: Exception) {
            verify(owner)
            if (e is RequestFailure && e.status in setOf(401, 403)) throw e
            wallet
        }
    }
}
