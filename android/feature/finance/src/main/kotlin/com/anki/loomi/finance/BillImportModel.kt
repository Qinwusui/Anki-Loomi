package com.anki.loomi.finance

import android.app.Application
import android.net.Uri
import androidx.compose.runtime.Immutable
import com.anki.loomi.database.Snapshot
import com.anki.loomi.model.Account
import com.anki.loomi.model.Membership
import com.anki.loomi.model.ScreenModel
import com.anki.loomi.model.Transaction
import com.anki.loomi.model.codec
import com.anki.loomi.model.messageKey
import com.anki.loomi.model.now
import com.anki.loomi.network.Api
import com.anki.loomi.sync.Sync
import com.anki.loomi.sync.BillRefresh
import java.time.ZoneId
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.runInterruptible
import kotlinx.coroutines.withContext

/** 预览仅在内存，确认后按账号与配对写入 SQLCipher。 */
internal fun BillLine.snapshot(key: String): Snapshot =
    Snapshot(key, "bill-import/$batch/$index", codec.encodeToString(this))

/** 判断只依据完整的在线流水。写入时还需核对旧行，防止迟到结果覆盖新回执。 */
internal fun BillLine.refreshChange(key: String, live: Set<String>): BillRefresh? {
    val refreshed = afterOnlineRefresh(live)
    if (refreshed === this) return null
    return BillRefresh(snapshot(key), refreshed.snapshot(key), chatTarget.takeIf { refreshed.stage == Stage.Removed })
}

/** 单向操作，异步动作都由同一屏幕模型串行接收。 */
internal sealed interface ImportAction {
    data class Open(val member: Membership, val ledger: State, val reconciling: Boolean = false,
        val batch: String = "") : ImportAction
    data object Close : ImportAction
    data class Correct(val item: Comparison) : ImportAction
    data class CompareAccount(val id: String) : ImportAction
    data object DropPending : ImportAction
    data class DropChat(val line: BillLine) : ImportAction
    data class Files(val uris: List<Uri>) : ImportAction
    data class SkipNotice(val digest: String) : ImportAction
    data class Start(val rules: PaymentRules) : ImportAction
    data class Recover(val held: HeldCheckout) : ImportAction
    data object Pause : ImportAction
    data object Save : ImportAction
    data object Retry : ImportAction
    data object ReviewUndo : ImportAction
    data object Undo : ImportAction
    data class Check(val index: Int) : ImportAction
    data class Resolve(val missing: Boolean) : ImportAction
    data class Link(val chosen: Transaction) : ImportAction

    sealed interface Edit : ImportAction
    data class Preview(val item: Comparison) : Edit
    data object Settings : Edit
    data object ReviewNotices : Edit
    data class PairNotice(val index: Int) : Edit
    data object Normal : Edit
    data object None : Edit
    data class Toggle(val index: Int) : Edit
    data class Target(val account: String) : Edit
    data class Category(val text: String?) : Edit
    data object Apply : Edit
    data class Batch(val id: String) : Edit
    data class Changed(val id: String) : Edit
    data object Back : Edit
}

/** 预览、历史和撤销共用实时账户与流水，只有服务端确认的写入才算成功。 */
@Immutable
internal data class BillState(
    val owner: Membership = Membership(), val accounts: List<Account> = emptyList(),
    val history: List<Transaction> = emptyList(), val journal: List<BillLine> = emptyList(),
    val rows: List<BillReview> = emptyList(), val account: String = "", val category: String? = null,
    val batch: String = "", val undo: List<UndoBill>? = null, val checked: Set<String> = emptySet(),
    val checking: BillLine? = null, val duplicate: BillMatch? = null, val busy: Boolean = false, val notice: String = "",
    val progress: Int = 0,
    val reconciling: Boolean = false, val comparisons: List<Comparison> = emptyList(),
    val correction: Comparison? = null, val refundIds: Set<String> = emptySet(),
    val inbox: PaymentInbox = PaymentInbox(), val settings: Boolean = false,
    val reviewingNotices: Boolean = false, val active: Boolean = false,
) {
    val lines: List<BillLine> get() = journal.filter { it.batch == batch }.sortedBy { it.index }

    /** 纯预览修改，确认前不会向服务端发送内容。 */
    fun edit(action: ImportAction.Edit): BillState = when (action) {
        is ImportAction.Preview -> if (action.item in comparisons && action.item.posting != null)
            copy(correction = action.item) else this
        ImportAction.Settings -> copy(settings = true)
        ImportAction.ReviewNotices -> copy(
            rows = reviewBills(inbox.pending, history, journal, ZoneId.systemDefault()), reviewingNotices = true,
        )
        is ImportAction.PairNotice -> {
            val chosen = rows.getOrNull(action.index)
            val id = chosen?.candidate?.digest
            if (id == null) this else copy(rows = rows.mapIndexed { index, row ->
                if (row.candidate?.digest == id) row.copy(linked = index == action.index && !row.linked) else row
            })
        }
        ImportAction.Normal -> copy(rows = rows.selectNormal())
        ImportAction.None -> copy(rows = rows.map { it.copy(bill = it.bill.copy(selected = false)) })
        is ImportAction.Toggle -> copy(rows = rows.mapIndexed { i, row ->
            if (i == action.index && row.bill.selectable) row.copy(bill = row.bill.copy(selected = !row.bill.selected)) else row
        })
        is ImportAction.Target -> copy(account = action.account)
        is ImportAction.Category -> copy(category = action.text?.take(100))
        ImportAction.Apply -> if (category.isNullOrBlank()) this else copy(rows = rows.categorize(category), category = null)
        is ImportAction.Batch -> copy(batch = action.id, notice = "")
        is ImportAction.Changed -> copy(checked = if (action.id in checked) checked - action.id else checked + action.id)
        ImportAction.Back -> when {
            correction != null -> copy(correction = null)
            category != null -> copy(category = null)
            checking != null -> copy(checking = null, duplicate = null)
            undo != null -> copy(undo = null, checked = emptySet())
            batch.isNotEmpty() -> copy(batch = "", notice = "")
            else -> copy(rows = emptyList(), notice = "", settings = false, reviewingNotices = false)
        }
    }
}

/** 打开时锁定会话，离开、切换账号和配对后取消当前任务。 */
internal class BillImportModel(
    private val api: Api, private val sync: Sync, private val app: Application, private val io: CoroutineDispatcher,
) : ScreenModel<BillState, ImportAction>(BillState()) {
    private var task: Job? = null
    private var observing: Job? = null
    private var session = ""
    private val zone = ZoneId.systemDefault()

    override fun accept(intent: ImportAction): Unit {
        if (intent == ImportAction.Close) {
            task?.cancel()
            observing?.cancel()
            session = ""
            reduce { BillState() }
            return
        }
        if (state.value.busy) return
        when (intent) {
            ImportAction.Close -> return
            is ImportAction.Edit -> reduce { edit(intent) }
            is ImportAction.Open -> {
                val member = intent.member
                val editable = intent.ledger.accounts.filter { it.canImport(member) }
                reduce { BillState(member, editable, intent.ledger.transactions.filter { it.coupleId == member.pair.id },
                    reconciling = intent.reconciling) }
                work {
                    val auth = api.sessions.first()
                    require(auth != null && auth.user.id == member.uid && member.writable)
                    session = auth.sessionId
                    observeInbox(member)
                    val journal = load(member.key)
                    val linked = if (intent.reconciling) refundIds(member.key) else emptySet()
                    require(valid(member))
                    reduce { copy(journal = journal, refundIds = linked,
                        batch = intent.batch.takeIf { id -> journal.any { it.batch == id } }.orEmpty(),
                        account = editable.find { it.id == journal.firstOrNull()?.account }?.id
                        ?: editable.firstOrNull()?.id.orEmpty()) }
                    if (journal.any { it.stage == Stage.Saved } || editable.isEmpty()) online()
                }
            }
            is ImportAction.Start -> work {
                require(intent.rules.valid && app.paymentGranted() && app.bankAllowed(intent.rules))
                val proof = paymentConsent.proof(session)
                changeInbox { it.copy(rules = intent.rules, activeSession = proof,
                    started = System.currentTimeMillis()) }
                reduce { copy(settings = false) }
            }
            is ImportAction.Recover -> work {
                val owner = state.value.owner
                require(valid(owner) && state.value.inbox.held == intent.held)
                val result = sync.resolveShared(owner, session, intent.held) { api.changeTodo(intent.held.query(), session) }
                reloadJournal(owner)
                reduce { copy(notice = if (result.isEmpty()) "未成交，已解除占用，可重新核对"
                    else "已核实成交，撤销的流水不会重复入账", batch = result.firstOrNull()?.batch.orEmpty()) }
            }
            ImportAction.Pause -> work { changeInbox { it.afterAccessChange(false) } }
            is ImportAction.SkipNotice -> work {
                require(state.value.reviewingNotices && state.value.rows.any { it.bill.digest == intent.digest })
                changeInbox { it.consume(setOf(intent.digest)) }
                reduce {
                    val remaining = rows.filterNot { it.bill.digest == intent.digest }
                    copy(rows = remaining, reviewingNotices = remaining.isNotEmpty(),
                        category = if (remaining.isEmpty()) null else category)
                }
            }
            is ImportAction.Correct -> work { correct(intent.item) }
            is ImportAction.CompareAccount -> work {
                val next = state.value.copy(account = intent.id, correction = null)
                val compared = next.compare(next.comparisons.map { it.bill }, zone)
                reduce { copy(account = intent.id, correction = null, comparisons = compared) }
            }
            is ImportAction.DropChat -> work {
                val current = state.value
                val line = current.lines.single()
                require(line == intent.line && line.discardable)
                persist(current.owner, line.removed(), line)
                reloadJournal(current.owner)
                reduce { copy(notice = "已放弃本机草稿，可回到原消息重新创建") }
            }
            ImportAction.DropPending -> work {
                val current = online()
                val line = current.lines.single()
                require(line.reconciled && line.pending)
                persist(current.owner, line.removed())
                reloadJournal(current.owner)
            }
            is ImportAction.Files -> work { preview(intent.uris) }
            ImportAction.Save -> work { save() }
            ImportAction.Retry -> work {
                val latest = online()
                val lines = latest.lines
                require(lines.isNotEmpty() && lines.none { it.reconciled } && latest.accounts.any { it.id == lines.first().account })
                val reviewed = reviewRetry(lines, latest.history, latest.journal, zone)
                val changed = reviewed.filterIndexed { i, row -> row.stage != lines[i].stage }
                if (changed.isNotEmpty()) {
                    require(valid(latest.owner))
                    if (changed.singleOrNull()?.chat == true) persist(latest.owner, changed.single(), lines.single())
                    else sync.saveBillImports(latest.owner.key, changed.map { it.snapshot(latest.owner.key) })
                }
                submit(reviewed)
            }
            is ImportAction.Check -> work {
                val current = online()
                val line = current.lines.single { it.index == intent.index &&
                    (it.stage == Stage.Uncertain || it.stage == Stage.Conflict) }
                val duplicate = current.matchFor(line)
                reduce { copy(checking = line, duplicate = duplicate) }
            }
            is ImportAction.Resolve -> work { resolve(intent.missing) }
            is ImportAction.Link -> work {
                val current = online()
                val line = requireNotNull(current.checking)
                require(line in current.lines && current.accounts.any { it.id == line.account })
                persist(current.owner, line.link(intent.chosen, current.history, current.owner, current.journal))
                reloadJournal(current.owner)
                reduce { copy(checking = null, duplicate = null) }
            }
            ImportAction.ReviewUndo -> work {
                val latest = online()
                val preview = undoReview(latest.lines, latest.history, latest.accounts, latest.owner)
                reduce { copy(undo = preview, checked = emptySet()) }
            }
            ImportAction.Undo -> work { undo() }
        }
    }

    /** 只在导入页存活期间订阅本机草稿，收到新事件时不改变正在核对的列表。 */
    private fun observeInbox(owner: Membership) {
        observing?.cancel()
        observing = perform {
            withContext(io) {
                sync.archive().observePaymentInbox(owner.key).distinctUntilChanged()
                    .combine(paymentConsent.changes) { payload, _ -> payload }.collect { payload ->
                    if (valid(owner)) showInbox(payload.toInbox())
                }
            }
        }
    }

    private fun showInbox(value: PaymentInbox) {
        val enabled = value.activeSession == paymentConsent.proof(session) && app.paymentGranted()
        reduce { copy(inbox = value, active = enabled) }
    }

    /** 与系统监听写入串行，保留打开面板后新到的其他通知。 */
    private suspend fun changeInbox(lines: List<BillLine> = emptyList(), edit: (PaymentInbox) -> PaymentInbox) {
        val owner = state.value.owner
        val value = sync.updateInbox(owner.key, lines) {
            require(valid(owner))
            edit(it)
        }
        require(valid(owner))
        showInbox(value)
    }

    /** IO 失败保留当前预览。已发请求之后，恢复动作只从持久化结果继续。 */
    private fun work(block: suspend () -> Unit) {
        reduce { copy(busy = true, progress = 0, notice = "") }
        task = perform {
            try {
                withContext(io) { block() }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                reduce { copy(notice = "未能完成，请检查网络、账户或存储后重试。结果不明时请先核对流水。") }
            } finally {
                currentCoroutineContext().ensureActive()
                reduce { copy(busy = false) }
            }
        }
    }

    private suspend fun valid(owner: Membership): Boolean {
        currentCoroutineContext().ensureActive()
        val auth = api.sessions.first()
        val active = sync.member.value
        return active.writable && active.key == owner.key && auth?.user?.id == owner.uid && auth.sessionId == session
    }

    private suspend fun load(key: String): List<BillLine> =
        sync.archive().billImports(key).map { codec.decodeFromString<BillLine>(it) }

    /** 改动已参与退款的金额可能使关联失效，必须先由本人解绑。 */
    private suspend fun refundIds(key: String): Set<String> {
        val stored = sync.archive().read(key, "budgets") ?: return emptySet()
        val refunds = codec.decodeFromString<BudgetBook>(stored).refunds
        return refunds.keys + refunds.values
    }

    private suspend fun reloadJournal(owner: Membership) {
        val journal = load(owner.key)
        require(valid(owner))
        reduce { copy(journal = journal) }
    }

    private suspend fun persist(owner: Membership, line: BillLine, before: BillLine? = null) {
        require(valid(owner))
        if (line.chat || before?.chat == true) {
            val old = before ?: state.value.journal.single { it.batch == line.batch && it.index == line.index }
            require(old.chat)
            sync.replaceChatBill(owner.key, session, old.snapshot(owner.key), line.snapshot(owner.key), line.batch,
                line.stage == Stage.Skipped || line.stage == Stage.Removed)
            return
        }
        val rows = listOf(line.snapshot(owner.key))
        if (line.stage == Stage.Skipped || line.stage == Stage.Removed) {
            sync.removeBillLinks(owner.key, rows, setOf(line.chatTarget))
        } else sync.saveBillImports(owner.key, rows)
    }

    /** 同时导入多份，坏文件按序号提示，已解析部分仍可核对。 */
    private suspend fun preview(uris: List<Uri>) {
        val current = state.value
        require(valid(current.owner))
        if (uris.size !in 1..16) {
            reduce { copy(notice = "每次请选择 1 至 16 份账单") }
            return
        }
        val parsed = mutableListOf<Bill>()
        val failed = mutableListOf<Int>()
        for ((i, uri) in uris.withIndex()) {
            currentCoroutineContext().ensureActive()
            try {
                val rows = runInterruptible {
                    require(uri.scheme == "content")
                    val stream = requireNotNull(app.contentResolver.openInputStream(uri))
                    readBills(stream.use { it.limitedBytes(BILL_BYTES) }, zone)
                }
                require(parsed.size + rows.size <= BILL_ROWS)
                parsed += rows
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (_: Exception) {
                failed += i + 1
            }
        }
        val comparisons = if (current.reconciling && parsed.isNotEmpty()) current.compare(parsed, zone) else current.comparisons
        val reviewed = if (current.reconciling) emptyList() else current.previewFiles(parsed, zone)
        require(valid(current.owner))
        reduce {
            copy(rows = reviewed.ifEmpty { rows }, comparisons = comparisons, correction = null, category = null,
                notice = if (failed.isEmpty()) "" else "第 ${failed.joinToString("、")} 份未导入。请检查空表、格式和大小，压缩包请先解压。")
        }
    }

    /** 确认、核对及撤销前获取最新状态，避免在旧缓存上作出不可逆操作。 */
    private suspend fun online(): BillState {
        val owner = state.value.owner
        require(valid(owner))
        val saved = load(owner.key)
        val accounts = api.accounts()
        require(valid(owner) && accounts.all { it.coupleId == owner.pair.id })
        val editable = accounts.filter { it.canImport(owner) }
        val history = api.transactions()
        require(history.all { it.coupleId == owner.pair.id })
        val linked = if (state.value.reconciling) refundIds(owner.key) else emptySet()
        require(valid(owner))
        val live = history.mapTo(mutableSetOf()) { it.id }
        // 仅信任完整在线查询，不根据离线快照判断已删除。
        val changes = saved.mapNotNull { it.refreshChange(owner.key, live) }
        if (changes.isNotEmpty()) sync.reconcileImports(owner.key, session, changes)
        val journal = load(owner.key)
        require(valid(owner))
        reduce {
            val selected = account.takeIf { old -> editable.any { it.id == old } }
                ?: if (rows.isEmpty()) editable.firstOrNull()?.id.orEmpty() else ""
            copy(accounts = editable, history = history, journal = journal, account = selected, refundIds = linked)
        }
        return state.value
    }

    /** 一次只授权一笔，服务端缺修改接口时追加差额。结果不明只能通过原批次核对。 */
    private suspend fun correct(item: Comparison) {
        val preview = state.value
        require(preview.reconciling && preview.correction == item && item in preview.comparisons)
        val latest = online()
        val bills = preview.comparisons.map { it.bill }
        if (!latest.stillCurrent(item, zone)) {
            val fresh = latest.compare(bills, zone)
            reduce { copy(comparisons = fresh, correction = null, notice = "流水或余额已变化，请重新预览。") }
            return
        }
        val target = requireNotNull(item.account)
        val line = item.line(messageKey(), now(), target, latest.owner)
        persist(latest.owner, line)
        // 先撤销旧授权再提交，连接或写盘失败也不允许从旧预览重新发送。
        reduce { copy(correction = null, comparisons = emptyList()) }
        submit(listOf(line))
        val result = state.value.journal.single { it.batch == line.batch }
        if (result.stage != Stage.Saved) {
            reduce { copy(notice = "未确认入账，请在账本导入记录中核对本批次。") }
            return
        }
        val refreshed = online()
        val fresh = refreshed.compare(bills, zone)
        reduce { copy(comparisons = fresh, notice = "已同步一笔，可在账本导入记录中预览撤销。") }
    }

    private suspend fun save() {
        val s = online()
        val target = s.accounts.single { it.id == s.account }
        val refreshed = reviewBills(s.rows.map { it.bill }, s.history, s.journal, zone)
        val changed = refreshed.mapIndexed { i, row ->
            val old = s.rows[i]
            if (row.bill.selected && row.match != null && row.match != old.match)
                old.copy(bill = row.bill.copy(selected = false), match = row.match) else old.copy(match = row.match)
        }
        if (changed.indices.any { changed[it].bill.selected != refreshed[it].bill.selected }) {
            reduce { copy(rows = changed, notice = "发现新增重复，请核对后再保存。") }
            return
        }
        val lines = newBatch(messageKey(), now(), refreshed.map { it.bill }, target, s.owner)
        require(valid(s.owner))
        val ids = s.consumedNotices()
        if (ids.isEmpty()) sync.saveBillImports(s.owner.key, lines.map { it.snapshot(s.owner.key) })
        else changeInbox(lines) { it.consume(ids) }
        require(valid(s.owner))
        reduce { copy(rows = emptyList(), batch = lines.first().batch, journal = lines + journal, reviewingNotices = false) }
        submit(lines)
    }

    private fun BillState.matchFor(line: BillLine): BillMatch? =
        if (line.chat) line.chatMatch(history, zone)
        else reviewBills(listOf(line.bill), history, journal, zone, includeBatch = false).single().match

    /** 保留两笔只授权眼前这一笔；候选变动时再次展示，绝不把授权沿用到下一次重试。 */
    private suspend fun resolve(missing: Boolean) {
        val current = online()
        val line = requireNotNull(current.checking)
        require(line in current.lines && !(line.reconciled && missing))
        val duplicate = current.matchFor(line)
        if (missing && current.duplicate != duplicate) {
            reduce { copy(duplicate = duplicate, notice = "匹配流水有变化，请重新核对。") }
            return
        }
        if (missing && duplicate != null) {
            require(current.accounts.any { it.id == line.account })
            submit(listOf(line.checked(true)))
        } else {
            persist(current.owner, line.checked(missing))
            reloadJournal(current.owner)
        }
        reduce { copy(checking = null, duplicate = null) }
    }

    private suspend fun submit(lines: List<BillLine>) {
        val owner = state.value.owner
        try {
            var previous: BillLine? = null
            submitBills(lines, { valid(owner) }, { line ->
                persist(owner, line, previous)
                if (line.chat) previous = line
                if (line.stage != Stage.Uncertain) reduce { copy(progress = progress + 1) }
            }) { line ->
                val tx = api.importTransaction(session, line.input())
                require(tx.coupleId == owner.pair.id && tx.operatorId == owner.uid)
                tx
            }
        } finally {
            reloadJournal(owner)
        }
    }

    /** 再次对照服务器，若金额、余额或内容有变化则退回预览。 */
    private suspend fun undo() {
        val preview = state.value
        val current = online()
        val live = undoReview(current.lines, current.history, current.accounts, current.owner)
        if (preview.undo != live || preview.accounts != current.accounts) {
            reduce { copy(undo = live, checked = emptySet(), notice = "流水或余额有变化，请重新核对。") }
            return
        }
        try {
            for (item in live.approved(preview.checked)) {
                require(valid(current.owner))
                require(api.undoImport(session, item.live.id).id == item.live.id)
                persist(current.owner, item.line.removed())
            }
        } finally {
            reloadJournal(current.owner)
            reduce { copy(undo = null, checked = emptySet()) }
        }
    }
}
