package com.anki.loomi.decision

import com.anki.loomi.model.*
import com.anki.loomi.network.Api
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Job
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.launch
import org.koin.core.module.Module
import org.koin.core.module.dsl.viewModel
import org.koin.dsl.module

/** The dashboard owns one instance per active session and pair. */
class DecisionBindings : KoinModuleProvider {
    override val bindings: Module = module { viewModel { DecisionModel(get()) } }
}

internal enum class Page(val title: String) {
    Closed(""), Demo("今晚吃什么 · 模拟试算"), Topics("想一起决定什么？"), Create("发起共同决定"), Replace("替换当前邀请？"),
    Current("一起决定"), History("决策历史"), Detail("共同决定"), Privacy("AI 与隐私"),
    Revise("重新填写偏好？")
}

internal data class Topic(val name: String, val title: String, val options: List<String>)
internal val topics = listOf(
    Topic("吃什么", "今晚吃什么？", listOf("椰子鸡","烤肉","日料","火锅")),
    Topic("去哪里", "周末去哪里？", listOf("逛美术馆","湖边散步","去露营")),
    Topic("看什么", "今晚看什么电影？", listOf("喜剧片","悬疑片","科幻片")),
    Topic("买什么", "给家里添点什么？", listOf("咖啡机","落地灯","投影仪")),
    Topic("玩什么", "今晚一起玩什么？", listOf("双人游戏","拼图","桌游")),
    Topic("自定义", "", listOf("","")),
)
internal data class Screen(
    val snap: DecisionSnapshot = DecisionSnapshot(),
    val page: Page = Page.Closed, val record: DecisionRound? = null,
    val topic: Topic = topics.last(), val vote: DecisionVote = DecisionVote(),
    val ready: Boolean = false, val busy: Boolean = false, val error: String = "",
) {
    val current get() = snap.current
}

internal sealed interface Event {
    data class Start(val session: String, val cid: String) : Event
    data object Stop : Event
    data object Refresh : Event
    data class Show(val page: Page, val record: DecisionRound? = null) : Event
    data class Edit(val topic: Topic) : Event
    data class Fill(val vote: DecisionVote) : Event
    data class Send(val action: String, val index: Int = -1) : Event
}

/** Pure transition for a response or invalidation. Do not discard a form on a partner's submission. */
internal fun Screen.receive(data: DecisionSnapshot, action: String?): Screen {
    val next = data.current
    val changed = next?.id != current?.id
    val submitted = next?.mine
    val form = when {
        submitted != null -> submitted
        next == null || next.done -> DecisionVote()
        changed -> DecisionVote(List(next.options.size) { 1 })
        action == "revise" -> vote.copy(consent = false)
        else -> vote
    }
    val route = when {
        action == "create" || action == "revise" -> Page.Current
        changed && page in listOf(Page.Current, Page.Revise, Page.Replace) -> Page.Closed
        else -> page
    }
    return copy(snap = data, page = route, ready = true, busy = false,
        vote = form.copy(consent = form.consent && data.available), error = "")
}

/** All network work and invalidations run under a cancellable foreground job. */
internal class DecisionModel(private val api: Api) : ScreenModel<Screen,Event>(Screen()) {
    private var host: Job? = null
    private var job: Job? = null
    private var pending = false
    private var identity: Event.Start? = null

    override fun accept(intent: Event) {
        when (intent) {
            is Event.Start -> {
                if (host?.isActive == true && identity == intent) return
                stop()
                identity = intent
                host = launch {
                    launch { api.events.filter { it.couple_id == intent.cid && it.type == "decision.changed" }
                        .collect { request(null) } }
                    api.online.collect { if (it || !state.value.ready) request(null) }
                }
            }
            Event.Stop -> stop()
            Event.Refresh -> request(null)
            is Event.Show -> reduce { copy(page = intent.page, record = intent.record) }
            is Event.Edit -> reduce { copy(page = Page.Create, topic = intent.topic) }
            is Event.Fill -> reduce { copy(vote = intent.vote) }
            is Event.Send -> {
                val s = state.value
                if (!s.ready || s.busy) return
                if (intent.action == "create") {
                    val names = s.topic.options.map(String::trim)
                    if (s.topic.title.isBlank() || names.any(String::isBlank) || names.distinct().size != names.size) {
                        emit("请填写问题和至少两个不同的选项")
                        return
                    }
                    if (s.current?.done == false && s.page != Page.Replace) {
                        reduce { copy(page = Page.Replace) }
                        return
                    }
                }
                request(intent)
            }
        }
    }

    private fun stop() {
        host?.cancel()
        job?.cancel()
        job = null
        pending = false
        identity = null
        reduce { Screen() }
    }

    private fun request(send: Event.Send?) {
        val target = identity ?: return
        if (job?.isActive == true) {
            if (send == null) pending = true else emit("正在同步，请稍后重试")
            return
        }
        val s = state.value
        val r = s.current
        if (send != null) reduce { copy(busy = true) }
        job = launch {
            try {
                val result = if (send == null) api.decisions(target.cid, target.session)
                else api.decide(DecisionRequest(target.cid, send.action, r?.id.orEmpty(), r?.version ?: 0,
                    title = if (send.action == "create") s.topic.title.trim() else "",
                    options = if (send.action == "create") s.topic.options.map(String::trim) else emptyList(),
                    vote = if (send.action == "submit") s.vote else DecisionVote(),
                    index = if (send.action == "choose") send.index else r?.choice ?: -1), target.session)
                reduce { receive(result, send?.action) }
                when (send?.action) {
                    "create" -> emit("邀请已发到聊天")
                    "share" -> emit("共同决定已发到聊天")
                    "remind" -> emit("已提醒对方")
                }
            } catch (cancel: CancellationException) {
                throw cancel
            } catch (error: Exception) {
                val code = (error as? RequestFailure)?.status
                val message = when (code) {
                    409 -> "决定已更新，请核对后再操作"
                    400 -> "请检查问题、选项和偏好"
                    403 -> "当前关系暂不可用"
                    404 -> "服务端暂不支持一起决定"
                    else -> "同步失败，请联网重试"
                }
                if (code == 409 && send != null) pending = true
                if (send != null) emit(message)
                reduce { if (code == 403) Screen(error = message) else copy(busy = false, error = message) }
            } finally {
                if (identity === target) {
                    job = null
                    if (pending) { pending = false; request(null) }
                }
            }
        }
    }
}
