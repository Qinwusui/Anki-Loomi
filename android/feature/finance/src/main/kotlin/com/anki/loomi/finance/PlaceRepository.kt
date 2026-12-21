package com.anki.loomi.finance

import androidx.compose.runtime.Immutable
import com.anki.loomi.model.*
import com.anki.loomi.network.Api
import com.anki.loomi.sync.ForegroundPlace
import com.anki.loomi.sync.Sync
import java.io.IOException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** 定位、登录、加密归档与网络边界。 */
internal interface PlaceStore {
    suspend fun current(): CycleOwner?
    suspend fun read(key: String): Map<String, PlaceDraft>
    suspend fun save(key: String, id: String, value: PlaceDraft?): Unit
    suspend fun request(session: String, change: PlaceChange?): PlaceBook
    fun permitted(): Boolean
    suspend fun sample(): String?
}

/** 沿用配对锁，远端地点不进入本机快照。 */
internal class LocalPlaceStore(private val sync: Sync, private val api: Api, private val source: ForegroundPlace) : PlaceStore {
    private val login = LocalCycleStore(sync, api)
    override suspend fun current(): CycleOwner? = login.current()
    override suspend fun read(key: String): Map<String, PlaceDraft> =
        sync.archive().read(key, "places")?.let { codec.decodeFromString<Map<String, PlaceDraft>>(it) }.orEmpty()
    override suspend fun save(key: String, id: String, value: PlaceDraft?): Unit = sync.savePlace(key, id, value)
    override suspend fun request(session: String, change: PlaceChange?): PlaceBook = api.places(session, change)
    override fun permitted(): Boolean = source.permitted()
    override suspend fun sample(): String? = source.sample()
}

/** 新接口可用时统计只计线上标签。旧版草稿逐笔核对，两份均可查看。 */
@Immutable
internal data class PlaceWallet(
    val owner: CycleOwner, val ledger: State, val remote: PlaceBook?, val pending: Map<String, PlaceDraft>,
    val offline: Boolean = false,
) {
    private val own = ledger.transactions.filter { it.operatorId == owner.member.uid &&
        it.txType == "expense" && it.category.trim() !in nonConsumption }.mapTo(hashSetOf()) { it.id }
    val online: Map<String, PlaceChange> = remote?.items.orEmpty().associateBy { it.transaction }
    val labels: Map<String, String> = if (remote == null) pending.mapValues { it.value.label }
        else online.filterValues { it.label.isNotBlank() }.mapValues { it.value.label }

    /** 共同账户也不能替另一方标注地点。 */
    fun editable(id: String): Boolean = ledger.loaded && !offline && id in own
}

/** 单笔提交只携带用户预览的标签、流水和版本，刷新从不上传。 */
internal class PlaceRepository(private val store: PlaceStore) {
    private val gate = Mutex()

    private suspend fun verify(owner: CycleOwner): Unit {
        currentCoroutineContext().ensureActive()
        val active = store.current()
        require(active?.session == owner.session && active.member.key == owner.member.key && active.member.writable)
    }

    /** 已登录的旧服务允许本机使用，网络中断只读，鉴权失败不展示地点。 */
    suspend fun load(member: Membership, ledger: State): PlaceWallet = gate.withLock {
        val owner = requireNotNull(store.current())
        require(member.writable && member.key == owner.member.key && member.key == ledger.ledgerKey &&
            ledger.transactions.all { it.coupleId == member.pair.id } && ledger.accounts.all { it.coupleId == member.pair.id })
        var offline = false
        val remote = try {
            store.request(owner.session, null)
        } catch (failure: RequestFailure) {
            if (failure.status !in listOf(404, 405)) throw failure
            null
        } catch (_: IOException) {
            offline = true
            null
        }
        require(remote == null || remote.couple == member.pair.id && remote.items.all { it.couple == remote.couple })
        val pending = store.read(member.key)
        verify(owner)
        PlaceWallet(owner, ledger, remote, pending, offline)
    }

    /** 系统回调返回后再次检查当前会话和权限。 */
    suspend fun sample(wallet: PlaceWallet, id: String): PlaceDraft? {
        require(wallet.editable(id))
        verify(wallet.owner)
        if (!store.permitted()) return null
        val label = store.sample() ?: return null
        verify(wallet.owner)
        return if (store.permitted()) PlaceDraft(label, sampled = true) else null
    }

    /** 只丢弃已核对的本机副本，不触碰线上记录。 */
    suspend fun discard(wallet: PlaceWallet, id: String): PlaceWallet = gate.withLock {
        require(wallet.editable(id) && wallet.remote != null && id in wallet.pending)
        verify(wallet.owner)
        val key = wallet.owner.member.key
        require(store.read(key)[id] == wallet.pending[id])
        store.save(key, id, null)
        wallet.copy(pending = wallet.pending - id)
    }

    /** 保存和撤下均按预览版本写入，冲突不覆盖本机副本。 */
    suspend fun submit(wallet: PlaceWallet, id: String, draft: PlaceDraft?): PlaceWallet = gate.withLock {
        require(wallet.editable(id))
        if (draft != null) require(draft.label.isNotBlank() && draft.label == draft.label.trim() &&
            draft.label.length <= 48 && draft.label.none(Char::isISOControl))
        val key = wallet.owner.member.key
        require(store.read(key)[id] == wallet.pending[id])
        verify(wallet.owner)
        if (draft?.sampled == true && !store.permitted()) throw SecurityException()
        if (wallet.remote == null) {
            store.save(key, id, draft)
            verify(wallet.owner)
            val updated = if (draft == null) wallet.pending - id else wallet.pending + (id to draft)
            return@withLock wallet.copy(pending = updated)
        }
        val patch = PlaceChange(wallet.remote.couple, id, wallet.online[id]?.revision ?: 0L, draft?.label.orEmpty())
        val book = store.request(wallet.owner.session, patch)
        verify(wallet.owner)
        require(book.couple == patch.couple && book.items.single { it.transaction == id } ==
            patch.copy(revision = patch.revision + 1))
        if (id in wallet.pending) store.save(key, id, null)
        wallet.copy(remote = book, pending = wallet.pending - id)
    }
}
