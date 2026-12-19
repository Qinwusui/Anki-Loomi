package com.anki.loomi

import androidx.compose.runtime.Immutable
import com.anki.loomi.model.*
import com.anki.loomi.network.Api
import com.anki.loomi.sync.Sync
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

/** 页面仅持有一页正文。草稿按编辑模式分开，切换时不会误发另一种内容。 */
@Immutable
internal data class DeskView(
    val ready: Boolean = false,
    val busy: Boolean = false,
    val mode: DeskMode = DeskMode.Text,
    val draft: DeskDraft = DeskDraft(),
    val settings: DeskSettings = DeskSettings(),
    val rows: List<DeskNote> = emptyList(),
    val more: Boolean = false,
    val older: Boolean = false,
    val status: String = "正在核对配对",
    val result: String = "",
)

internal sealed interface DeskAction {
    data class Mode(val mode: DeskMode) : DeskAction
    data class Edit(val value: DeskDraft) : DeskAction
    data class Settings(val value: DeskSettings) : DeskAction
    data class Change(val id: String, val op: DeskOp) : DeskAction
    data object Save : DeskAction
    data object Send : DeskAction
    data object Older : DeskAction
    data object Newest : DeskAction
    data object Pin : DeskAction
}

/** 绑定弹层的结构化作用域。状态、网络请求和草稿不会跨页面或会话复用。 */
internal class DeskController(
    private val scope: CoroutineScope,
    private val sync: Sync,
    private val api: Api,
    private val who: Membership,
    private val session: String,
    private val mode: DeskMode?,
    private val pin: () -> String,
) {
    private val current = MutableStateFlow(DeskView(mode = mode ?: DeskMode.Text))
    val state: StateFlow<DeskView> = current.asStateFlow()
    private var text = DeskDraft()
    private var drawing = DeskDraft()
    private val cursor = MutableStateFlow(0L)

    /** 冷启动未获授权时绝不按上次的 owner 读取本机缓存。已保存的草稿仍保留在加密分区。 */
    private fun hide(): Unit {
        text = DeskDraft()
        drawing = DeskDraft()
        current.value = DeskView(status = "请联网核实登录和配对，再打开传情恢复本机草稿")
    }

    private suspend fun restore(): Boolean {
        if (!sync.deskAllowed(who, session)) {
            hide()
            return false
        }
        try {
            val local = sync.deskLocal(who, session)
            if (local.draft.ink.isNotEmpty()) drawing = local.draft else text = local.draft
            val initial = mode ?: if (drawing.valid) DeskMode.Ink else DeskMode.Text
            current.value = DeskView(ready = true, settings = local.settings, mode = initial, draft = draft(initial))
            return true
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) {
            hide()
            return false
        }
    }

    /** 登录、断网和撤回使在途分页失效，先清空 UI 再发起新查询。 */
    suspend fun observe(): Unit {
        if (!restore()) return
        combine(api.cardOnline, sync.deskChanges, cursor) { connected, version, before ->
            Triple(connected, version, before)
        }.collectLatest { (online, version, before) ->
            if (!sync.deskAllowed(who, session)) {
                hide()
                return@collectLatest
            }
            if (!current.value.ready && !restore()) return@collectLatest
            current.update { it.copy(rows = emptyList(), more = false, older = before > 0,
                status = if (online) "正在同步" else "仅本机 · 联网后可发送") }
            if (!online) return@collectLatest
            try {
                val result = request(DeskRequest(who.pair.id, DeskOp.List, before = before))
                if (version == sync.deskChanges.value && cursor.value == before) current.update {
                    it.copy(rows = result.rows, more = result.more, status = "已同步 · 仅你们两人可见")
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) { current.update { it.copy(status = failure(e)) } }
        }
    }

    private fun draft(mode: DeskMode): DeskDraft = when (mode) {
        DeskMode.Text -> text
        DeskMode.Ink -> drawing
        DeskMode.Nudge -> DeskDraft()
    }

    /** 正文变化时更新请求编号；网络失败时原样保留以便安全重试。 */
    private fun edit(value: DeskDraft): Unit {
        val next = if (value == DeskDraft()) value else value.copy(id = messageKey())
        when (current.value.mode) {
            DeskMode.Text -> text = next
            DeskMode.Ink -> drawing = next
            DeskMode.Nudge -> return
        }
        current.update { it.copy(draft = next, result = "") }
    }

    private fun failure(e: Exception): String = when {
        e is RequestFailure && e.status == 404 -> "服务暂不支持或便签已撤回，可保存本机草稿"
        e is RequestFailure && e.status in setOf(401, 403, 409) -> "登录、配对或便签已变化，请刷新"
        else -> "未能确认结果，请联网刷新后重试"
    }

    /** 发送、撤回或查询本人已送达的便签均可完成确认，保留编辑后已有新编号的输入。 */
    private suspend fun request(q: DeskRequest): DeskPage {
        val result = sync.deskRequest(who, session, q)
        val confirmed = when (q.action) {
            DeskOp.Send, DeskOp.Withdraw -> setOf(q.id)
            DeskOp.List -> result.rows.filter { it.sender == who.uid }.map { it.id }.toSet()
            DeskOp.Nudge, DeskOp.Remove, DeskOp.Rotate -> emptySet()
        }
        if (confirmed.isNotEmpty()) {
            if (text.id in confirmed) text = DeskDraft()
            if (drawing.id in confirmed) drawing = DeskDraft()
            current.update { view ->
                val rows = if (q.action == DeskOp.Withdraw) view.rows.filterNot { it.id == q.id } else view.rows
                view.copy(draft = draft(view.mode), rows = rows)
            }
            sync.deskLocal(who, session) { if (it.draft.id in confirmed) it.copy(draft = DeskDraft()) else it }
        }
        return result
    }

    /** 先持久化请求编号。超时、页面关闭或重启均不代发，用户确认重试时复用同一个编号。 */
    private suspend fun nudge(): String {
        val id = sync.deskLocal(who, session) {
            if (it.pendingNudge.isBlank()) it.copy(pendingNudge = messageKey()) else it
        }.pendingNudge
        val result = try {
            request(DeskRequest(who.pair.id, DeskOp.Nudge, id))
            "已发送到聊天"
        } catch (e: RequestFailure) {
            // 上次消息已撤回等终态冲突不能继续重放。其余失败仍需保留编号，防止重复发送。
            if (e.status != 409) throw e
            "上一次想你已无法继续。如需重新发送，请再点一次「发送想你」。"
        }
        sync.deskLocal(who, session) { if (it.pendingNudge == id) it.copy(pendingNudge = "") else it }
        return result
    }

    /** 重要修改只有用户触发时才执行，重入期间冻结编辑器。 */
    fun accept(action: DeskAction): Unit {
        val view = current.value
        if (!scope.isActive || !view.ready || view.busy) return
        when (action) {
            is DeskAction.Mode -> current.update { it.copy(mode = action.mode, draft = draft(action.mode), result = "") }
            is DeskAction.Edit -> edit(action.value)
            DeskAction.Older -> if (view.more) cursor.value = view.rows.last().seq
            DeskAction.Newest -> {
                cursor.value = 0L
                sync.deskChanged()
            }
            DeskAction.Pin -> {
                val message = pin()
                current.update { it.copy(result = message) }
            }
            is DeskAction.Settings -> perform {
                sync.deskLocal(who, session) { it.copy(settings = action.value) }
                current.update { it.copy(settings = action.value) }
                "本机设置已保存"
            }
            DeskAction.Save -> perform {
                sync.deskLocal(who, session) { it.copy(draft = if (view.draft.valid) view.draft else DeskDraft()) }
                if (view.draft.valid) "仅本机 · 草稿已保存" else "已清除本机草稿"
            }
            is DeskAction.Change -> perform {
                require(action.op == DeskOp.Remove || action.op == DeskOp.Withdraw)
                request(DeskRequest(who.pair.id, action.op, action.id))
                sync.deskChanged()
                if (action.op == DeskOp.Remove) "已从双方桌面移出，仍可在这里查看" else "已撤回"
            }
            DeskAction.Send -> perform {
                if (!api.cardOnline.first()) return@perform "仅本机 · 请联网后重试"
                if (view.mode == DeskMode.Nudge) {
                    nudge()
                } else {
                    val value = view.draft
                    require(value.valid && value.id.isNotEmpty())
                    request(DeskRequest(who.pair.id, DeskOp.Send, value.id, text = value.text, ink = value.ink))
                    cursor.value = 0L
                    sync.deskChanged()
                    "已同步，双方均可移出轮换"
                }
            }
        }
    }

    private fun perform(work: suspend () -> String): Unit {
        current.update { it.copy(busy = true, result = "") }
        scope.launch {
            val result = try { work() } catch (e: CancellationException) { throw e }
            catch (e: Exception) { failure(e) }
            if (sync.deskAllowed(who, session)) current.update { it.copy(busy = false, result = result) }
            else hide()
        }
    }
}
