package com.anki.loomi.finance

import androidx.compose.runtime.Immutable
import com.anki.loomi.database.Snapshot
import com.anki.loomi.model.Membership
import com.anki.loomi.model.ScreenModel
import com.anki.loomi.model.Transaction
import com.anki.loomi.model.codec
import com.anki.loomi.sync.Sync
import java.time.Clock
import java.time.LocalDate
import java.time.YearMonth
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** 所有预算读写均经过账号、配对和现有 SQLCipher 归档边界。 */
internal interface BudgetStore {
    fun owns(key: String): Boolean
    suspend fun read(key: String): String?
    suspend fun write(row: Snapshot): Unit
    /** 仅应用本人在本配对已保存的差额批次。 */
    suspend fun corrections(key: String): List<BillLine> = emptyList()
}

/** 与导入记录共用配对锁，防止解除后在旧分区重新创建记录。 */
internal class LocalBudgetStore(private val sync: Sync) : BudgetStore {
    override fun owns(key: String): Boolean = sync.member.value.let { it.key == key && it.writable }

    override suspend fun read(key: String): String? {
        require(owns(key))
        return sync.archive().read(key, "budgets")
    }

    override suspend fun corrections(key: String): List<BillLine> {
        require(owns(key))
        return sync.archive().corrections(key).mapNotNull {
            codec.decodeFromString<BillLine>(it).takeIf { line -> line.repair != null }
        }
    }

    override suspend fun write(row: Snapshot): Unit = sync.saveBillImports(row.owner, listOf(row))
}

/** 表单输入与已保存额度分开保留。 */
@Immutable
internal data class BudgetForm(
    val total: String = "", val day: String = "1", val categories: List<Pair<String, String>> = emptyList(),
) {
    private fun amount(value: String): Long {
        require(value.matches(Regex("[0-9]{1,17}(\\.[0-9]{1,2})?")))
        return cents(value)
    }

    /** 同名分类和非整分额度均需本人修正，不隐式舍入。 */
    fun applyTo(book: BudgetBook, scope: BudgetScope, today: LocalDate): BudgetBook {
        val limits = categories.associate { (name, value) -> name.trim() to amount(value) }
        require(limits.size == categories.size)
        return book.update(scope, today, day.toInt(), amount(total), limits)
    }
}

/** 当前范围下的已保存结果和可关联流水。 */
@Immutable
internal data class BudgetState(
    val key: String = "", val choices: List<BudgetScope> = emptyList(), val scope: BudgetScope? = null,
    val form: BudgetForm = BudgetForm(), val card: BudgetCard? = null, val busy: Boolean = false,
    val error: String = "", val refunds: Map<String, String> = emptyMap(),
    val incomes: List<Transaction> = emptyList(), val expenses: List<Transaction> = emptyList(),
    val refundable: Map<String, Long> = emptyMap(), val cached: Boolean = false,
    val month: YearMonth? = null, val categories: Map<String, List<Pair<String, Long>>> = emptyMap(),
    val names: Map<String, String> = emptyMap(), val saved: Int = 0,
)

/** 账本更新、表单修改及用户确认分开处理。 */
internal sealed interface BudgetAction {
    data class Refresh(val member: Membership, val ledger: State) : BudgetAction
    /** 展示回调仅在对应账本可见时有效，暂停后立即解除。 */
    data class Visible(val key: String, val show: (String) -> Unit) : BudgetAction
    data object Hidden : BudgetAction
    data object Recheck : BudgetAction
    data class Select(val scope: BudgetScope) : BudgetAction
    data class Edit(val value: BudgetForm) : BudgetAction
    data class Link(val income: String, val expense: String) : BudgetAction
    data class Unlink(val income: String) : BudgetAction
    data object Save : BudgetAction
    data object Retry : BudgetAction
    data object Close : BudgetAction
}

/** [book] 仅包含已交付的提醒，本轮候选在展示后才并入。 */
private data class BudgetResult(val state: BudgetState, val book: BudgetBook, val hits: Set<BudgetHit>)

/** 更新账本和手动操作串行提交，确保同一阈值在重入、回落和重启时均只提示一次。 */
internal class BudgetModel(private val store: BudgetStore, private val worker: CoroutineDispatcher,
    private val clock: Clock) : ScreenModel<BudgetState, BudgetAction>(BudgetState()) {
    private val gate = Mutex()
    private var generation = 0L
    private var source: BudgetAction.Refresh? = null
    private var visible: BudgetAction.Visible? = null
    /** 本宿主已展示、尚未成功落盘的阈值，严禁带入另一账号或配对。 */
    private var unmarked = emptySet<BudgetHit>()

    override fun accept(intent: BudgetAction): Unit {
        when (intent) {
            is BudgetAction.Visible -> {
                visible = intent
                if (source?.member?.key == intent.key) accept(BudgetAction.Recheck)
                return
            }
            BudgetAction.Hidden -> {
                visible = null
                return
            }
            BudgetAction.Recheck -> Unit
            BudgetAction.Close -> {
                generation++
                unmarked = emptySet()
                source = null
                visible = null
                reduce { BudgetState() }
                return
            }
            is BudgetAction.Refresh -> {
                if (!intent.member.writable || intent.member.pair.id.isBlank()) return accept(BudgetAction.Close)
                if (state.value.key != intent.member.key) {
                    generation++
                    unmarked = emptySet()
                    reduce { BudgetState(key = intent.member.key) }
                }
                // 空账本不能从行内容推断归属，来源不一致时等待当前配对自己的快照。
                source = intent.takeIf { it.ledger.ledgerKey == it.member.key }
                if (source == null) {
                    reduce { BudgetState(key = intent.member.key) }
                    return
                }
            }
            is BudgetAction.Edit -> {
                if (!state.value.busy) reduce { copy(form = intent.value, error = "") }
                return
            }
            is BudgetAction.Select, is BudgetAction.Link, is BudgetAction.Unlink,
            BudgetAction.Save, BudgetAction.Retry -> if (state.value.busy) return
        }
        val input = source ?: return
        val session = generation
        perform {
            gate.withLock {
                if (source !== input) return@withLock
                val current = state.value
                reduce { copy(busy = true, error = "") }
                val result = try {
                    withContext(worker) { calculate(input, current, intent) }
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (failure: Exception) {
                    if (session == generation) reduce {
                        val message = when {
                            intent == BudgetAction.Save && (failure is IllegalArgumentException || failure is ArithmeticException) ->
                                "请输入正数金额，最多两位小数。起算日为 1–31，分类名不可空白或重复。"
                            intent is BudgetAction.Link -> "关联未保存，请核对金额和到账时间后重试"
                            else -> "本机预算读写失败，请重试"
                        }
                        copy(busy = false, error = message)
                    }
                    return@withLock
                }
                if (session != generation || source !== input) return@withLock
                // 业务写入已完成，后续展示或记录提醒失败也不能撤销已发布的金额和关联。
                reduce { result.state.copy(busy = true) }
                try {
                    val shown = deliver(result)
                    if (!shown && intent == BudgetAction.Save && session == generation) emit("预算已保存到本机")
                } catch (cancelled: CancellationException) {
                    throw cancelled
                } catch (_: Exception) {
                    if (session == generation && source === input) reduce {
                        copy(error = "预算已更新，提醒记录暂未保存，下次核对时自动重试")
                    }
                } finally {
                    if (session == generation && source === input) reduce { copy(busy = false) }
                }
            }
        }
    }

    /** 只展示本宿主还未提示的阈值。标记失败后重试写盘，使用下一次读取的最新业务快照。 */
    private suspend fun deliver(result: BudgetResult): Boolean {
        val (next, book, hits) = result
        val host = visible ?: return false
        if (next.cached || host.key != next.key || !store.owns(next.key)) return false
        val fresh = hits - unmarked
        if (fresh.isNotEmpty()) {
            host.show(fresh.joinToString("、", prefix = "预算提醒 · ") {
                "${it.scope.label} ${it.category.ifBlank { "总额" }} ${it.percent}%"
            })
            unmarked = unmarked + fresh
        }
        val pending = unmarked
        if (pending.isNotEmpty()) {
            val session = generation
            withContext(worker) { store.write(book.delivered(pending).snapshot(next.key)) }
            if (session == generation) unmarked = emptySet()
        }
        return fresh.isNotEmpty()
    }

    /** 先落盘再发布新状态，缓存不完整时不清除历史关联。 */
    private suspend fun calculate(input: BudgetAction.Refresh, current: BudgetState,
        intent: BudgetAction): BudgetResult {
        val today = LocalDate.now(clock)
        val key = input.member.key
        val pair = input.member.pair.id
        val complete = input.ledger.loaded && input.ledger.ledgerKey == key &&
            input.ledger.accounts.all { it.coupleId == pair } && input.ledger.transactions.all { it.coupleId == pair }
        val rows = adjustedLedger(input.ledger.transactions, store.corrections(key))
        val ledger = BudgetLedger(input.member, input.ledger.accounts, rows, clock.zone)
        val book = store.read(key)?.let { codec.decodeFromString<BudgetBook>(it) } ?: BudgetBook()
        val preferred = (intent as? BudgetAction.Select)?.scope ?: current.scope
        val scope = preferred?.takeIf { it in ledger.choices } ?: ledger.choices.firstOrNull()
        val changed = when (intent) {
            BudgetAction.Save -> current.form.applyTo(book, requireNotNull(scope), today)
            is BudgetAction.Link -> ledger.link(book, intent.income, intent.expense)
            is BudgetAction.Unlink -> book.unlink(intent.income)
            is BudgetAction.Refresh, is BudgetAction.Select, BudgetAction.Retry, BudgetAction.Recheck -> book
            BudgetAction.Close, is BudgetAction.Edit, is BudgetAction.Visible, BudgetAction.Hidden ->
                error("界面事件无需写入")
        }
        val report = ledger.evaluate(changed, today)
        val updated = if (complete) report.updated else changed
        val plan = updated.plans.find { it.scope == scope }
        val limits = plan?.terms?.lastOrNull()?.limits.orEmpty()
        val form = when {
            current.scope == scope && intent != BudgetAction.Save -> current.form
            plan == null -> BudgetForm()
            else -> BudgetForm(money(limits.getValue("")), plan.day.toString(),
                limits.filterKeys(String::isNotEmpty).map { it.key to money(it.value) })
        }
        val incomes = scope?.let { ledger.candidates(it, "income", today) }.orEmpty()
        val expenses = scope?.let { ledger.candidates(it, "expense", today) }.orEmpty()
        val remaining = expenses.associate { it.id to it.amountCents }.toMutableMap()
        for (income in incomes) {
            val id = updated.refunds[income.id] ?: continue
            remaining[id]?.let { remaining[id] = it - income.amountCents }
        }
        val currencies = input.ledger.accounts.associate { it.id to it.currency }
        val byCurrency = rows.groupBy { currencies[it.accountId] }.mapNotNull { (unit, group) ->
            if (unit.isNullOrBlank()) return@mapNotNull null
            val totals = categoryTotals(group, report.returned, input.ledger.month, clock.zone)
            if (totals.isEmpty()) null else unit to totals
        }.toMap()
        val result = BudgetState(key, ledger.choices, scope, form, report.cards[scope],
            refunds = updated.refunds, incomes = incomes, expenses = expenses,
            refundable = remaining, cached = !complete, month = input.ledger.month,
            categories = byCurrency, saved = current.saved + if (intent == BudgetAction.Save) 1 else 0,
            names = input.ledger.accounts.associate { it.id to it.name })
        if (updated != book) store.write(updated.snapshot(key))
        return BudgetResult(result, updated, if (complete) report.fresh else emptySet())
    }
}
