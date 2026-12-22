package com.anki.loomi.finance

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.compose.material.icons.rounded.DeleteOutline
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent as PlatformIntent
import android.content.IntentFilter
import android.os.Build
import android.widget.Toast
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.anki.loomi.designsystem.*
import com.anki.loomi.model.CommandForm
import com.anki.loomi.model.Membership
import com.anki.loomi.model.Transaction
import com.anki.loomi.model.ledgerTime
import java.math.BigInteger
import org.koin.compose.viewmodel.koinViewModel

/** 在账本可见期间随流水变化核对阈值，面板关闭后仍可收到本机合并提示。 */
@Composable
internal fun MonitorBudgets(ledger: State, member: Membership, onDateChange: () -> Unit): Unit {
    val model = koinViewModel<BudgetModel>()
    DisposableEffect(model, member.key, member.writable) {
        onDispose { model.accept(BudgetAction.Close) }
    }
    BudgetVisibility(member) { action ->
        model.accept(action)
        if (action == BudgetAction.Recheck || action is BudgetAction.Visible) onDateChange()
    }
    LaunchedEffect(member.key, member.writable, ledger.accounts, ledger.transactions, ledger.loaded, ledger.ledgerKey, ledger.month) {
        model.accept(BudgetAction.Refresh(member, ledger))
    }
    Notices(model.effects)
}

/** 仅前台账本接收日期变化。系统暂停期间跨过的月界在恢复时补算。 */
@Composable
internal fun BudgetVisibility(member: Membership, send: (BudgetAction) -> Unit): Unit {
    val app = LocalContext.current.applicationContext
    val dispatch by rememberUpdatedState(send)
    LifecycleResumeEffect(member.key, member.writable) {
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(context: Context, intent: PlatformIntent): Unit = dispatch(BudgetAction.Recheck)
        }
        val dates = IntentFilter(PlatformIntent.ACTION_DATE_CHANGED).apply {
            addAction(PlatformIntent.ACTION_TIME_CHANGED)
            addAction(PlatformIntent.ACTION_TIMEZONE_CHANGED)
        }
        // 均为受系统保护的广播，旧版系统只使用平台接口。
        if (Build.VERSION.SDK_INT >= 33) app.registerReceiver(receiver, dates, Context.RECEIVER_NOT_EXPORTED)
        else app.registerReceiver(receiver, dates)
        dispatch(BudgetAction.Visible(member.key) { message ->
            Toast.makeText(app, message, Toast.LENGTH_SHORT).show()
        })
        onPauseOrDispose {
            dispatch(BudgetAction.Hidden)
            app.unregisterReceiver(receiver)
        }
    }
}

/** 与账本共享同一宿主的屏幕模型，切换配对立即隐藏旧数据。 */
@Composable
internal fun BudgetRoute(close: () -> Unit): Unit {
    val model = koinViewModel<BudgetModel>()
    val state by model.state.collectAsStateWithLifecycle()
    LaunchedEffect(model) { model.accept(BudgetAction.Recheck) }
    if (state.key == LocalMember.current.key) BudgetSheet(state, close, model::accept)
}

private fun BigInteger.moneyText(): String = toBigDecimal(2).toPlainString()

/** 本机预算明细与表单，主操作固定在键盘上方。 */
@Composable
internal fun BudgetSheet(s: BudgetState, close: () -> Unit, send: (BudgetAction) -> Unit): Unit {
    var advanced by remember(s.key, s.scope) { mutableStateOf(false) }
    var linking by remember(s.key, s.scope) { mutableStateOf(false) }
    val back: () -> Unit = { linking = false }
    FluentSheet(if (linking) "关联退款" else "预算", close, Modifier.testTag("budget.sheet"),
        sheetGesturesEnabled = false, onBack = back.takeIf { linking }) {
        Column(Modifier.fillMaxWidth().fillMaxHeight(.86f).imePadding(), Arrangement.spacedBy(10.dp)) {
            Muted(if (s.cached) "仅本机 · 按缓存流水估算" else "仅本机 · 设置与提醒不共享")
            if (s.error.isNotBlank()) Text(s.error, Modifier.testTag("budget.error"))
            if (linking) {
                RefundPicker(s, back, send)
                return@Column
            }
            if (s.scope == null) {
                if (s.error.isNotEmpty()) Action("重试", "budget.retry") { send(BudgetAction.Retry) }
                else Muted(if (s.busy) "正在读取预算…" else "请先创建个人或共同账户")
                return@Column
            }
            val form = s.form
            fun edit(value: BudgetForm) = send(BudgetAction.Edit(value))
            Actions {
                for (choice in s.choices) {
                    FluentChip(choice.label, choice == s.scope, onClick = { send(BudgetAction.Select(choice)) },
                        enabled = !s.busy, tag = "budget.scope.${choice.shared}.${choice.currency}")
                }
            }
            key(s.scope) {
                LazyColumn(Modifier.weight(1f).fillMaxWidth().testTag("budget.list"),
                    verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    val card = s.card
                    if (card != null) {
                        item { Muted("${card.start} 至 ${card.end}") }
                        items(card.lines, key = { "line.${it.category}" }) { line ->
                            val label = line.category.ifBlank { "总额" }
                            val tag = if (line.category.isBlank()) "budget.result" else "budget.result.${line.category}"
                            FluentListRow("$label · 剩余 ${line.remaining.moneyText()}", tag = tag,
                                subtitle = "额度 ${money(line.limit)} · 结转 ${line.carry.moneyText()} · 已用 ${line.spent.moneyText()}")
                            if (line.carryRefund.signum() > 0) {
                                Muted("历史退款 +${line.carryRefund.moneyText()}，结转由 " +
                                    "${(line.carry - line.carryRefund).moneyText()} 变为 ${line.carry.moneyText()}")
                            }
                            if (line.currentRefund.signum() > 0) Muted("本期已回冲 ${line.currentRefund.moneyText()}")
                        }
                        item { FluentListRow("关联退款", tag = "budget.refunds", showChevron = true, enabled = !s.busy) { linking = true } }
                    }
                    item {
                        FluentInput("每期总额 · ${s.scope.currency}", form.total, Modifier.testTag("budget.total")) {
                            edit(form.copy(total = it))
                        }
                        Muted("从本期起算，结余和超支自动顺延。达到 80% 和 100% 时在账本提醒。")
                    }
                    item {
                        FluentListRow(if (advanced) "收起设置" else "发薪日与分类", tag = "budget.more", showChevron = !advanced) { advanced = !advanced }
                    }
                    if (advanced) {
                        item {
                            FluentInput("每月起算日", form.day, Modifier.testTag("budget.day")) { edit(form.copy(day = it)) }
                            Muted("1 为自然月，短月取月底。改动后按新日期重算历史结转。")
                            Muted("分类名与支出一致，空白分类按「其他」。分类单独结转。")
                        }
                        items(form.categories.size) { index ->
                            val (name, limit) = form.categories[index]
                            fun replace(value: Pair<String, String>) {
                                edit(form.copy(categories = form.categories.toMutableList().apply { set(index, value) }))
                            }
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                FluentInput("分类", name, Modifier.weight(1f).testTag("budget.name.$index")) { replace(it to limit) }
                                FluentMoreMenu(listOf(FluentMenuItem("移除分类", "budget.remove.$index", Icons.Rounded.DeleteOutline,
                                    destructive = true) {
                                    edit(form.copy(categories = form.categories.filterIndexed { i, _ -> i != index }))
                                }), tag = "budget.category.menu.$index", label = "分类操作", enabled = !s.busy)
                            }
                            FluentInput("每期额度", limit, Modifier.testTag("budget.limit.$index")) { replace(name to it) }
                        }
                        item {
                            FluentListRow("添加分类", leadingIcon = Icons.Rounded.Add, tag = "budget.add", enabled = !s.busy) {
                                edit(form.copy(categories = form.categories + ("" to "")))
                            }
                        }
                    }
                }
            }
            FluentButton("保存预算", ButtonStyle.Primary, Modifier.fillMaxWidth().heightIn(min = 48.dp)
                .testTag("budget.save"), enabled = !s.busy) { send(BudgetAction.Save) }
        }
    }
}

/** 两笔都由本人挑选，确认前展示日期、原消费与到账金额。 */
@Composable
internal fun RefundPicker(s: BudgetState, back: () -> Unit, send: (BudgetAction) -> Unit): Unit {
    var received by remember { mutableStateOf<Transaction?>(null) }
    var original by remember { mutableStateOf<Transaction?>(null) }
    val income = received
    val expense = original
    LaunchedEffect(s.refunds, income, expense) {
        if (income != null && expense != null && s.refunds[income.id] == expense.id) back()
    }
    fun description(tx: Transaction): String =
        "${s.names[tx.accountId].orEmpty()} · ${tx.occurredAt.ledgerTime()} · ${tx.category} ${money(tx.amountCents)} ${tx.note} · 尾号 ${tx.id.takeLast(6)}"
    Muted("${s.scope?.label} · 退款冲回原消费期，到账流水不变。")
    key(income, expense) {
        LazyColumn(Modifier.fillMaxWidth().testTag("budget.refund.list"), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            if (income == null) {
                item { Heading(if (s.incomes.isEmpty()) "请先记一笔退款收入" else "选择实际到账收入") }
                items(s.incomes, key = { it.id }) { row ->
                    val id = s.refunds[row.id]
                    if (id == null) {
                        FluentListRow(description(row), tag = "budget.income.${row.id}", showChevron = true,
                            enabled = !s.busy) { received = row }
                    } else {
                        val linked = s.expenses.find { it.id == id }
                        FluentListRow(description(row), subtitle = linked?.let { "已关联 ${description(it)}" },
                            tag = "budget.income.linked.${row.id}", trailing = {
                                FluentMoreMenu(listOf(FluentMenuItem("解除关联", "budget.unlink.${row.id}") {
                                    send(BudgetAction.Unlink(row.id))
                                }), tag = "budget.income.menu.${row.id}", label = "退款操作", enabled = !s.busy)
                            })
                    }
                }
            } else if (expense == null) {
                item {
                    Text("到账 ${description(income)}")
                    Muted("选择原消费，仅可关联到账前且剩余可退金额充足的支出。")
                }
                items(s.expenses, key = { it.id }) { row ->
                    val left = s.refundable.getValue(row.id)
                    FluentListRow(description(row), subtitle = "可退 ${money(left)}", tag = "budget.expense.${row.id}",
                        enabled = !s.busy && row.occurredAt <= income.occurredAt && left >= income.amountCents,
                        showChevron = true) { original = row }
                }
            } else {
                item {
                    Text("原消费 ${description(expense)}")
                    Text("到账 ${description(income)}")
                    val left = s.refundable[expense.id] ?: 0L
                    val valid = income in s.incomes && expense in s.expenses && income.amountCents <= left
                    if (valid) Muted("确认后从原消费扣减 ${money(income.amountCents)}，剩余可退 ${money(left - income.amountCents)}。")
                    else Muted("原单或到账已变化，请重新选择。")
                    FluentButton("确认关联", ButtonStyle.Primary, Modifier.testTag("budget.confirm"),
                        enabled = !s.busy && valid) { send(BudgetAction.Link(income.id, expense.id)) }
                    FluentListRow("重新选择", tag = "budget.reselect", enabled = !s.busy) { original = null; received = null }
                }
            }
        }
    }
}

/** 首次设置预览。 */
@Preview
@Composable
private fun BudgetPreview(): Unit {
    val scope = BudgetScope(false, "CNY")
    FluentGlassTheme { BudgetSheet(BudgetState(scope = scope, choices = listOf(scope)), {}, {}) }
}

/** 使用原账本的范围、币种、结转和退款表单。无法唯一确定账户范围时先选择。 */
@Composable
fun BudgetCommandRoute(seed: CommandForm.Budget, finish: (Boolean) -> Unit): Unit {
    val member = LocalMember.current
    val ledger by koinViewModel<FinanceViewModel>().state.collectAsStateWithLifecycle()
    MonitorBudgets(ledger, member) {}
    val model = koinViewModel<BudgetModel>()
    val state by model.state.collectAsStateWithLifecycle()
    var prepared by remember(seed) { mutableStateOf(false) }
    var choice by remember(seed) { mutableStateOf<BudgetScope?>(null) }
    val options = remember(seed, state.choices) {
        state.choices.filter { seed.shared == null || it.shared == seed.shared }
    }
    val selected = choice ?: options.singleOrNull()
    val close = { if (!state.busy) finish(false) }
    LaunchedEffect(state, selected, prepared) {
        if (state.key != member.key || state.busy) return@LaunchedEffect
        when {
            state.saved > 0 -> finish(true)
            prepared || selected == null || selected !in options -> Unit
            selected != state.scope -> model.accept(BudgetAction.Select(selected))
            else -> {
                if (seed.total.isNotBlank()) model.accept(BudgetAction.Edit(state.form.copy(total = seed.total)))
                prepared = true
            }
        }
    }
    if (prepared && state.key == member.key) BudgetSheet(state, close, model::accept)
    else FluentSheet("核对预算范围", close, Modifier.testTag("bot.budget")) {
        if (state.key != member.key || state.busy) Muted("正在读取本机预算…")
        else {
            if (state.error.isNotEmpty()) Action("重试", "bot.budget.retry") { model.accept(BudgetAction.Retry) }
            if (options.isEmpty()) Muted("请先在账本建立对应账户")
            options.forEach { scope ->
                FluentChip(scope.label, choice == scope, onClick = { choice = scope }, tag = "bot.budget." + scope.label)
            }
        }
    }
}
