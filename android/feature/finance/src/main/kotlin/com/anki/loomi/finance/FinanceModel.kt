package com.anki.loomi.finance

import android.app.Application
import android.net.Uri
import com.anki.loomi.model.*
import com.anki.loomi.network.Api
import com.anki.loomi.sync.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import java.io.File
import java.math.BigDecimal
import java.time.*

enum class Pool(val label: String) { Mine("我的个人资产"), Partner("伴侣个人资产"), Shared("共同恋爱基金") }
fun Account.pool(uid: String): Pool = when {
    poolType == "shared" -> Pool.Shared
    ownerUserId == uid -> Pool.Mine
    else -> Pool.Partner
}
fun money(cents: Long): String = BigDecimal.valueOf(cents, 2).toPlainString()
fun cents(input: String): Long = input.toBigDecimal().movePointRight(2).longValueExact()

data class Summary(val currency: String, val income: Long, val expense: Long, val split: Long)

/** 共同支出按操作人代付、双方均摊计算，奇数分留在原付款方。 */
fun summarize(rows: List<Transaction>, accounts: List<Account>, uid: String, month: YearMonth,
    zone: ZoneId): List<Summary> {
    val currency = accounts.associate { it.id to it.currency }
    return rows.filter { YearMonth.from(Instant.ofEpochSecond(it.occurredAt).atZone(zone)) == month }
        .groupBy { currency[it.accountId].orEmpty() }.map { (unit, tx) ->
            val expenses = tx.filter { it.txType == "expense" }
            val delta = expenses.filter { it.poolType == "shared" }
                .sumOf { if (it.operatorId == uid) it.amountCents else -it.amountCents }
            Summary(unit, tx.filter { it.txType == "income" }.sumOf { it.amountCents },
                expenses.sumOf { it.amountCents }, delta / 2)
        }
}

data class Form(val name: String = "", val opening: String = "", val source: String = "",
    val target: String = "", val type: String = "expense", val amount: String = "",
    val category: String = "", val note: String = "", val receiptMediaId: String = "")
data class State(val accounts: List<Account> = emptyList(), val transactions: List<Transaction> = emptyList(),
    val month: YearMonth = YearMonth.now(), val summary: List<Summary> = emptyList(),
    val breakdown: List<Pair<String, Long>> = emptyList(), val media: Map<String, File> = emptyMap(),
    val form: Form = Form(), val loaded: Boolean = false,
    val draftId: Long = 0, val receipt: ReceiptPhase = ReceiptPhase.Empty, val saving: Boolean = false,
    /** 账户与流水归属，空账本也必须有可校验的来源。 */
    val ledgerKey: String = "",
    /** 云端账本刷新中的状态，独立于本地快照是否可读。 */
    val refreshing: Boolean = false) {
    /** 上传失败也需要主动移除，不能静默丢失凭证。 */
    val canRecord: Boolean get() = !saving && (receipt == ReceiptPhase.Empty || receipt == ReceiptPhase.Ready)
}

enum class ReceiptPhase { Empty, Uploading, Ready, Failed }
sealed interface Intent {
    data class Edit(val value: Form) : Intent
    data class Create(val shared: Boolean) : Intent
    data class Month(val value: YearMonth) : Intent
    data class BeginRecord(val value: Form) : Intent
    data object CancelRecord : Intent
    data object ClearReceipt : Intent
    data class AttachReceipt(val uri: Uri, val draftId: Long) : Intent
    data class OpenReceipt(val id: String) : Intent
    data class RenameAccount(val id: String, val name: String) : Intent
    data class DeleteAccount(val id: String) : Intent
    data class DeleteTx(val id: String) : Intent
    data object Record : Intent
    data object Refresh : Intent
}

fun State.request(uid: String): TransactionInput {
    val from = accounts.single { it.id == form.source }
    require(from.editableBy(uid))
    val to = if (form.type == "transfer") accounts.single { it.id == form.target } else null
    if (to != null) require(to.editableBy(uid) && to.id != from.id && to.currency == from.currency)
    val amount = cents(form.amount)
    require(amount > 0)
    return TransactionInput(from.id, to?.id.orEmpty(), form.type, amount, form.category, form.note, form.receiptMediaId)
}

/** 生成聊天引用用的流水快照；账户名与币种缺失时降级为空，由引用卡隐藏空字段。 */
fun transactionQuote(tx: Transaction, accounts: Map<String, Account>): QuotedTransaction {
    val account = accounts[tx.accountId]
    return QuotedTransaction(
        id = tx.id,
        txType = tx.txType,
        category = tx.category.trim(),
        amountCents = tx.amountCents,
        currency = account?.currency.orEmpty(),
        accountName = account?.name.orEmpty(),
        toAccountName = tx.toAccountId?.let { accounts[it]?.name }.orEmpty(),
        operatorId = tx.operatorId,
        note = tx.note.trim(),
        occurredAt = tx.occurredAt,
        receiptMediaId = tx.receiptMediaId.orEmpty(),
    )
}

/** Finance 的单向状态入口。 */
class FinanceViewModel(private val api: Api, private val sync: Sync,
    private val context: Application, private val io: CoroutineDispatcher) : ScreenModel<State, Intent>(State()) {
    private var job: Job? = null
    private val owner = sync.member.value
    init {
        reload()
        perform { api.events.filter { it.type == "finance.event" }.collect { reload() } }
    }

    /** 账本内容、归属和完整性原子发布，缓存绝不继承前一次网络加载的完整标记。 */
    private fun render(accounts: List<Account>, rows: List<Transaction>, month: YearMonth, key: String, complete: Boolean) {
        val zone = ZoneId.systemDefault()
        val summary = summarize(rows, accounts, sync.member.value.uid, month, zone)
        // 预算归档尚未就绪时，仍按真实消费类型显示原始分类。
        val breakdown = if (accounts.map { it.currency }.distinct().size == 1)
            categoryTotals(rows, emptyMap(), month, zone) else emptyList()
        reduce { copy(accounts = accounts, transactions = rows, month = month, summary = summary, breakdown = breakdown,
            ledgerKey = key, loaded = complete) }
    }

    private var refreshRequest: Any? = null

    /** 仅最新读请求可以收起刷新指示器。 */
    private fun reload(): Unit {
        val request = Any()
        refreshRequest = request
        job?.cancel()
        job = perform {
            reduce { copy(refreshing = true) }
            try {
                val key = sync.member.value.key
                val archive = sync.archive()
                val cachedAccounts = archive.accounts(key).orEmpty()
                val cachedRows = archive.transactions(key).orEmpty()
                if (sync.member.value.key != key) return@perform
                render(cachedAccounts, cachedRows, state.value.month, key, complete = false)
                val read = sync.beginLedgerRead(key)
                val receipts = archive.savedReceipts(key)
                val accounts = api.accounts()
                val rows = api.transactions()
                val changes = withContext(io) {
                    val live = rows.mapTo(hashSetOf()) { it.id }
                    // 只重读本次消失的流水，批次期间若已被更正或撤销就跳过。
                    receipts.mapNotNull { receipt ->
                        if (receipt.transactionId in live) return@mapNotNull null
                        val raw = archive.read(key, receipt.section) ?: return@mapNotNull null
                        val line = codec.decodeFromString<BillLine>(raw)
                        if (line.stage != Stage.Saved || line.transaction?.id != receipt.transactionId ||
                            line.snapshot(key).section != receipt.section) return@mapNotNull null
                        line.refreshChange(key, live)
                    }
                }
                sync.saveFinanceLedger(read, accounts, rows, changes)
                if (sync.member.value.key != key) return@perform
                render(accounts, rows, state.value.month, key, complete = true)
            } finally {
                if (refreshRequest === request) reduce { copy(refreshing = false) }
            }
        }
    }

    private var upload: Job? = null

    /** 清空、换单时使旧选择器和上传回调失效。 */
    private fun resetDraft(value: Form) {
        upload?.cancel()
        upload = null
        reduce { copy(form = value, draftId = draftId + 1, receipt = ReceiptPhase.Empty) }
    }

    private fun attach(intent: Intent.AttachReceipt) {
        if (state.value.draftId != intent.draftId || state.value.saving) return
        upload?.cancel()
        reduce { copy(receipt = ReceiptPhase.Uploading, form = form.copy(receiptMediaId = "")) }
        upload = perform {
            val file = context.receiptDraft(owner.key)
            val lease = MediaUse.pin(file)
            var id = ""
            try {
                val login = requireNotNull(api.sessions.first())
                require(login.user.id == owner.uid && owner.writable && sync.member.value.key == owner.key)
                // 草稿没有持久化表单，生命周期绑定当前编辑、窗口、登录及配对四个边界。
                launch {
                    combine(sync.member, api.sessions) { who, session ->
                        who.key == owner.key && who.writable && session?.sessionId == login.sessionId &&
                            session.user.id == owner.uid
                    }.first { active -> !active }
                    this@perform.cancel()
                }
                withContext(io) {
                    file.parentFile!!.mkdirs()
                    check(file.createNewFile())
                    requireNotNull(context.contentResolver.openInputStream(intent.uri)).use { input ->
                        file.outputStream().use { out -> input.copyTo(out) }
                    }
                }
                id = api.upload(file).id
                ensureActive()
                require(id.isNotBlank() && state.value.draftId == intent.draftId)
                reduce { copy(receipt = ReceiptPhase.Ready,
                    form = form.copy(receiptMediaId = id), media = media + (id to file)) }
                // 提交失败仍可继续编辑。交接成功、换图、移除和弃稿都由取消释放本次借用。
                awaitCancellation()
            } finally {
                coroutineContext.cancelChildren()
                val failed = isActive
                reduce {
                    when {
                        media[id] == file -> copy(media = media - id,
                            receipt = if (form.receiptMediaId == id) ReceiptPhase.Empty else receipt,
                            form = if (form.receiptMediaId == id) form.copy(receiptMediaId = "") else form)
                        failed && draftId == intent.draftId && receipt == ReceiptPhase.Uploading ->
                            copy(receipt = ReceiptPhase.Failed)
                        else -> this
                    }
                }
                withContext(NonCancellable + io) { lease.use { file.delete() } }
            }
        }
    }

    override fun accept(intent: Intent) {
        val s = state.value
        when (intent) {
            is Intent.BeginRecord -> if (!s.saving) resetDraft(intent.value)
            Intent.CancelRecord -> if (!s.saving) resetDraft(Form())
            Intent.ClearReceipt -> if (!s.saving) resetDraft(s.form.copy(receiptMediaId = ""))
            is Intent.Edit -> if (!s.saving) reduce { copy(form = intent.value.copy(receiptMediaId = form.receiptMediaId)) }
            is Intent.Month -> render(s.accounts, s.transactions, intent.value, s.ledgerKey, s.loaded)
            Intent.Refresh -> reload()
            is Intent.Create -> perform {
                val balance = cents(s.form.opening.ifBlank { "0" })
                require(balance >= 0 && s.form.name.isNotBlank())
                api.account(AccountInput(s.form.name, if (intent.shared) "shared" else "personal",
                    currency = "CNY", balanceCents = balance))
                reduce { copy(form = Form()) }
                reload()
            }
            is Intent.AttachReceipt -> attach(intent)
            is Intent.OpenReceipt -> perform {
                val file = sync.cache.download(owner, DownloadFolder.Receipt, intent.id)
                reduce { copy(media = media + (intent.id to file)) }
            }
            is Intent.RenameAccount -> perform {
                api.updateAccount(intent.id, intent.name.trim())
                reload()
            }
            is Intent.DeleteAccount -> perform {
                api.deleteAccount(intent.id)
                reload()
            }
            is Intent.DeleteTx -> perform {
                api.deleteTransaction(intent.id)
                reload()
            }
            Intent.Record -> if (s.canRecord) {
                reduce { copy(saving = true) }
                perform {
                    try {
                        api.transact(s.request(sync.member.value.uid))
                        val id = s.form.receiptMediaId
                        val local = s.media[id]
                        if (local != null && s.receipt == ReceiptPhase.Ready) safely {
                            val copy = sync.cache.confirmed(owner, DownloadFolder.Receipt, id, local)
                            reduce { copy(media = media + (id to copy)) }
                        }
                        resetDraft(Form())
                        reload()
                    } finally {
                        reduce { copy(saving = false) }
                    }
                }
            }
        }
    }
}
