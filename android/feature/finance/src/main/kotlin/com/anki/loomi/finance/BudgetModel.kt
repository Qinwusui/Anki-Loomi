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
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext

/** 所有预算读写均经过账号、配对和现有 SQLCipher 归档边界。 */
internal interface BudgetStore {
    suspend fun read(key: String): String?
    suspend fun write(row: Snapshot): Unit
}

/** 与导入记录共用配对锁，防止解除后在旧分区重新创建记录。 */
internal class LocalBudgetStore(private val sync: Sync) : BudgetStore {
    override suspend fun read(key: String): String? {
        require(sync.member.value.key == key && sync.member.value.writable)
        return sync.archive().read(key, "budgets")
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
)

/** 账本更新、表单修改及用户确认分开处理。 */
internal sealed interface BudgetAction {
    data class Refresh(val member: Membership, val ledger: State) : BudgetAction
    data class Select(val scope: BudgetScope) : BudgetAction
    data class Edit(val value: BudgetForm) : BudgetAction
    data class Link(val income: String, val expense: String) : BudgetAction
    data class Unlink(val income: String) : BudgetAction
    data object Save : BudgetAction
    data object Retry : BudgetAction
    data object Close : BudgetAction
}

/** 更新账本和手动操作串行提交，确保同一阈值在重入、回落和重启时均只提示一次。 */
internal class BudgetModel(private val store: BudgetStore, private val worker: CoroutineDispatcher,
    private val clock: Clock) : ScreenModel<BudgetState, BudgetAction>(BudgetState()) {
    private val gate = Mutex()
    private var generation = 0L
    private var source: BudgetAction.Refresh? = null

    override fun accept(intent: BudgetAction): Unit {
        when (intent) {
            BudgetAction.Close -> {
                generation++
                source = null
                reduce { BudgetState() }
                return
            }
            is BudgetAction.Refresh -> {
                if (!intent.member.writable || intent.member.pair.id.isBlank()) return accept(BudgetAction.Close)
                source = intent
                if (state.value.key != intent.member.key) {
                    generation++
                    reduce { BudgetState(key = intent.member.key) }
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
                try {
                    val (next, hits) = withContext(worker) { calculate(input, current, intent) }
                    // 同一会话的下一次刷新会读到已落盘的标记，不能丢掉本次唯一的提醒。
                    if (session != generation) return@withLock
                    reduce { next }
                    if (hits.isNotEmpty()) {
                        emit(hits.joinToString("、", prefix = "预算提醒 · ") {
                            "${it.scope.label} ${it.category.ifBlank { "总额" }} ${it.percent}%"
                        })
                    } else if (intent == BudgetAction.Save) emit("预算已保存到本机")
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
                }
            }
        }
    }

    /** 先落盘再发布新状态，缓存不完整时不清除历史关联。 */
    private suspend fun calculate(input: BudgetAction.Refresh, current: BudgetState,
        intent: BudgetAction): Pair<BudgetState, Set<BudgetHit>> {
        val today = LocalDate.now(clock)
        val key = input.member.key
        val ledger = BudgetLedger(input.member, input.ledger.accounts, input.ledger.transactions, clock.zone)
        val book = store.read(key)?.let { codec.decodeFromString<BudgetBook>(it) } ?: BudgetBook()
        val preferred = (intent as? BudgetAction.Select)?.scope ?: current.scope
        val scope = preferred?.takeIf { it in ledger.choices } ?: ledger.choices.firstOrNull()
        val changed = when (intent) {
            BudgetAction.Save -> current.form.applyTo(book, requireNotNull(scope), today)
            is BudgetAction.Link -> ledger.link(book, intent.income, intent.expense)
            is BudgetAction.Unlink -> book.unlink(intent.income)
            is BudgetAction.Refresh, is BudgetAction.Select, BudgetAction.Retry -> book
            BudgetAction.Close, is BudgetAction.Edit -> error("表单编辑无需写入")
        }
        val report = ledger.evaluate(changed, today)
        val updated = if (input.ledger.loaded) report.updated else report.updated.copy(refunds = changed.refunds)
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
        val result = BudgetState(key, ledger.choices, scope, form, report.cards[scope],
            refunds = updated.refunds, incomes = incomes, expenses = expenses,
            refundable = remaining, cached = !input.ledger.loaded)
        if (updated != book) store.write(updated.snapshot(key))
        return result to report.fresh
    }
}
