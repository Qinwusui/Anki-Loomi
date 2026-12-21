package com.anki.loomi.finance

import android.app.Application
import android.net.Uri
import androidx.compose.runtime.Immutable
import com.anki.loomi.model.*
import com.anki.loomi.network.Api
import com.anki.loomi.sync.SafeImages
import com.anki.loomi.sync.Sync
import java.time.Clock
import java.time.ZoneId
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.first

/** 核对状态不持有购物清单原文或小票图片。 */
@Immutable
internal data class CheckoutState(
    val form: CheckoutForm = CheckoutForm(), val accounts: List<Account> = emptyList(),
    val notices: List<Bill> = emptyList(), val scanned: List<Long> = emptyList(),
    val zone: ZoneId = ZoneId.systemDefault(), val busy: Boolean = false, val problem: String = "",
    val result: List<BillLine> = emptyList(), val duplicates: List<Transaction> = emptyList(),
    val held: HeldCheckout? = null,
) {
    /** 预览中只列支出。未填写总价时允许直接选择通知金额。 */
    fun candidates(): List<Bill> = notices.filter {
        it.normal && it.kind == "expense" && (form.total.isBlank() || it.amount == parseReceiptCents(form.total))
    }
}

/** 只有确认动作能够创建批次。 */
internal sealed interface CheckoutIntent {
    data class Open(val owner: Membership, val session: String) : CheckoutIntent
    data object Close : CheckoutIntent
    data object Reload : CheckoutIntent
    data class Recover(val held: HeldCheckout) : CheckoutIntent
    data class Edit(val form: CheckoutForm) : CheckoutIntent
    data class Scan(val uri: Uri) : CheckoutIntent
    data class Confirm(val rows: List<TodoItem>, val preview: CheckoutForm) : CheckoutIntent
}

/** 账本模块负责会话验证、端侧识别和已确认批次，宿主只传入用户当次勾选的商品。 */
internal class CheckoutModel(private val api: Api, private val sync: Sync, private val app: Application,
    private val io: CoroutineDispatcher, private val clock: Clock) :
    ScreenModel<CheckoutState, CheckoutIntent>(CheckoutState()) {
    private var active: CheckoutIntent.Open? = null
    private var work: Job? = null

    override fun accept(intent: CheckoutIntent): Unit {
        when (intent) {
            is CheckoutIntent.Open -> {
                work?.cancel()
                active = intent
                reduce { CheckoutState(CheckoutForm(time = clock.instant().epochSecond.ledgerTime(clock.zone)), zone = clock.zone) }
                runAction { load(it) }
            }
            CheckoutIntent.Close -> {
                work?.cancel()
                active = null
                reduce { CheckoutState() }
            }
            is CheckoutIntent.Edit -> if (!state.value.busy && state.value.result.isEmpty()) {
                reduce { copy(form = intent.form, duplicates = if (intent.form.link != form.link) duplicates else emptyList(), problem = "") }
            }
            CheckoutIntent.Reload -> runAction { load(it) }
            is CheckoutIntent.Recover -> runAction { token ->
                require(intent.held == state.value.held)
                val lines = resolve(token, intent.held)
                load(token)
                reduce { copy(result = lines, problem = if (lines.isEmpty()) "未成交，已解除占用，请重新核对" else "") }
            }
            is CheckoutIntent.Scan -> runAction { token ->
                val amounts = SafeImages.readReceipt(app, intent.uri).payments
                    .filter { it.kind(null) == "expense" && it.cents in 1..99_999_999_999_999L }
                    .map { it.cents }.distinct()
                checkSession(token)
                reduce { copy(scanned = amounts, problem = if (amounts.isEmpty()) "未识别到支出，请手填" else "") }
            }
            is CheckoutIntent.Confirm -> runAction { token -> confirm(token, intent) }
        }
    }

    /** 离开页面立即取消识别和请求，已落盘的本机批次只从导入记录恢复。 */
    private fun runAction(block: suspend (CheckoutIntent.Open) -> Unit) {
        val token = active ?: return
        if (state.value.busy || state.value.result.isNotEmpty()) return
        reduce { copy(busy = true, problem = "") }
        work = perform {
            try {
                withContext(io) { checkSession(token); block(token) }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) {
                ensureActive()
                if (active === token) reduce { copy(problem = "未能完成。识别失败可手填，提交后请先刷新清单并核对账本导入记录。") }
            } finally {
                if (isActive && active === token) reduce { copy(busy = false) }
            }
        }
    }

    private suspend fun checkSession(token: CheckoutIntent.Open) {
        currentCoroutineContext().ensureActive()
        val auth = api.sessions.first()
        val current = sync.member.value
        require(auth?.sessionId == token.session && auth.user.id == token.owner.uid &&
            current.key == token.owner.key && current.writable)
        currentCoroutineContext().ensureActive()
    }

    private suspend fun load(token: CheckoutIntent.Open) {
        val box = sync.archive().read(token.owner.key, "bill-notices").toInbox()
        val notices = box.pending
        checkSession(token)
        reduce { copy(held = box.held) }
        val accounts = api.accounts().filter { it.canImport(token.owner) }
        checkSession(token)
        reduce {
            val account = accounts.find { it.id == form.account } ?: accounts.singleOrNull()
            copy(accounts = accounts, notices = notices, form = form.copy(account = account?.id.orEmpty(),
                notice = form.notice?.takeIf { it in notices }), duplicates = emptyList())
        }
    }

    /** 只核对原号。明确未成交时由服务端先封闭原操作，再恢复被占用的通知。 */
    private suspend fun resolve(token: CheckoutIntent.Open, order: HeldCheckout): List<BillLine> =
        sync.resolveShared(token.owner, token.session, order) { api.changeTodo(order.query(), token.session) }

    /** 先持久化本人付款意图，任何中断都保留操作号。缺少核对接口的旧服务不发起共享付款。 */
    private suspend fun commit(token: CheckoutIntent.Open, rows: List<TodoItem>, lines: List<BillLine>,
        form: CheckoutForm): List<BillLine> {
        val book = api.todos(token.session)
        require(book.recoverable && book.couple == token.owner.pair.id && rows.all { it in book.items })
        val held = HeldCheckout.create(token.owner, rows, lines, form.notice, form.link)
        sync.reserveShared(token.owner, token.session, held)
        checkSession(token)
        reduce { copy(held = held, notices = emptyList()) }
        val direct = try {
            val response = api.checkout(held.request, token.session)
            val posted = held.request.receipt(response, token.owner, response.posted)
            response.copy(resolved = held.request.checkout.order, committed = true, receipt = posted.map { it.id })
        } catch (e: CancellationException) { throw e }
        catch (_: Exception) { null }
        return if (direct == null) resolve(token, held) else
            sync.resolveShared(token.owner, token.session, held) { direct }
    }

    /** 对照在线账本后如有同额支出，需本人再确认。共享商品走配对事务，本机走 F01。 */
    private suspend fun confirm(token: CheckoutIntent.Open, action: CheckoutIntent.Confirm) {
        val s = state.value
        val form = action.preview
        val owner = token.owner
        val rows = action.rows
        require(form == s.form && (form.notice == null || form.notice in s.notices))
        val account = api.accounts().single { it.id == form.account && it.canImport(owner) }
        val shown = s.accounts.single { it.id == account.id }
        require(account.name == shown.name && account.poolType == shown.poolType)
        val bills = requireNotNull(form.plan(rows, owner, listOf(account), s.zone))
        val seconds = bills.first().seconds
        val total = bills.sumOf { it.amount }
        val time = form.time.ledgerSeconds(s.zone, form.notice?.seconds) ?: seconds
        val matches = api.transactions().filter { tx -> tx.matches(owner, account.id, total, time) }
        checkSession(token)
        if (form.link != null && (!form.link.canLinkPurchase(owner, account.id, total, time) || form.link !in matches)) {
            reduce { copy(form = form.copy(link = null), duplicates = matches, problem = "原流水已变化，请重新核对") }
            return
        }
        if (form.link == null && matches != s.duplicates && matches.isNotEmpty()) {
            reduce { copy(duplicates = matches) }
            return
        }
        val lines = newBatch(messageKey(), clock.instant().epochSecond, bills, account, owner)
        val saved = if (rows.first().revision == 0L)
            sync.reserveLocal(owner, token.session, rows, lines, form.notice, form.link)
        else commit(token, rows, lines, form)
        if (saved.isEmpty()) {
            load(token)
            reduce { copy(problem = "未成交，请刷新商品和流水后重新核对") }
            return
        }
        checkSession(token)
        reduce { copy(result = saved, held = null, notices = emptyList(), scanned = emptyList(), duplicates = emptyList(), form = CheckoutForm()) }
        if (rows.first().revision == 0L && form.link == null) {
            submitBills(saved, { checkSession(token); true }, { line ->
                sync.saveBillImports(owner.key, listOf(line.snapshot(owner.key)))
                checkSession(token)
                reduce { copy(result = result.map { if (it.index == line.index) line else it }) }
            }) { line ->
                val tx = api.importTransaction(token.session, line.input())
                require(tx.coupleId == owner.pair.id && tx.operatorId == owner.uid &&
                    tx.amountCents == line.bill.amount && tx.txType == "expense")
                tx
            }
        }
    }
}
