package com.anki.loomi.anniversary

import androidx.compose.runtime.Immutable
import com.anki.loomi.model.*
import com.anki.loomi.network.Api
import com.anki.loomi.network.DriveService
import com.anki.loomi.sync.Sync
import java.time.LocalDate
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first

/** 账本模块只解析当前分区的预算，不向服务端发送任何预算数据。 */
typealias TravelBudgets = (String?, LocalDate) -> List<TravelChoice>

/** 所有更新携带本人刚才所见的一站或一段，旧确认不得覆盖新行程。 */
sealed interface TravelIntent {
    data object Reload : TravelIntent
    data object Close : TravelIntent
    data class Save(val before: TravelStop?, val draft: TravelDraft) : TravelIntent
    data class Delete(val row: TravelStop) : TravelIntent
    data class Estimate(val from: TravelStop, val to: TravelStop) : TravelIntent
    data class Ride(val from: TravelStop, val to: TravelStop, val minutes: Int) : TravelIntent
    data class Browse(val row: TravelStop, val source: TravelSource, val budgets: TravelBudgets?) : TravelIntent
    data class Link(val row: TravelStop, val choice: TravelChoice) : TravelIntent
    data class Unlink(val row: TravelStop, val ref: TravelRef) : TravelIntent
}

/** 仅显示本次明确授权的两点估值，不自动写入。 */
@Immutable
data class TravelEstimate(val from: String, val to: String, val minutes: Int)

/** 旅行预算、流水和双人相册使用原模块授权，关联本身不包含明细。 */
internal val TravelSource.protection: LockArea get() = when (this) {
    TravelSource.Album -> LockArea.Album
    TravelSource.Budget, TravelSource.Bill -> LockArea.Ledger
}

/** 预览只在前台内存保留，数据源通知变化或断线即清空。 */
@Immutable
data class TravelState(
    val ready: Boolean = false, val rows: List<TravelStop> = emptyList(), val busy: Boolean = false,
    val saved: Long = 0, val problem: String = "", val error: String = "",
    val estimate: TravelEstimate? = null, val preview: String? = null,
    val source: TravelSource? = null, val choices: List<TravelChoice> = emptyList(),
) {
    val clashes: Set<String> = conflicts(rows)

    /** 即使旧请求晚于上锁返回，也不能继续渲染和选取来源明细。 */
    internal fun visibleFor(lock: LockSession): TravelState =
        if (source != null && !lock.allowed(source.protection)) hide() else this

    /** 不保留旧摘要给下一次预览。 */
    internal fun hide(): TravelState = copy(preview = null, choices = emptyList(), source = null, estimate = null, error = "")
}

/** 只在确认网络返回当前配对的完整清单后移除失效引用。 */
private fun TravelStop.prune(source: TravelSource, valid: Set<TravelRef>): TravelStop {
    return copy(links = links.filterTo(linkedSetOf()) { it.source != source || it in valid })
}

/** 变更在配对锁内按最新列表执行，编辑站点不接受外来引用或外来通勤数据。 */
internal fun travelChange(rows: List<TravelStop>, action: TravelIntent): List<TravelStop> {
    fun replace(row: TravelStop, next: TravelStop?): List<TravelStop> {
        require(row in rows)
        return itinerary(rows - row + listOfNotNull(next), row.id.takeIf { row.point != next?.point })
    }
    return when (action) {
        is TravelIntent.Save -> {
            val row = requireNotNull(action.draft.stop())
            val old = action.before
            if (old == null) {
                require(rows.none { it.id == row.id })
                itinerary(rows + row)
            } else {
                require(row.id == old.id)
                val links = old.links.filterTo(linkedSetOf()) {
                    it.source != TravelSource.Budget || row.localStart.toLocalDate() == old.localStart.toLocalDate()
                }
                replace(old, row.copy(links = links, ride = old.ride))
            }
        }
        is TravelIntent.Delete -> replace(action.row, null)
        is TravelIntent.Ride -> {
            require(rows.getOrNull(rows.indexOf(action.to) - 1) == action.from)
            val ride = if (action.minutes == 0) null else TravelRide(action.from.id, action.minutes)
            replace(action.to, action.to.copy(ride = ride))
        }
        is TravelIntent.Link -> {
            val selected = action.choice.ref
            val keep = action.row.links.filterTo(linkedSetOf()) {
                selected.source != TravelSource.Budget || it.source != TravelSource.Budget
            }
            replace(action.row, action.row.copy(links = keep + selected))
        }
        is TravelIntent.Unlink -> replace(action.row, action.row.copy(links = action.row.links - action.ref))
        TravelIntent.Reload -> itinerary(rows)
        is TravelIntent.Browse, is TravelIntent.Estimate, TravelIntent.Close -> error("非归档操作")
    }
}

/** 生活页持有的单一旅行控制器。本人编辑与预览分开取消，断线不丢手动输入。 */
internal class TravelController(
    private val api: Api, private val sync: Sync, private val io: CoroutineDispatcher,
    private val state: () -> TravelState, private val update: (TravelState.() -> TravelState) -> Unit,
    private val notice: (String) -> Unit, private val task: (suspend CoroutineScope.() -> Unit) -> Job,
) {
    private val member = sync.member.value
    private var session = ""
    private var watch: Job? = null
    private var work: Job? = null
    private var preview: Job? = null
    // 只有关联提交依赖预览有效性，断线时不取消手动编辑和解绑。
    private var linking: Job? = null
    private var connected = false

    private fun active(): Boolean = session.isNotBlank() && sync.member.value.key == member.key && sync.member.value.writable

    /** 重新进入前台时不复用前一登录的摘要或授权。 */
    fun start(id: String): Unit {
        stop()
        session = id
        if (!active()) return
        dispatch(TravelIntent.Reload)
        watch = task {
            launch {
                api.cardOnline.collect { online ->
                    connected = online
                    if (!online && state().source in setOf(TravelSource.Bill, TravelSource.Album)) invalidate()
                }
            }
            launch {
                api.events.collect { event ->
                    val source = state().source
                    if ((event.type == "finance.event" && source == TravelSource.Bill) ||
                        (event.type == "plaza.event" && source == TravelSource.Album)) invalidate()
                }
            }
            sync.member.collect { if (!active()) stop() }
        }
    }

    /** 主动离开、换号或解绑时底层请求随生命周期终止。 */
    fun stop(): Unit {
        session = ""
        connected = false
        watch?.cancel()
        work?.cancel()
        preview?.cancel()
        update { TravelState(saved = saved) }
    }

    private fun invalidate(message: String = "来源已变化或断线，请重新预览"): Unit {
        preview?.cancel()
        linking?.cancel()
        update { hide().copy(error = message, busy = work?.isActive == true) }
    }

    /** 所有持久化都必须在同一登录内完成。 */
    fun dispatch(intent: TravelIntent): Unit {
        if (!active()) return
        val current = state()
        if (intent == TravelIntent.Close) return invalidate("")
        if (current.busy || (!current.ready && intent != TravelIntent.Reload)) return
        if (intent is TravelIntent.Estimate) return estimate(intent)
        if (intent is TravelIntent.Browse) return browse(intent)
        if (intent is TravelIntent.Link && (intent.choice !in current.choices || current.preview != intent.row.id)) return
        update { copy(busy = true, problem = "", error = "") }
        val sid = session
        work = task {
            try {
                val next = sync.editTravel(member.key, sid) { old ->
                    // 配对锁可能等待其他写入，拿到锁后再次核对同一份预览。
                    ensureActive()
                    if (intent is TravelIntent.Link) require(state().choices === current.choices &&
                        state().preview == intent.row.id)
                    travelChange(old, intent)
                }
                ensureActive()
                if (!active() || sid != session) return@task
                val changed = intent != TravelIntent.Reload
                update { TravelState(true, next, saved = if (changed) saved + 1 else saved) }
                if (changed) notice("旅行已保存到本机")
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) {
                update { copy(busy = false, problem = if (ready) "未保存，请核对后重试" else "本机读取失败，请重试") }
            }
        }
        linking = work.takeIf { intent is TravelIntent.Link }
    }

    /** 授权只用于当前相邻两站。API 不接受标题、会话、其他地点或预算。 */
    private fun estimate(action: TravelIntent.Estimate): Unit {
        if (DriveService.configured == DriveService.Offline) return invalidate("联网估时已关闭，可手填分钟")
        val rows = state().rows
        if (rows.getOrNull(rows.indexOf(action.to) - 1) != action.from) return
        val a = action.from.point ?: return
        val b = action.to.point ?: return
        update { hide().copy(busy = true) }
        preview = task {
            try {
                require(api.sessions.first()?.sessionId == session && active())
                val minutes = api.driveMinutes(a, b, DriveService.configured)
                ensureActive()
                if (!active()) return@task
                val value = TravelEstimate(action.from.id, action.to.id, requireNotNull(minutes))
                update { copy(estimate = value, busy = false) }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { update { copy(busy = false, error = "未能估时，可手填分钟或稍后重新授权") } }
        }
    }

    /** 只读取本人选中的一类来源。网络不可用时隐藏受限内容，保留解绑操作。 */
    private fun browse(action: TravelIntent.Browse): Unit {
        if (action.row !in state().rows) return
        if (action.source != TravelSource.Budget && !connected) return invalidate("连接恢复后可预览，仍可手动解绑")
        val sid = session
        update { hide().copy(busy = true, source = action.source) }
        preview = task {
            try {
                require(api.sessions.first()?.sessionId == sid && active())
                val list = withContext(io) { choices(action, sid) }
                ensureActive()
                val valid = list.mapTo(hashSetOf()) { it.ref }
                var pruned = false
                val rows = sync.editTravel(member.key, sid) { old ->
                    require(action.row in old)
                    // 相册、流水列表覆盖整个配对。预算只查询当前站的发薪期。
                    old.map { row ->
                        if (action.source == TravelSource.Budget && row != action.row) row
                        else row.prune(action.source, valid)
                    }.also { pruned = it != old }
                }
                ensureActive()
                if (!active() || sid != session) return@task
                if (pruned) notice("已清除失效关联")
                update { copy(rows = rows, busy = false, preview = action.row.id, choices = list) }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { update { hide().copy(busy = false, error = "来源暂不可用，可重新预览或解绑") } }
        }
    }

    private suspend fun choices(action: TravelIntent.Browse, sid: String): List<TravelChoice> = when (action.source) {
        TravelSource.Budget -> requireNotNull(action.budgets)(sync.archive().read(member.key, "budgets"),
            action.row.localStart.toLocalDate())
        TravelSource.Album -> api.travelAlbums(sid).map {
            require(it.coupleId == member.pair.id)
            TravelChoice(TravelRef(TravelSource.Album, it.id), "${it.name} · ${it.photoCount} 张 · 双方可见")
        }
        TravelSource.Bill -> {
            val accounts = api.travelAccounts(sid).associateBy { it.id }
            api.travelBills(sid).sortedByDescending { it.occurredAt }.map {
                val account = requireNotNull(accounts[it.accountId])
                require(it.coupleId == member.pair.id && account.coupleId == member.pair.id)
                val type = when (it.txType) {
                    "income" -> "收入"
                    "expense" -> "支出"
                    "transfer" -> "转账"
                    else -> "流水"
                }
                TravelChoice(TravelRef(TravelSource.Bill, it.id),
                    "${it.occurredAt.ledgerTime()} · ${account.name} · $type ${formatMoneyCents(it.amountCents)} ${account.currency} · ${it.category} · 双方可见")
            }
        }
    }
}
