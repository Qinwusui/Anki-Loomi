package com.anki.loomi.finance

import com.anki.loomi.model.*
import com.anki.loomi.network.Api
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.withContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import java.time.YearMonth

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
    data object Confirm : AnalysisIntent
    data object Cancel : AnalysisIntent
}

/** 分析弹层独享请求与授权。会话变化和弹层关闭都会取消在途网络调用。 */
internal class AnalysisModel(private val api: Api, private val worker: CoroutineDispatcher) : ScreenModel<AnalysisState?, AnalysisIntent>(null) {
    private var identity: Job? = null
    private var request: Job? = null
    private var session: String? = null

    /** 在弹层协程的子作用域内计算中位数，不阻塞主线程。 */
    suspend fun liveBills(snapshot: AnalysisState, rows: List<Transaction>): List<LiveBill> =
        withContext(worker) { snapshot.live(rows) }

    /** 只处理当前可见、非提交中的交互。关闭始终可以取消。 */
    override fun accept(intent: AnalysisIntent): Unit {
        val s = state.value
        if (intent is AnalysisIntent.Open) {
            stop()
            val initial = AnalysisState.open(intent.member, intent.ledger, YearMonth.now(billZone))
            identity = perform {
                api.sessions.map { it?.takeIf { user -> user.user.id == intent.member.uid }?.sessionId }
                    .distinctUntilChanged().collect { id ->
                        request?.cancel()
                        session = id
                        reduce { initial }
                        if (id != null) submit(null)
                        else reduce { initial.copy(notice = "登录状态已变化，请重新进入账本") }
                    }
            }
            return
        }
        if (intent == AnalysisIntent.Close) return stop()
        if (s == null || s.busy) return
        when (intent) {
            is AnalysisIntent.Open, AnalysisIntent.Close -> return
            AnalysisIntent.Refresh -> submit(null)
            is AnalysisIntent.Scope -> reduce { s.choose(intent.value) }
            is AnalysisIntent.Month -> reduce { s.reset().copy(month = intent.value) }
            is AnalysisIntent.Toggle -> {
                val ids = if (intent.id in s.selected) s.selected - intent.id else s.selected + intent.id
                reduce { s.reset().copy(selected = ids) }
            }
            is AnalysisIntent.Read -> reduce { s.read(intent.id) }
            is AnalysisIntent.Ask -> reduce { s.copy(question = intent.text, notice = "") }
            is AnalysisIntent.Delete -> reduce { s.reset().copy(deletion = s.delete(intent.questionId)) }
            AnalysisIntent.Combine -> reduce { s.reset().copy(combined = !s.combined, question = "") }
            AnalysisIntent.Details -> reduce { s.reset().copy(details = !s.details) }
            AnalysisIntent.Preview -> s.preview()?.let { submit(it) }
            AnalysisIntent.Confirm -> (s.deletion ?: s.confirm())?.let { submit(it) }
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

    /** 每次只在点击后提交一次，未知结果提示先刷新，绝不自动重发确认。 */
    private fun submit(command: BillRequest?) {
        val id = session ?: return
        val before = state.value ?: return
        reduce { before.copy(busy = true, notice = "") }
        request = launch {
            try {
                val result = api.billAnalysis(id, command)
                ensureActive()
                reduce { before.receive(result, command) }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (failure: RequestFailure) {
                ensureActive()
                val unsupported = failure.status == 404 && command == null
                val safe = if (failure.status == 401 || failure.status == 403 || unsupported) {
                    before.read("").copy(data = BillSnapshot(), ready = false)
                } else before.reset()
                val notice = if (unsupported)
                    "服务器暂未提供账单分析，请稍后刷新" else failure.reason
                reduce { safe.copy(notice = notice) }
            } catch (failure: Exception) {
                ensureActive()
                LoomiLogger.warn(failure)
                reduce { before.reset().copy(notice = "未收到完整结果，请先刷新报告和额度后再试。") }
            }
        }
    }
}
