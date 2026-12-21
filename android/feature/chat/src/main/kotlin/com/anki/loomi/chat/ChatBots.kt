package com.anki.loomi.chat

import android.net.Uri
import androidx.compose.runtime.Immutable
import com.anki.loomi.model.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.IOException
import java.time.Clock

/** 票据、纠正内容不保存在 UI 状态、消息数据库或普通草稿中。 */
@Immutable
data class BotUi(
    val page: BotPage? = null,
    /** 仅在当前账号与配对的界面内显示，不写入普通聊天或草稿偏好。 */
    val prompt: String = "",
    val hint: String = "",
    val answer: String = "",
    val resultId: String = "",
    val suggestion: Boolean = false,
    val form: CommandForm? = null,
    val local: BotDraft? = null,
    val busy: BotAction? = null,
    val draft: BotDraft? = null,
    /** 收起只影响本机显示，旧服务端草稿仍需升级后本人处理。 */
    val folded: Boolean = false,
    val unsupported: Boolean = false,
    val accounts: List<BotAccount> = emptyList(),
    val success: Boolean = false,
    val receiptCount: Int = 0,
    val paymentCount: Int = 0,
    val duplicates: Set<Int> = emptySet(),
    val scanning: Boolean = false,
    val loading: Boolean = false,
    val traits: List<BotTrait> = emptyList(),
    val reports: List<BotReport> = emptyList(),
    val problem: String = "",
    val selected: BotIdentity? = null,
    /** 失败时仅在内存中留给本次重试，不复用普通输入框。 */
    val correction: String = "",
    // 问答可能跨机器人转交，以实际响应和请求角色共同判断。
    val ledgerAnswer: Boolean = false,
)

/** 用户产生的操作全部走聊天模型，服务端确认前不生成普通待发消息。 */
sealed interface BotEvent {
    data class Complete(val text: String, val mention: BotIdentity? = null) : BotEvent
    data class Open(val page: BotPage?) : BotEvent
    data class Receipt(val uris: List<Uri>) : BotEvent
    data class Update(val draft: BotDraft) : BotEvent
    data class Correct(val id: String, val text: String) : BotEvent
    data class Write(val action: BotAction, val correction: String = "", val replace: Boolean = false) : BotEvent
    data object DismissSuccess : BotEvent
    data object Refresh : BotEvent
    data object FoldDraft : BotEvent
    data object RetryLocal : BotEvent
    data object PreviewCloud : BotEvent
    data object Consult : BotEvent
    data object Share : BotEvent
    data object UseSuggestion : BotEvent
    data class FinishForm(val saved: Boolean) : BotEvent
}

/** 网络结果未知时，手动重试复用操作编号。表单、动作或内容有变化才视为下一次操作。 */
internal class BotAttempt {
    private var last: BotRequest? = null
    fun prepare(input: BotRequest): BotRequest {
        val previous = last
        if (previous != null && input.copy(id = previous.id) == previous) return previous
        val next = input.copy(id = messageKey())
        last = next
        return next
    }
    fun forget(): Unit { last = null }
}

/** 聊天的私有操作通道。所有任务从宿主 ViewModel 启动，切换账号或配对即失效。 */
internal class ChatBots(
    private val member: Membership,
    private val state: () -> State,
    private val reduce: (State.() -> State) -> Unit,
    private val launch: (suspend CoroutineScope.() -> Unit) -> Job,
    private val emit: (String) -> Unit,
    private val submit: suspend (String, BotRequest?) -> BotResult,
    private val profiles: suspend (String, TraitEdit?) -> List<BotTrait>,
    private val weekly: suspend (String) -> List<BotReport>,
    private val receipt: suspend (Uri) -> ReceiptScan,
    private val history: suspend () -> List<Transaction>,
    private val setText: (String) -> Unit,
    private val clearSent: (String) -> Unit,
    private val memory: (String) -> Unit = {},
    private val clock: Clock = Clock.systemDefaultZone(),
) {
    private val ui: BotUi get() = state().bot
    private val attempt = BotAttempt()
    // 仅相同请求重试可跳过重复提示，防止已成功但响应丢失时误判自身。
    private var checked: BotRequest? = null
    // 失败重试继续使用同一笔解析时刻及操作编号。
    private var staged: Pair<String, BotRequest>? = null
    private var session: String? = null
    private var valid = member.writable
    private var images = emptyList<ReceiptScan>()
    private var inFlight: Job? = null
    private var loading: Job? = null
    private var recovery: Job? = null
    private var scan: Job? = null

    private fun change(transform: BotUi.() -> BotUi): Unit = reduce { copy(bot = bot.transform()) }

    /** 搜索、切屏不会重试发送；重新进入只获取服务器持有的待确认草稿。 */
    fun bind(sessionId: String?, current: Membership): Unit {
        val allowed = current.writable && current.key == member.key
        if (session == sessionId && allowed == valid) return
        checked = null
        staged = null
        session = sessionId
        valid = allowed
        inFlight?.cancel()
        loading?.cancel()
        recovery?.cancel()
        scan?.cancel()
        images = emptyList()
        attempt.forget()
        change { BotUi() }
        if (allowed && sessionId != null) recover(sessionId)
    }

    private fun recover(id: String, force: Boolean = false) {
        if (ui.busy != null) return
        recovery?.cancel()
        recovery = launch {
            try {
                val restored = submit(id, null)
                currentCoroutineContext().ensureActive()
                if (ui.busy == null && (force || ui.draft == null)) {
                    change { copy(draft = restored.draft, accounts = restored.accounts, duplicates = emptySet(),
                        success = false, folded = false, unsupported = false) }
                }
            } catch (_: RequestFailure) {
                // 旧服务端没有此入口，普通聊天不弹出错误，实际使用时再给出升级提示。
            } catch (_: IOException) {
                // 只读探测失败不会触发离线重试。
            }
        }
    }

    private fun ready(): String? {
        val active = session
        if (active == null || !valid) {
            emit("登录状态或配对已变更，请重新进入聊天")
            return null
        }
        if (!state().online) {
            emit("当前离线，已保留内容，联网后请手动重试")
            return null
        }
        return active
    }

    fun inputChanged(text: String): Unit {
        if (staged?.first != text) staged = null
        if (ui.prompt.isNotEmpty() && ui.prompt != text && ui.busy == null) clearPrivate()
        val next = botInput(text)
        if (ui.selected != null && (next?.command != null || next?.recipient != ui.selected)) {
            change { copy(selected = null) }
        }
        if (next?.acceptsReceipt != true && (images.isNotEmpty() || ui.scanning)) {
            resetImages()
            attempt.forget()
        }
    }

    private fun clearPrivate(): Unit = change {
        copy(page = null, prompt = "", answer = "", hint = "", resultId = "", suggestion = false, form = null, local = null)
    }

    private fun resetImages() {
        staged = null
        images = emptyList()
        scan?.cancel()
        change { copy(receiptCount = 0, paymentCount = 0, scanning = false) }
    }

    fun event(event: BotEvent): Unit {
        if (!valid) return
        when (event) {
            BotEvent.FoldDraft -> if (ui.draft != null && !ui.success && ui.busy == null) {
                change { copy(folded = !folded) }
            }
            BotEvent.RetryLocal -> if (ui.page == BotPage.Local && ui.busy == null) {
                val retry = staged ?: return
                clearPrivate()
                send(retry.second, retry.first)
            }
            BotEvent.PreviewCloud -> if (ui.page == BotPage.Clarify && ui.prompt.length in 1..1800 &&
                ui.busy == null && images.isEmpty()) change { copy(page = BotPage.Cloud) }
            BotEvent.Consult -> if (ui.page == BotPage.Cloud && ui.busy == null && ui.prompt.isNotBlank()) {
                send(BotRequest(member.pair.id, "", BotAction.Consult, BotIdentity.Yu, ui.prompt, consent = true))
            }
            BotEvent.Share -> if (ui.page == BotPage.Answer && ui.busy == null && ui.resultId.isNotBlank() && ui.answer.isNotBlank()) {
                send(BotRequest(member.pair.id, "", BotAction.Share, BotIdentity.Yu, source = ui.resultId))
            }
            BotEvent.UseSuggestion -> if (ui.page == BotPage.Answer && ui.suggestion && ui.busy == null) {
                val proposal = botInput(ui.answer) ?: return
                if (proposal.command == null || proposal.command.page != null ||
                    proposal.plan(clock, ui.accounts, emptyList()) is CommandPlan.Ask) {
                    emit("建议不够明确，请返回手动修改")
                    return
                }
                clearPrivate()
                setText(proposal.text)
            }
            is BotEvent.FinishForm -> if (ui.form != null && ui.busy == null) {
                val original = ui.prompt
                clearPrivate()
                if (event.saved) clearSent(original)
            }
            is BotEvent.Complete -> {
                if (!state().botComposerEnabled()) return
                setText(event.text)
                change { copy(selected = event.mention) }
            }
            is BotEvent.Open -> if (ui.busy == null) {
                if (ui.page == BotPage.Rewrite && event.page == null) change { copy(correction = "") }
                if (event.page == BotPage.Local || event.page == BotPage.Cloud || event.page == BotPage.Answer || event.page == BotPage.Clarify) return
                if (ui.page == BotPage.Local || ui.page == BotPage.Answer || ui.page == BotPage.Clarify || ui.page == BotPage.Cloud) clearPrivate()
                open(event.page)
            }
            is BotEvent.Receipt -> {
                if (ui.busy != null || !state().botComposerEnabled()) return
                if (ui.scanning) return
                if (event.uris.size + images.size > 4) {
                    emit("一次最多选择 4 张票据，请重新选择")
                    return
                }
                if (event.uris.isEmpty()) {
                    resetImages()
                    attempt.forget()
                    return
                }
                staged = null
                change { copy(scanning = true) }
                scan = launch {
                    try {
                        val filtered = event.uris.map { receipt(it) }
                        currentCoroutineContext().ensureActive()
                        images = images.appendScans(filtered, 12)
                        attempt.forget()
                        change { copy(receiptCount = images.size, paymentCount = images.sumOf { it.payments.size }) }
                    } finally {
                        if (currentCoroutineContext()[Job]?.isActive == true) change { copy(scanning = false) }
                    }
                }
            }
            is BotEvent.Update -> {
                val current = ui.draft ?: return
                if (ui.busy == null && !ui.success && current.id == event.draft.id &&
                    current.version == event.draft.version && current.kind == event.draft.kind
                ) change { copy(draft = event.draft, duplicates = emptySet(), page = null) }
            }
            is BotEvent.Correct -> if (!ui.loading && ui.page == BotPage.Profiles &&
                ui.traits.any { it.id == event.id && it.owner == member.uid }
            ) open(BotPage.Profiles, TraitEdit(member.pair.id, event.id, event.text.trim()))
            is BotEvent.Write -> write(event)
            BotEvent.DismissSuccess -> if (ui.success) change { copy(draft = null, success = false) }
            BotEvent.Refresh -> if (ui.page != null) open(ui.page) else session?.let { recover(it, force = true) }
        }
    }

    /** 本人修改画像只提交单条文本，刷新时不保留旧版本的可见副本。 */
    private fun open(page: BotPage?, edit: TraitEdit? = null) {
        loading?.cancel()
        change { copy(page = page, loading = false, problem = "", reports = emptyList(),
            traits = if (edit == null) emptyList() else traits) }
        if (page != BotPage.Profiles && page != BotPage.Weekly) return
        val id = ready()
        if (id == null) {
            change { copy(problem = "请联网后重试") }
            return
        }
        change { copy(loading = true) }
        loading = launch {
            var done = false
            try {
                val values = if (page == BotPage.Profiles) profiles(id, edit) else emptyList()
                val reports = if (page == BotPage.Weekly) weekly(id) else emptyList()
                currentCoroutineContext().ensureActive()
                change { copy(traits = values, reports = reports, loading = false) }
                done = true
            } catch (error: RequestFailure) {
                emit(failureText(error))
            } finally {
                if (!done && currentCoroutineContext()[Job]?.isActive == true)
                    change { copy(loading = false, problem = "暂时无法完成，请重试") }
            }
        }
    }

    /** 返回 true 表示本次点击归指令通道处理，任何失败均不能退化成普通发信。 */
    fun intercept(text: String): Boolean {
        val input = botInput(text) ?: return false
        if (!valid || !state().botComposerEnabled()) {
            emit("请先移除引用或附件，再单独使用指令")
            return true
        }
        if (input.command == null && ui.selected != input.recipient) {
            emit("请先从 @ 列表选择机器人")
            return true
        }
        if (ui.busy != null || ui.scanning) {
            emit("正在处理，请稍候")
            return true
        }
        val page = input.command?.page
        if (page != null) {
            open(page)
            clearSent(text)
            return true
        }
        // 只有另建草稿才争用服务端的单个草稿位。本人表单及搜索与旧草稿相互独立。
        val plan = input.plan(clock, ui.accounts, images)
        if (plan is CommandPlan.Stage && ui.draft != null && !ui.success) {
            change { copy(folded = false) }
            emit(if (ui.unsupported) "服务升级后再处理已有草稿，本机功能仍可使用" else "请先处理当前草稿")
            return true
        }
        if (ui.success) change { copy(draft = null, success = false) }
        val retry = staged?.takeIf { it.first == text }?.second
        if (retry != null) {
            send(retry, text)
            return true
        }
        when (plan) {
            is CommandPlan.Ask -> change { copy(page = BotPage.Clarify, prompt = text, hint = plan.hint) }
            is CommandPlan.Memory -> memory(plan.keyword)
            is CommandPlan.Edit -> change { copy(form = plan.form, prompt = text) }
            is CommandPlan.Query -> send(BotRequest(member.pair.id, "", BotAction.Read, input.recipient,
                text = if (plan.filter == null) input.text else "", filter = plan.filter), text)
            is CommandPlan.Stage -> {
                val request = BotRequest(member.pair.id, "", BotAction.Stage, input.recipient, draft = plan.draft)
                staged = text to request
                send(request, text)
            }
        }
        return true
    }

    /** 写操作必须引用服务端草稿，替换决定需要二次确认。 */
    private fun write(event: BotEvent.Write) {
        if (ui.busy != null || ui.success || event.action !in listOf(BotAction.Confirm, BotAction.Cancel, BotAction.Rewrite)) return
        val draft = ui.draft ?: return
        if (event.replace && ui.page != BotPage.Replace) return
        if (event.action == BotAction.Confirm && !draft.validForConfirm(ui.accounts.map { it.id }.toSet())) {
            emit("请先编辑并补全草稿信息")
            return
        }
        if (ready() == null) return
        change { copy(page = null, correction = event.correction.takeIf { event.action == BotAction.Rewrite }.orEmpty()) }
        val recipient = if (draft.kind == BotKind.Ledger) BotIdentity.Zhang else BotIdentity.Xuan
        send(BotRequest(member.pair.id, "", event.action, recipient, text = event.correction.trim(),
            draft = draft.copy(replace = event.replace)))
    }

    /** 离线或旧服仅展示解析字段，不提供可能被误解为成功的确认按钮。 */
    private fun previewLocal(request: BotRequest, original: String?) {
        if (request.action == BotAction.Stage && original != null && staged?.first == original) {
            change { copy(page = BotPage.Local, prompt = original, local = request.draft) }
        }
    }

    private fun send(request: BotRequest, original: String? = null) {
        val id = ready()
        if (id == null) {
            previewLocal(request, original)
            return
        }
        val operation = attempt.prepare(request)
        recovery?.cancel()
        change { copy(busy = request.action) }
        inFlight = launch {
            try {
                val draft = operation.draft
                if (operation.action == BotAction.Confirm && draft?.kind == BotKind.Ledger && operation != checked) {
                    val duplicates = draft.duplicatePayments(history())
                    currentCoroutineContext().ensureActive()
                    if (duplicates.isNotEmpty() && ui.duplicates != duplicates) {
                        change { copy(duplicates = duplicates) }
                        return@launch
                    }
                    checked = operation
                }
                val result = submit(id, operation)
                currentCoroutineContext().ensureActive()
                attempt.forget()
                checked = null
                if (operation.action == BotAction.Share) {
                    val prompt = ui.prompt
                    clearPrivate()
                    clearSent(prompt)
                    emit("已将结果分享给伴侣")
                    return@launch
                }
                if (operation.action == BotAction.Read || operation.action == BotAction.Consult) {
                    if (result.status != BotStatus.Answered || result.answer.isBlank()) {
                        emit("暂未得到有效结果，请手动修改")
                        return@launch
                    }
                    change {
                        copy(page = BotPage.Answer, answer = result.answer, resultId = operation.id,
                            ledgerAnswer = operation.filter != null || result.bot == "zhang" ||
                                operation.bot == BotIdentity.Zhang,
                            prompt = original ?: prompt, suggestion = operation.action == BotAction.Consult)
                    }
                    return@launch
                }
                if (original != null) {
                    resetImages()
                    clearSent(original)
                }
                val accounts = result.accounts.ifEmpty { ui.accounts }
                val showSuccess = result.status == BotStatus.Success && result.draft?.kind == BotKind.Ledger
                val updated = when (result.status) {
                    BotStatus.Draft, BotStatus.Replace -> result.draft
                    BotStatus.Success -> result.draft.takeIf { showSuccess }
                    BotStatus.Idle, BotStatus.Answered, BotStatus.Cancelled -> null
                }
                change {
                    copy(draft = updated, accounts = accounts, duplicates = emptySet(), success = showSuccess,
                        folded = false, unsupported = false, correction = "",
                        page = BotPage.Replace.takeIf { result.status == BotStatus.Replace })
                }
                if (result.status == BotStatus.Success && !showSuccess) emit("邀请已发送")
            } catch (error: RequestFailure) {
                emit(if (operation.action == BotAction.Consult) "云端助手暂不可用，已保留输入，可返回手动修改" else failureText(error))
                if (operation.action == BotAction.Consult) change { copy(page = BotPage.Clarify) }
                if (error.status in listOf(404, 405) && ui.draft != null) {
                    change { copy(unsupported = true) }
                }
                if (error.status in listOf(404, 405, 503)) previewLocal(operation, original)
                if (error.status == 409 && operation.action != BotAction.Share && operation.action != BotAction.Consult) {
                    change { copy(busy = null) }
                    recover(id, force = true)
                }
            } catch (_: IOException) {
                previewLocal(operation, original)
                emit("网络中断，已保留输入，请手动重试")
            } finally {
                if (currentCoroutineContext()[Job]?.isActive == true) change {
                    copy(busy = null, page = if (busy == BotAction.Rewrite && correction.isNotBlank()) BotPage.Rewrite else page)
                }
            }
        }
    }

    private fun failureText(error: RequestFailure): String = when (error.status) {
        404, 405 -> "服务暂不支持私有指令，已保留内容，可手动填写或稍后重试"
        409 -> "草稿或决定有变化，请核对最新信息"
        422 -> "请先在账本中创建可用账户"
        else -> error.reason
    }
}

/** 按本机扫描逐行保留商户、交易时间和金额。相同金额也不合并，不调用云端。 */
internal fun BotDraft.withPayments(rows: List<ScannedPayment>, accounts: List<BotAccount>, stamp: Long): BotDraft {
    if (kind != BotKind.Ledger || rows.isEmpty()) return this
    val merged = rows.matchSuggestions(entries) { it.amountCents }.map { (row, hint) ->
        BotEntry(
            accountId = hint?.accountId ?: accounts.singleOrNull()?.id.orEmpty(),
            amountCents = row.cents, type = row.kind(hint?.type),
            category = row.category.ifBlank { hint?.category.orEmpty().ifBlank { "其他" } },
            note = row.merchant.ifBlank { hint?.note.orEmpty() },
            occurredAt = row.occurred(stamp),
        )
    }
    return copy(entries = merged)
}

/** 后续显式确认才允许保留重叠截图或历史同日同额交易。 */
internal fun BotDraft.duplicatePayments(history: List<Transaction>): Set<Int> {
    data class Match(val id: String, val type: String, val cents: Long, val day: String)
    val posted = history.mapTo(mutableSetOf()) { Match(it.accountId, it.txType, it.amountCents, it.occurredAt.botDay()) }
    val first = mutableMapOf<Match, Int>()
    return buildSet {
        entries.forEachIndexed { index, entry ->
            val key = Match(entry.accountId, entry.type, entry.amountCents, entry.occurredAt.botDay())
            if (key in posted) add(index)
            first.putIfAbsent(key, index)?.let { add(it); add(index) }
        }
    }
}
