package com.anki.loomi.finance

import com.anki.loomi.model.*
import com.anki.loomi.network.Api
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.withContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import java.time.YearMonth
import java.time.Clock

/** 弹层输入。界面不直接构造请求或持有令牌。 */
internal sealed interface AnalysisIntent {
    data class Open(val member: Membership, val ledger: State) : AnalysisIntent
    data object Close : AnalysisIntent
    data object Refresh : AnalysisIntent
    data class Scope(val value: BillScope) : AnalysisIntent
    data class Month(val value: YearMonth) : AnalysisIntent
    data class Toggle(val id: String) : AnalysisIntent
    data class Read(val id: String) : AnalysisIntent
    data class Ask(val text: String) : AnalysisIntent
    data class Delete(val questionId: String = "") : AnalysisIntent
    data object Combine : AnalysisIntent
    data object Details : AnalysisIntent
    data object Preview : AnalysisIntent
    data object Share : AnalysisIntent
    data object Confirm : AnalysisIntent
    data object Cancel : AnalysisIntent
    data class CancelTask(val id: String) : AnalysisIntent
    data class Acknowledge(val id: String) : AnalysisIntent
    data class Retry(val id: String) : AnalysisIntent
}

/** 分析弹层独享请求与预览。会话变化和弹层关闭都会取消在途网络调用。 */
internal class AnalysisModel(private val api: Api, private val worker: CoroutineDispatcher,
    private val budget: BudgetStore, private val clock: () -> Clock) : ScreenModel<AnalysisState?, AnalysisIntent>(null) {
    private var identity: Job? = null
    private var request: Job? = null
    private var session: String? = null

    /** 仅在当前配对下读取预算和补差，不把本机字段写入请求对象。 */
    suspend fun local(member: Membership, ledger: State, selected: Set<String>): LocalAnalysis =
        withContext(worker) {
            val key = member.key
            if (session == null || !member.writable || key != ledger.ledgerKey || !budget.owns(key)) return@withContext LocalAnalysis()
            try {
                val rows = adjustedLedger(ledger.transactions, budget.corrections(key))
                val book = budget.read(key)?.let { codec.decodeFromString<BudgetBook>(it) } ?: BudgetBook()
                val timer = clock()
                val reports = localReviews(member, ledger.copy(transactions = rows), book, selected, timer.instant(), timer.zone)
                if (budget.owns(key)) LocalAnalysis(reports, cached = !ledger.loaded) else LocalAnalysis()
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (_: Exception) {
                LocalAnalysis(error = true)
            }
        }

    /** 在弹层协程的子作用域内计算中位数，不阻塞主线程。 */
    suspend fun liveBills(snapshot: AnalysisState, rows: List<Transaction>): List<LiveBill> =
        withContext(worker) { snapshot.live(rows) }

    /** 只处理当前可见、非提交中的交互。关闭始终可以取消。 */
    override fun accept(intent: AnalysisIntent): Unit {
        val s = state.value
        if (intent is AnalysisIntent.Open) {
            stop()
            val initial = AnalysisState.open(intent.member, intent.ledger, clock())
            identity = perform {
                api.sessions.map { it?.takeIf { user -> user.user.id == intent.member.uid }?.sessionId }
                    .distinctUntilChanged().collect { id ->
                        request?.cancel()
                        session = id
                        reduce { initial.copy(localAllowed = id != null) }
                        if (id != null) submit(null)
                        else reduce { initial.copy(notice = "登录状态已变化，请重新进入账本") }
                    }
            }
            return
        }
        if (intent == AnalysisIntent.Close) return stop()
        if (s == null) return
        if (intent is AnalysisIntent.CancelTask) {
            if (s.busy && intent.id != s.confirming) return
            if (s.data.tasks.none { it.pending && it.requestId == intent.id }) return
            request?.cancel()
            submit(BillRequest(BillAction.Cancel, requestId = intent.id))
            return
        }
        if (s.busy) return
        when (intent) {
            is AnalysisIntent.Open, AnalysisIntent.Close, is AnalysisIntent.CancelTask -> return
            is AnalysisIntent.Acknowledge -> if (s.data.tasks.any { !it.pending && it.requestId == intent.id }) {
                submit(BillRequest(BillAction.Ack, requestId = intent.id))
            }
            is AnalysisIntent.Retry -> s.data.tasks.find { it.requestId == intent.id }?.let { reduce { s.retry(it) } }
            AnalysisIntent.Refresh -> submit(null)
            is AnalysisIntent.Scope -> reduce { s.choose(intent.value) }
            is AnalysisIntent.Month -> if (intent.value.year >= 1 && intent.value <= s.lastSelectable) {
                reduce { s.reset().copy(month = intent.value, retryId = "") }
            }
            is AnalysisIntent.Toggle -> {
                val ids = if (intent.id in s.selected) s.selected - intent.id else s.selected + intent.id
                reduce { s.reset().copy(selected = ids, retryId = "") }
            }
            is AnalysisIntent.Read -> reduce { s.read(intent.id) }
            is AnalysisIntent.Ask -> reduce { s.copy(question = intent.text, notice = "") }
            is AnalysisIntent.Delete -> reduce { s.reset().copy(deletion = s.delete(intent.questionId)) }
            AnalysisIntent.Combine -> reduce { s.reset().copy(combined = !s.combined, question = "") }
            AnalysisIntent.Details -> reduce { s.reset().copy(details = !s.details) }
            AnalysisIntent.Preview -> s.preview()?.let { submit(it) }
            AnalysisIntent.Share -> reduce { s.reset().copy(sharing = s.share()) }
            AnalysisIntent.Confirm -> (s.sharing?.takeIf { it == s.share() } ?: s.deletion ?: s.confirm())?.let { submit(it) }
            AnalysisIntent.Cancel -> reduce { s.reset() }
        }
    }

    /** 持有的私密状态不跨宿主复用。 */
    private fun stop() {
        identity?.cancel()
        request?.cancel()
        session = null
        reduce { null }
    }

    /** 可见时恢复未读任务；交互请求持有优先权，网络恢复仅查询状态。 */
    fun watch(): Job = launch {
        state.map { s ->
            val id = session
            if (s == null || s.busy || id == null || s.pending != null || s.deletion != null || s.sharing != null) null
            else AiRecovery(id, s.data.tasks, s.reload, s.report?.id.orEmpty())
        }.watchAiTasks(api.online, { id, task ->
            val command = task?.let {
                BillRequest(if (it.pending) BillAction.Status else BillAction.Ack, requestId = it.requestId)
            }
            val result = api.billAnalysis(id, command)
            currentCoroutineContext().ensureActive()
            if (session != id) return@watchAiTasks
            reduce {
                if (this == null || busy || pending != null || deletion != null || sharing != null) this
                else if (command?.action == BillAction.Ack && data.testing == result.testing) {
                    copy(data = data.copy(tasks = data.tasks.filterNot { it.requestId == command.requestId }))
                } else receive(result, command)
            }
        }, {
            reduce { this?.read("")?.copy(localAllowed = false, data = BillSnapshot(), ready = false, reload = false,
                retryId = "", notice = "登录状态或访问权限已变化，请重新进入账本") }
        })
    }

    /** 每次只在点击后提交一次，未知结果提示先刷新，绝不自动重发确认。 */
    private fun submit(command: BillRequest?) {
        val id = session ?: return
        val before = state.value ?: return
        val sending = before.sending(command)
        reduce { sending }
        request = launch {
            try {
                val result = api.billAnalysis(id, command)
                ensureActive()
                reduce { sending.receive(result, command).copy(localAllowed = true) }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (failure: RequestFailure) {
                ensureActive()
                val unsupported = failure.status == 404 && command == null
                val safe = if (failure.status == 401 || failure.status == 403 || unsupported) {
                    before.read("").copy(localAllowed = unsupported, data = BillSnapshot(), ready = false, retryId = "", reload = false)
                } else if (failure.status in 400..499) before.reset()
                else sending.reset().copy(reload = command == null)
                val notice = if (unsupported)
                    "服务尚不支持私密月报，可查看本机分析" else failure.reason
                reduce { safe.copy(notice = notice) }
            } catch (failure: Exception) {
                ensureActive()
                LoomiLogger.warn(failure)
                reduce { sending.reset().copy(reload = command == null, notice = "未收到完整结果，请先刷新报告。") }
            }
        }
    }
}
