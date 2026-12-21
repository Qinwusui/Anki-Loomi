package com.anki.loomi.finance

import androidx.compose.runtime.Immutable
import com.anki.loomi.model.Account
import com.anki.loomi.model.Membership
import com.anki.loomi.model.ScreenModel
import com.anki.loomi.model.editableBy
import com.anki.loomi.model.messageKey
import java.time.LocalDate
import java.time.format.DateTimeParseException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.withContext

/** 编辑和确认均携带用户看到的那一期。 */
@Immutable
internal data class CycleItem(val id: String, val draft: CycleDraft)

/** 草稿与可写账户按当前账号和配对一起替换。 */
@Immutable
internal data class CycleState(
    val key: String = "", val rules: List<CycleRule> = emptyList(), val accounts: List<Account> = emptyList(),
    val form: CycleForm? = null, val editing: CycleItem? = null, val error: String = "",
    val busy: Boolean = false, val ready: Boolean = false, val today: LocalDate = LocalDate.MIN,
) {
    val count: Int get() = rules.sumOf { it.pending.size }
    fun target(value: CycleValues): Account? =
        accounts.find { it.id == value.accountId && it.currency == value.currency }
}

/** 只有 Confirm 能发送请求。 */
internal sealed interface CycleAction {
    data class Refresh(val member: Membership, val ledger: State) : CycleAction
    data object Recheck : CycleAction
    data object Clear : CycleAction
    data object New : CycleAction
    data object Back : CycleAction
    data class Change(val form: CycleForm) : CycleAction
    data object Save : CycleAction
    data class Pause(val id: String, val paused: Boolean) : CycleAction
    data class Remove(val id: String) : CycleAction
    data class Edit(val item: CycleItem) : CycleAction
    data class Confirm(val item: CycleItem) : CycleAction
    data class Skip(val item: CycleItem) : CycleAction
    data class Reopen(val item: CycleItem) : CycleAction
}

/** 账本数据刷新不清空表单，账号或配对切换取消旧宿主的在途请求。 */
internal class CycleModel(private val repository: CycleRepository, private val worker: CoroutineDispatcher) :
    ScreenModel<CycleState, CycleAction>(CycleState()) {
    private var job: Job? = null
    private var queued = false

    override fun accept(intent: CycleAction): Unit {
        val s = state.value
        when (intent) {
            CycleAction.Clear -> {
                job?.cancel()
                queued = false
                reduce { CycleState() }
                return
            }
            is CycleAction.Refresh -> {
                val member = intent.member
                if (!member.writable || member.pair.id.isBlank() || member.key != intent.ledger.ledgerKey) {
                    return accept(CycleAction.Clear)
                }
                if (member.key != s.key) accept(CycleAction.Clear)
                val accounts = intent.ledger.accounts.filter {
                    it.coupleId == member.pair.id && it.editableBy(member.uid) && it.currency.isNotBlank()
                }
                reduce { copy(key = member.key, accounts = accounts) }
                return accept(CycleAction.Recheck)
            }
            CycleAction.Recheck -> {
                if (s.busy) queued = true else if (s.key.isNotEmpty()) performAction(s, intent)
                return
            }
            CycleAction.New, CycleAction.Back, is CycleAction.Change, CycleAction.Save,
            is CycleAction.Edit, is CycleAction.Pause, is CycleAction.Remove, is CycleAction.Confirm,
            is CycleAction.Skip, is CycleAction.Reopen -> if (s.busy || !s.ready) return
        }
        when (intent) {
            CycleAction.New -> reduce { copy(form = blankForm(), editing = null, error = "") }
            CycleAction.Back -> reduce { copy(form = null, editing = null, error = "") }
            is CycleAction.Change -> reduce { copy(form = intent.form, error = "") }
            is CycleAction.Edit -> {
                val item = intent.item
                val rule = s.rules.find { it.id == item.id && item.draft in it.pending } ?: return
                val value = rule.values(item.draft)
                val input = CycleForm(value.name, money(value.amount), value.category, value.income,
                    value.accountId, rule.date(item.draft.number).toString(), rule.frequency)
                reduce { copy(form = input, editing = item, error = "") }
            }
            CycleAction.Save, is CycleAction.Pause, is CycleAction.Remove, is CycleAction.Confirm,
            is CycleAction.Skip, is CycleAction.Reopen -> performAction(s, intent)
            CycleAction.Clear, is CycleAction.Refresh, CycleAction.Recheck -> error("刷新已单独处理")
        }
    }

    private fun CycleState.blankForm(): CycleForm = CycleForm(
        accountId = accounts.firstOrNull()?.id.orEmpty(), anchor = repository.today().toString())

    /** 确认后无论结果是否明确都从归档重读，不能在待核对状态直接再次提交。 */
    private fun performAction(s: CycleState, action: CycleAction): Unit {
        reduce { copy(busy = true, error = if (action == CycleAction.Recheck) error else "") }
        job = perform {
            try {
                val rules = withContext(worker) { execute(s, action) }
                val initial = !s.ready && rules.isEmpty()
                reduce {
                    val next = when {
                        action == CycleAction.Save -> null
                        initial && accounts.isNotEmpty() -> blankForm()
                        else -> form
                    }
                    copy(rules = rules, today = repository.today(), form = next, editing = if (next == null) null else editing,
                        error = if (action == CycleAction.Recheck && ready) error else "", ready = true, busy = false)
                }
                if (action is CycleAction.Confirm && rules.find { it.id == action.item.id }?.pending
                        ?.none { it.number == action.item.draft.number } == true) emit("已同步，请在账本查看")
            } catch (early: CycleNotDue) {
                // 点击时刚好切换时区，草稿未发送，保持页面可继续操作。
                reduce { copy(today = early.today, busy = false, error = "") }
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (failure: Exception) {
                val input = action == CycleAction.Save && (failure is IllegalArgumentException ||
                    failure is ArithmeticException || failure is DateTimeParseException)
                val message = when {
                    input -> "请核对名称、正数金额（最多两位小数）、账户及日期（年-月-日）"
                    action is CycleAction.Confirm -> "未能确认结果，请重新读取草稿并核对流水"
                    else -> "本机读写失败，请核对账户与存储后重试"
                }
                reduce { copy(error = message, busy = false, ready = ready && action !is CycleAction.Confirm) }
            }
            if (queued) {
                queued = false
                accept(CycleAction.Recheck)
            }
        }
    }

    private suspend fun execute(s: CycleState, action: CycleAction): List<CycleRule> = when (action) {
        CycleAction.Recheck -> repository.load(s.key)
        CycleAction.Save -> {
            val form = requireNotNull(s.form)
            val target = requireNotNull(s.accounts.find { it.id == form.accountId })
            val values = form.values(target)
            val item = s.editing
            if (item == null) {
                val date = LocalDate.parse(form.anchor.trim())
                repository.add(s.key, CycleRule(messageKey(), date.toString(), form.frequency, values), target)
            } else repository.edit(s.key, item.id, item.draft, values, target)
        }
        is CycleAction.Pause -> repository.pause(s.key, action.id, action.paused)
        is CycleAction.Remove -> repository.remove(s.key, action.id)
        is CycleAction.Skip -> repository.skip(s.key, action.item.id, action.item.draft)
        is CycleAction.Reopen -> repository.reopen(s.key, action.item.id, action.item.draft)
        is CycleAction.Confirm -> {
            val item = action.item
            val rule = s.rules.single { it.id == item.id }
            repository.confirm(s.key, item.id, item.draft, requireNotNull(s.target(rule.values(item.draft))))
        }
        is CycleAction.Edit, is CycleAction.Change, CycleAction.Back, CycleAction.New,
        is CycleAction.Refresh, CycleAction.Clear -> error("界面事件无需写入")
    }
}
