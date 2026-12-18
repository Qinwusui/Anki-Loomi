package com.anki.loomi.finance

import androidx.compose.runtime.Immutable
import com.anki.loomi.database.Snapshot
import com.anki.loomi.model.*
import com.anki.loomi.network.Api
import com.anki.loomi.sync.Sync
import java.io.IOException
import java.time.LocalDate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString

/** 归档与接口共用当前登录，来源仅由本人点选后读取。 */
internal interface JarStore {
    suspend fun current(): CycleOwner?
    suspend fun read(key: String): String?
    suspend fun write(row: Snapshot): Unit
    suspend fun request(session: String, patch: JarPatch?): JarBook
    suspend fun sources(session: String): JarSources
}

/** SQLCipher 快照沿用同步层的配对锁和解绑清理。 */
internal class LocalJarStore(private val sync: Sync, private val api: Api) : JarStore {
    private val login = LocalCycleStore(sync, api)
    override suspend fun current(): CycleOwner? = login.current()
    override suspend fun read(key: String): String? = sync.archive().read(key, "jars")
    override suspend fun write(row: Snapshot): Unit = sync.saveBillImports(row.owner, listOf(row))
    override suspend fun request(session: String, patch: JarPatch?): JarBook = api.jars(session, patch)
    override suspend fun sources(session: String): JarSources {
        val wishes = api.jarWishes(session).map { JarSource(it.title, wish = it.id) }
        return try {
            JarSources(wishes + jarGoals(api.lifeAI(session)))
        } catch (e: RequestFailure) {
            if (e.status !in listOf(404, 405)) throw e
            JarSources(wishes, partial = true)
        }
    }
}

/** 仅保存本人本机记录及已知版本。伴侣在线明细不复制到本机。 */
@Serializable @Immutable
internal data class JarArchive(
    val pending: List<JarItem> = emptyList(), val submitted: Boolean = false, val prefix: AssetPrefix? = null,
) {
    fun matches(book: JarBook?): Boolean = prefix == null || book?.history?.getOrNull(prefix.revision - 1) == prefix.last
}

/** 在同一预览版本内应用一个操作。修改只涉及明确选择的关联。 */
private fun List<JarItem>.withItem(item: JarItem): List<JarItem> {
    require(none { it.id == item.id })
    return when (item.kind) {
        JarKind.Open -> {
            require(item.amount > 0 && item.monthly >= 0 && item.name.isNotBlank() && item.currency.length == 3)
            require(item.goal.isEmpty() || item.currency == "CNY" && item.wish.isEmpty())
            require(none { item.goal.isNotEmpty() && it.goal == item.goal || item.wish.isNotEmpty() && it.wish == item.wish })
            this + item
        }
        JarKind.Deposit, JarKind.Withdraw -> {
            require(any { it.id == item.jar && it.kind == JarKind.Open })
            require(item.transfer.isNotEmpty() && none { it.transfer == item.transfer })
            this + item
        }
        JarKind.Detach -> {
            val source = single { it.id == item.jar && it.kind == JarKind.Open && it.user == item.user }
            require(source.goal.isNotBlank() || source.wish.isNotBlank())
            map { if (it == source) it.copy(goal = "", wish = "") else it }
        }
        JarKind.Unlink -> {
            require(item.transfer.isNotEmpty())
            val old = single { it.jar == item.jar && it.transfer == item.transfer && it.user == item.user }
            this - old
        }
    }
}

/** 本机内容与已同步记录保持独立。缺少已知线上版本时，回落旧接口也不允许继续记账。 */
@Immutable
internal data class JarWallet(
    val owner: CycleOwner, val ledger: State, val remote: JarBook?, val archive: JarArchive,
    val offline: Boolean = false, val refreshRequired: Boolean = false,
) {
    val local: Boolean get() = remote == null
    val uid: String get() = owner.member.uid
    val historyMissing: Boolean = !archive.matches(remote) || local && archive.submitted
    val items: List<JarItem> = if (historyMissing) emptyList() else remote?.items ?: archive.pending
    val accounts: Map<String, Account> = ledger.accounts.associateBy { it.id }
    val transfers: Map<String, Transaction> = ledger.transactions.filter {
        it.coupleId == owner.member.pair.id && it.txType == "transfer" && it.amountCents > 0 &&
            accounts[it.accountId]?.currency != null && accounts[it.accountId]?.currency == accounts[it.toAccountId]?.currency
    }.associateBy { it.id }
    val currencies: List<String> = (listOf("CNY") + accounts.values.map { it.currency }).distinct()
    val missing: Boolean = historyMissing || items.any { it.transfer.isNotEmpty() &&
        (transfers[it.transfer]?.amountCents != it.amount || transfers[it.transfer]?.operatorId != it.user) }
    val writable: Boolean = !offline && !historyMissing && ledger.loaded && (local || archive.pending.isEmpty())
    val canConfirm: Boolean = !refreshRequired && !local && !offline && ledger.loaded && !missing && archive.pending.isNotEmpty() &&
        validPatch(archive.pending)

    // 仅本机待迁移记录允许逐条修改。远端已接受的提交只能按线上规则另行解绑。
    private val pendingOnly = remote != null && !offline && !historyMissing && !refreshRequired && ledger.loaded &&
        archive.pending.none { it.id in remote.history }
    private val localBalances: Map<String, Long> = archive.pending.groupBy { it.jar }.mapValues { (_, rows) ->
        rows.sumOf { if (it.kind == JarKind.Withdraw) -it.amount else it.amount }
    }

    /** 暂存提款必须先有足够的暂存贡献，不能借用线上余额。 */
    fun canRepair(item: JarItem): Boolean {
        if (!pendingOnly || item.user != uid || item !in archive.pending) return false
        return when (item.kind) {
            JarKind.Open -> item.wish.isNotBlank() || item.goal.isNotBlank()
            JarKind.Deposit -> localBalances.getValue(item.jar) >= item.amount
            JarKind.Withdraw -> true
            JarKind.Detach, JarKind.Unlink -> false
        }
    }

    /** 只允许绑定本人操作且双端同币的既有转账。 */
    fun available(currency: String): List<Transaction> {
        val used = items.mapTo(mutableSetOf()) { it.transfer }
        return transfers.values.filter { it.operatorId == uid && accounts[it.accountId]?.currency == currency && it.id !in used }
    }

    private fun checkItem(before: List<JarItem>, item: JarItem): List<JarItem> {
        require(item.user == uid && remote?.history?.contains(item.id) != true)
        if (item.kind == JarKind.Deposit || item.kind == JarKind.Withdraw) {
            val tx = requireNotNull(transfers[item.transfer])
            val jar = before.single { it.id == item.jar }
            require(tx.operatorId == uid && tx.amountCents == item.amount && accounts[tx.accountId]?.currency == jar.currency)
        }
        return before.withItem(item)
    }

    private fun validPatch(patch: List<JarItem>): Boolean = try {
        val next = patch.fold(items, ::checkItem)
        jars(next, uid, LocalDate.ofEpochDay(0))
        true
    } catch (_: IllegalArgumentException) { false }
      catch (_: NoSuchElementException) { false }
      catch (_: ArithmeticException) { false }

    /** 旧服务保留有效关联，服务升级时先迁移贡献，再迁移提款，避免解绑后历史排序产生假透支。 */
    fun apply(item: JarItem): List<JarItem> {
        require(writable && (!missing || local && item.kind == JarKind.Unlink))
        require(validPatch(listOf(item)))
        return checkItem(items, item).sortedBy { it.kind == JarKind.Withdraw }
    }
}

/** 同一进程的面板共享串行入口。跨设备由服务端按配对版本原子追加。 */
internal class JarRepository(private val store: JarStore) {
    private val gate = Mutex()

    private suspend fun verify(owner: CycleOwner): Unit {
        currentCoroutineContext().ensureActive()
        val active = store.current()
        if (active == null || active.session != owner.session || active.session.isBlank() ||
            active.member.key != owner.member.key || !active.member.writable || active.member.pair.id.isBlank()) {
            throw RequestFailure(401, "请重新登录")
        }
    }

    private suspend fun read(owner: CycleOwner): JarArchive {
        verify(owner)
        val raw = store.read(owner.member.key)
        verify(owner)
        return raw?.let { codec.decodeFromString<JarArchive>(it) } ?: JarArchive()
    }

    private suspend fun persist(wallet: JarWallet): JarWallet {
        val data = codec.encodeToString(wallet.archive)
        check(data.toByteArray().size <= 1_500_000)
        verify(wallet.owner)
        store.write(Snapshot(wallet.owner.member.key, "jars", data))
        verify(wallet.owner)
        return wallet
    }

    /** 仅由打开选单的本人发起，不随页面同步读取生活助手。 */
    suspend fun sources(owner: CycleOwner): JarSources {
        verify(owner)
        val result = store.sources(owner.session)
        verify(owner)
        return result
    }

    /** 只有明确缺少接口才允许本机写入，服务回退和断网都不视为空罐。 */
    suspend fun load(member: Membership, ledger: State): JarWallet = gate.withLock {
        val owner = requireNotNull(store.current())
        require(member.key == owner.member.key && member.writable && ledger.ledgerKey == member.key &&
            ledger.accounts.all { it.coupleId == member.pair.id })
        val archive = read(owner)
        val book = try {
            store.request(owner.session, null)
        } catch (e: RequestFailure) {
            if (e.status !in listOf(404, 405)) throw e
            null
        } catch (_: IOException) {
            verify(owner)
            return@withLock JarWallet(owner, ledger, null, archive, offline = true)
        }
        verify(owner)
        val wallet = JarWallet(owner, ledger, book, archive)
        if (book == null) return@withLock wallet
        accept(wallet, book)
    }

    /** 回执可丢失，必须在同一配对历史中找到完整的操作序列才能核销。 */
    private suspend fun accept(wallet: JarWallet, book: JarBook): JarWallet {
        val old = wallet.archive
        require(book.couple == wallet.owner.member.pair.id)
        if (!old.matches(book)) return wallet
        val prefix = book.history.lastOrNull()?.let { AssetPrefix(book.history.size, it) }
        val ids = old.pending.map { it.id }
        val start = book.history.indexOf(ids.firstOrNull())
        val acknowledged = old.submitted && start >= 0 && book.history.drop(start).take(ids.size) == ids
        val archive = if (acknowledged) JarArchive(prefix = prefix) else old.copy(prefix = prefix)
        val result = wallet.copy(archive = archive, remote = book)
        return if (old == archive) result else persist(result)
    }

    /** 本机只登记，线上操作先落盘待核对副本。 */
    suspend fun save(wallet: JarWallet, item: JarItem): JarWallet = gate.withLock {
        require(read(wallet.owner) == wallet.archive)
        val next = wallet.apply(item)
        if (wallet.local) persist(wallet.copy(archive = JarArchive(next))) else submit(wallet, listOf(item))
    }

    /** 仅改本机差异。来源失效时保留已核对的金额，转账解除时不改动其他罐和原流水。 */
    suspend fun repair(wallet: JarWallet, item: JarItem): JarWallet = gate.withLock {
        require(read(wallet.owner) == wallet.archive && wallet.canRepair(item))
        val remaining = if (item.kind == JarKind.Open) {
            wallet.archive.pending.map { if (it == item) it.copy(wish = "", goal = "") else it }
        } else wallet.archive.pending - item
        val archive = wallet.archive.copy(pending = remaining, submitted = false)
        persist(wallet.copy(archive = archive))
    }

    /** 差异须本人确认，不能随打开或重试其他操作静默提交。 */
    suspend fun confirm(wallet: JarWallet): JarWallet = gate.withLock {
        require(read(wallet.owner) == wallet.archive && wallet.canConfirm)
        submit(wallet, wallet.archive.pending)
    }

    /** 只清理预览过的本机副本，绝不撤销线上记录。 */
    suspend fun discard(wallet: JarWallet): JarWallet = gate.withLock {
        require(read(wallet.owner) == wallet.archive && wallet.remote != null && !wallet.historyMissing && !wallet.refreshRequired)
        persist(wallet.copy(archive = JarArchive(prefix = wallet.archive.prefix)))
    }

    private suspend fun submit(wallet: JarWallet, items: List<JarItem>): JarWallet {
        val book = requireNotNull(wallet.remote)
        val saved = persist(wallet.copy(archive = wallet.archive.copy(pending = items, submitted = true)))
        val patch = JarPatch(book.couple, book.history.size, items)
        return try {
            val result = store.request(wallet.owner.session, patch)
            verify(wallet.owner)
            require(result.history == book.history + items.map { it.id })
            accept(saved, result)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            verify(wallet.owner)
            if (e is RequestFailure && e.status in listOf(401, 403)) throw e
            saved.copy(refreshRequired = true)
        }
    }
}
