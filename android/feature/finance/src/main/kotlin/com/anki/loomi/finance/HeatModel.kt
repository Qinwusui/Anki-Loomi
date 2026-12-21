package com.anki.loomi.finance

import androidx.compose.runtime.Immutable
import com.anki.loomi.model.*
import java.time.Clock
import java.time.LocalDate
import java.time.YearMonth
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.withContext

/** 区分覆盖、撤下及只清除本机草稿，三个动作都需显式确认。 */
internal enum class PlaceMode { Edit, Remove, Discard }

@Immutable
internal data class PlaceEditor(val row: HeatRow, val draft: PlaceDraft, val mode: PlaceMode = PlaceMode.Edit)

@Immutable
internal data class HeatState(
    val key: String = "", val month: YearMonth? = null, val charts: Map<String, HeatChart> = emptyMap(),
    val unit: String = "", val day: Int? = null, val wallet: PlaceWallet? = null, val editor: PlaceEditor? = null,
    val busy: Boolean = false, val locating: Boolean = false, val error: String = "",
) {
    val chart: HeatChart? get() = charts[unit]
}

/** 打开、预览、授权和提交独立派发。 */
internal sealed interface HeatIntent {
    data class Open(val member: Membership, val ledger: State) : HeatIntent
    data class Visible(val active: Boolean) : HeatIntent
    data class Currency(val unit: String) : HeatIntent
    data class Day(val number: Int?) : HeatIntent
    data class Edit(val id: String) : HeatIntent
    data class Label(val text: String) : HeatIntent
    data class Locate(val id: String) : HeatIntent
    data class Mode(val mode: PlaceMode) : HeatIntent
    data object Denied : HeatIntent
    data object Save : HeatIntent
    data object Back : HeatIntent
    data object Refresh : HeatIntent
    data object Close : HeatIntent
}

/** 统计先于网络展示。切换账本或退出取消本页任务，暂停即取消定位。 */
internal class HeatModel(private val places: PlaceRepository, private val budget: BudgetStore,
    private val worker: CoroutineDispatcher, private val clock: Clock) : ScreenModel<HeatState, HeatIntent>(HeatState()) {
    private var source: HeatIntent.Open? = null
    private var job: Job? = null
    private var sampling: Job? = null
    private var visible = false
    private var submitting = false
    private var deferred: HeatIntent.Open? = null

    /** 只在刷新期间暂存未提交的输入。不能复用旧行、旧版本或之前的确认动作。 */
    private data class Editing(val owner: CycleOwner, val id: String, val draft: PlaceDraft,
        val unit: String, val error: String)
    private var editing: Editing? = null
    private var returned = emptyMap<String, Long>()

    override fun accept(intent: HeatIntent): Unit {
        val current = state.value
        val editor = current.editor
        when (intent) {
            HeatIntent.Close -> {
                job?.cancel()
                sampling?.cancel()
                source = null
                editing = null
                deferred = null
                submitting = false
                visible = false
                returned = emptyMap()
                reduce { HeatState() }
            }
            is HeatIntent.Open -> {
                // 本人的失效广播可能早于 POST 回执。只合并同一身份的刷新，换配对仍立即清空。
                if (submitting && intent.member.writable && intent.member.key == current.key &&
                    intent.ledger.ledgerKey == current.key) deferred = intent
                else {
                    deferred = null
                    submitting = false
                    open(intent)
                }
            }
            is HeatIntent.Visible -> {
                visible = intent.active
                if (!visible) cancelSample()
            }
            HeatIntent.Refresh -> if (!current.busy) {
                if (editor != null && current.wallet != null) refreshPreview(editor, current.wallet)
                else source?.let { open(it) }
            }
            HeatIntent.Back -> {
                editing = null
                cancelSample()
                reduce { copy(editor = null, error = "") }
            }
            is HeatIntent.Currency -> if (intent.unit in current.charts && editor == null)
                reduce { copy(unit = intent.unit, day = null) }
            is HeatIntent.Day -> if (editor == null) reduce { copy(day = intent.number) }
            is HeatIntent.Edit -> {
                val wallet = current.wallet ?: return
                if (!wallet.editable(intent.id) || current.busy) return
                val row = current.chart?.rows?.singleOrNull { it.id == intent.id } ?: return
                val draft = wallet.pending[row.id] ?: PlaceDraft("")
                reduce { copy(editor = PlaceEditor(row, draft), error = "") }
            }
            is HeatIntent.Mode -> if (editor != null && !current.busy) {
                cancelSample()
                reduce { copy(editor = editor.copy(mode = intent.mode), error = "") }
            }
            is HeatIntent.Label -> if (editor != null && !current.busy && intent.text.length <= 48) {
                cancelSample()
                reduce { copy(editor = editor.copy(draft = PlaceDraft(intent.text)), error = "") }
            }
            is HeatIntent.Locate -> if (visible && editor?.row?.id == intent.id && !current.busy && !current.locating)
                locate(editor, current.wallet ?: return)
            HeatIntent.Denied -> if (editor != null) reduce { copy(error = "没有位置权限，可以手选或填写地点") }
            HeatIntent.Save -> if (editor != null && !current.busy && !current.locating)
                save(editor, current.wallet ?: return)
        }
    }

    private fun cancelSample(): Unit {
        sampling?.cancel()
        reduce { copy(locating = false) }
    }

    private fun locate(editor: PlaceEditor, wallet: PlaceWallet): Unit {
        reduce { copy(locating = true, error = "") }
        sampling = perform {
            val place = try {
                withContext(worker) { places.sample(wallet, editor.row.id) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) { null }
            if (!visible || state.value.editor !== editor) return@perform
            if (place == null) reduce { copy(locating = false, error = "暂未取得位置，请重试或手填") }
            else reduce { copy(locating = false, editor = editor.copy(draft = place)) }
        }
    }

    /** 缓存快照和完整刷新可能连续到达。重载时隐藏旧预览，核实会话和原单后才恢复输入。 */
    private fun open(input: HeatIntent.Open): Unit {
        job?.cancel()
        cancelSample()
        if (!input.member.writable || input.member.key != input.ledger.ledgerKey) return accept(HeatIntent.Close)
        source = input
        val old = state.value
        val key = input.member.key
        val month = input.ledger.month
        val editor = old.editor
        if (editor != null && old.wallet != null) {
            editing = Editing(old.wallet.owner, editor.row.id, editor.draft, old.unit, old.error)
        }
        if (editing?.owner?.member?.key != key || old.month != month) editing = null
        reduce { HeatState(key, month, busy = true) }
        job = perform {
            try {
                val (ledger, refunds) = withContext(worker) {
                    require(budget.owns(key))
                    val rows = adjustedLedger(input.ledger.transactions, budget.corrections(key))
                    val rules = budget.read(key)?.let { codec.decodeFromString<BudgetBook>(it) } ?: BudgetBook()
                    val report = BudgetLedger(input.member, input.ledger.accounts, rows, clock.zone)
                        .evaluate(rules, LocalDate.now(clock))
                    input.ledger.copy(transactions = rows) to report.returned
                }
                returned = refunds
                val charts = withContext(worker) { heatCharts(input.member, ledger, refunds, emptyMap(), clock.zone) }
                val preferred = (editing?.unit ?: old.unit).takeIf { old.key == key && it in charts }
                    ?: charts.keys.firstOrNull().orEmpty()
                reduce { copy(charts = charts, unit = preferred) }
                val wallet = withContext(worker) { places.load(input.member, ledger) }
                display(wallet, restore = true)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (e is RequestFailure && e.status in listOf(401, 403)) editing = null
                reduce { copy(busy = false, error = if (charts.isEmpty()) "暂时无法计算，请重试" else "地点暂不可用，请刷新") }
            }
        }
    }

    private suspend fun display(wallet: PlaceWallet, restore: Boolean = false): Unit {
        val charts = withContext(worker) {
            heatCharts(wallet.owner.member, wallet.ledger, returned, wallet.labels, clock.zone)
        }
        val input = editing?.takeIf { restore && it.owner.session == wallet.owner.session &&
            it.owner.member.key == wallet.owner.member.key }
        // 缓存或断网时保留输入但不允许确认。完整账本中原单消失、归属改变时立即放弃。
        val row = input?.let { draft -> charts[draft.unit]?.rows?.singleOrNull { it.id == draft.id } }
        editing = input?.takeIf { !wallet.ledger.loaded || (wallet.offline && row != null) }
        val preview = if (input != null && row != null && wallet.editable(input.id)) PlaceEditor(row, input.draft) else null
        reduce { copy(charts = charts, wallet = wallet, editor = preview, busy = false,
            day = preview?.row?.day ?: day, unit = input?.unit?.takeIf { preview != null } ?: unit,
            error = if (preview != null || editing != null) input?.error.orEmpty() else "") }
    }

    /** 冲突后只替换线上版本和标签，保留本人输入，等待再次明确确认。 */
    private fun refreshPreview(editor: PlaceEditor, previous: PlaceWallet): Unit {
        cancelSample()
        reduce { copy(busy = true, error = "") }
        job = perform {
            try {
                val wallet = withContext(worker) { places.load(previous.owner.member, previous.ledger) }
                if (wallet.owner.session != previous.owner.session) return@perform accept(HeatIntent.Close)
                require(wallet.editable(editor.row.id) && (wallet.remote != null || previous.remote == null))
                display(wallet)
                val row = state.value.chart?.rows?.singleOrNull { it.id == editor.row.id } ?: return@perform
                if (editor.mode == PlaceMode.Edit) reduce { copy(editor = editor.copy(row = row)) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (e is RequestFailure && e.status in listOf(401, 403)) return@perform accept(HeatIntent.Close)
                reduce { copy(busy = false, error = "刷新失败，请检查网络后重试") }
            }
        }
    }

    private fun save(editor: PlaceEditor, wallet: PlaceWallet): Unit {
        val id = editor.row.id
        submitting = true
        reduce { copy(busy = true, error = "") }
        job = perform {
            try {
                val updated = withContext(worker) {
                    when (editor.mode) {
                        PlaceMode.Discard -> places.discard(wallet, id)
                        PlaceMode.Remove -> places.submit(wallet, id, null)
                        PlaceMode.Edit -> places.submit(wallet, id, editor.draft.copy(label = editor.draft.label.trim()))
                    }
                }
                display(updated)
                emit(if (updated.remote == null) "已更新本机地点" else "地点已更新")
            } catch (e: CancellationException) {
                throw e
            } catch (_: SecurityException) {
                reduce { copy(busy = false, error = "位置权限已关闭，可重新定位或手填") }
            } catch (e: Exception) {
                if (e is RequestFailure && e.status in listOf(401, 403)) {
                    accept(HeatIntent.Close)
                    return@perform
                }
                reduce { copy(busy = false, error = "未能确认结果，请刷新地点后核对再提交") }
            }
            submitting = false
            val pending = deferred
            deferred = null
            if (pending != null) open(pending)
        }
    }
}
