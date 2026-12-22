package com.anki.loomi.finance

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.anki.loomi.designsystem.*
import com.anki.loomi.model.Account
import com.anki.loomi.model.Membership
import org.koin.compose.viewmodel.koinViewModel

/** 账本前台共用日期变化监听，关闭页面或更换身份时清空旧内容。 */
@Composable
internal fun MonitorLedger(ledger: State, member: Membership): Unit {
    val model = koinViewModel<CycleModel>()
    val cycles by model.state.collectAsStateWithLifecycle()
    val context = LocalContext.current.applicationContext
    MonitorBudgets(ledger, member) { model.accept(CycleAction.Recheck) }
    DisposableEffect(model, member.key, member.writable) {
        onDispose { model.accept(CycleAction.Clear) }
    }
    LaunchedEffect(member.key, member.writable, ledger.ledgerKey, ledger.accounts) {
        model.accept(CycleAction.Refresh(member, ledger))
    }
    LaunchedEffect(cycles.key, cycles.rules.isNotEmpty()) {
        if (cycles.rules.isNotEmpty() && member.key == cycles.key && member.writable) scheduleCycles(context)
    }
    Notices(model.effects)
}

/** 重新打开面板时同步最近的后台补算结果。 */
@Composable
internal fun CycleRoute(close: () -> Unit): Unit {
    val model = koinViewModel<CycleModel>()
    val state by model.state.collectAsStateWithLifecycle()
    LaunchedEffect(model) { model.accept(CycleAction.Recheck) }
    if (state.key == LocalMember.current.key) CycleSheet(state, close, model::accept)
    else FluentSheet("周期账单", close) { Muted("正在等待当前配对的账本，请稍后重试") }
}

/** 无规则时直接填写首条，已有规则时先核对待办。 */
@Composable
internal fun CycleSheet(s: CycleState, close: () -> Unit, send: (CycleAction) -> Unit): Unit {
    val title = when {
        s.editing != null -> "只改本次"
        s.form != null -> "新建周期账单"
        else -> "周期账单 · ${s.count} 笔待核对"
    }
    val onBack: (() -> Unit)? = if (s.form != null && s.rules.isNotEmpty()) {
        { send(CycleAction.Back) }
    } else null
    val dismiss: () -> Unit = { if (!s.busy || onBack == null) close() }
    FluentSheet(title, dismiss, Modifier.testTag("cycle.sheet"), sheetGesturesEnabled = false, onBack = onBack) {
        Column(Modifier.fillMaxWidth().fillMaxHeight(.86f).imePadding(), Arrangement.spacedBy(10.dp)) {
            Muted("仅本机 · 到期只生成本人草稿。后台可能延迟，打开账本会补算。")
            if (s.error.isNotEmpty()) Text(s.error, Modifier.testTag("cycle.error"))
            when {
                !s.ready -> if (s.busy) Muted("正在读取…")
                    else Action("重新读取", "cycle.retry") { send(CycleAction.Recheck) }
                s.form != null -> CycleEditor(s, s.form, send)
                else -> {
                    LazyColumn(Modifier.weight(1f).testTag("cycle.list"),
                        verticalArrangement = Arrangement.spacedBy(12.dp)) {
                        for (rule in s.rules) {
                            item(key = rule.id) { RuleSummary(rule, s, send) }
                            items(rule.pending, key = { "${rule.id}.${it.number}" }) { draft ->
                                CyclePreview(s, rule, draft, send)
                            }
                        }
                    }
                    if (s.accounts.isEmpty()) Muted("请先创建个人或共同账户")
                    else FluentButton("新建周期账单", ButtonStyle.Primary,
                        Modifier.fillMaxWidth().testTag("cycle.new"), enabled = !s.busy) { send(CycleAction.New) }
                }
            }
        }
    }
}

/** 新规则和本次修改共用字段。修改草稿时隐藏起始日和周期。 */
@Composable
private fun ColumnScope.CycleEditor(s: CycleState, form: CycleForm, send: (CycleAction) -> Unit): Unit {
    fun edit(value: CycleForm): Unit = send(CycleAction.Change(value))
    Column(Modifier.weight(1f).verticalScroll(rememberScrollState()), Arrangement.spacedBy(8.dp)) {
        FluentInput("名称，如房租、会员或工资", form.name, Modifier.testTag("cycle.name")) {
            edit(form.copy(name = it))
        }
        FluentInput("金额", form.amount, Modifier.testTag("cycle.amount")) { edit(form.copy(amount = it)) }
        Actions {
            for (income in listOf(false, true)) {
                FluentChip(if (income) "收入" else "支出", income == form.income,
                    onClick = { edit(form.copy(income = income)) }, tag = "cycle.income.$income")
            }
        }
        if (s.editing == null) {
            Actions {
                for (frequency in Frequency.entries) {
                    FluentChip(frequency.label, frequency == form.frequency,
                        onClick = { edit(form.copy(frequency = frequency)) }, tag = "cycle.frequency.$frequency")
                }
            }
            FluentInput("首期日期（年-月-日）", form.anchor, Modifier.testTag("cycle.anchor")) {
                edit(form.copy(anchor = it))
            }
            Muted("按设备当地日期，短月取月底。从首期补齐至今天，暂停期间不补。")
        } else Muted("仅修改 ${form.anchor} 的草稿，后续各期保持不变。")
        Actions {
            for (account in s.accounts) {
                FluentChip("${account.name} · ${account.currency}", form.accountId == account.id,
                    onClick = { edit(form.copy(accountId = account.id)) }, tag = "cycle.account.${account.id}")
            }
        }
        FluentInput("分类（选填）", form.category, Modifier.testTag("cycle.category")) {
            edit(form.copy(category = it))
        }
        Muted("确认入账后，个人账和共同账的流水均双方可见。")
    }
    FluentButton(if (s.editing == null) "保存规则" else "保存本次草稿", ButtonStyle.Primary,
        Modifier.fillMaxWidth().testTag("cycle.save"), enabled = !s.busy) { send(CycleAction.Save) }
}

/** 暂停保留已有草稿。消除待办后才允许删除规则。 */
@Composable
private fun RuleSummary(rule: CycleRule, s: CycleState, send: (CycleAction) -> Unit): Unit {
    val busy = s.busy
    val deferred = rule.deferred.isNotEmpty() || (!rule.paused && rule.date(rule.next) <= s.today)
    val template = rule.template
    var deleting by remember(rule.id) { mutableStateOf(false) }
    val status = when {
        rule.paused && deferred -> "已暂停 · 恢复后继续补算暂停前的账单"
        rule.paused -> "已暂停 · 恢复时从当天起算"
        deferred -> "尚有到期账单，处理已有草稿后继续补算"
        else -> "下期 ${rule.date(rule.next)}"
    }
    val canRemove = rule.pending.isEmpty() && !deferred
    FluentListRow(template.name,
        subtitle = "${rule.frequency.label} · ${template.direction} ${template.currency} ${money(template.amount)}\n$status",
        tag = "cycle.rule.${rule.id}", trailing = {
            FluentMoreMenu(buildList {
                add(FluentMenuItem(if (rule.paused) "恢复" else "暂停", "cycle.pause.${rule.id}") {
                    send(CycleAction.Pause(rule.id, !rule.paused))
                })
                if (canRemove) add(FluentMenuItem("删除规则", "cycle.remove.${rule.id}", destructive = true) { deleting = true })
            }, tag = "cycle.menu.${rule.id}", label = "规则操作", enabled = !busy)
        })
    if (deleting && canRemove) {
        AlertDialog(
            onDismissRequest = { deleting = false },
            title = { Heading("删除周期规则？") },
            text = { Text(template.name) },
            dismissButton = { FluentButton("取消", ButtonStyle.Ghost, Modifier.testTag("cycle.keep.${rule.id}")) { deleting = false } },
            confirmButton = {
                FluentButton("确认删除规则", ButtonStyle.Danger, Modifier.testTag("cycle.remove.confirm.${rule.id}"),
                    enabled = !busy) {
                    deleting = false
                    send(CycleAction.Remove(rule.id))
                }
            },
        )
    }
}

/** 入账按钮旁始终展示本次字段，缺账户或结果不确定时不允许直接提交。 */
@Composable
private fun CyclePreview(s: CycleState, rule: CycleRule, draft: CycleDraft, send: (CycleAction) -> Unit): Unit {
    val value = rule.values(draft)
    val target = s.target(value)
    val suffix = "${rule.id}.${draft.number}"
    val item = remember(rule.id, draft) { CycleItem(rule.id, draft) }
    val account = when (target?.poolType) {
        "personal" -> "个人账 · ${target.name}"
        "shared" -> "共同账 · ${target.name}"
        else -> "原账户不可用，请只改本次"
    }
    val due = rule.date(draft.number)
    val uncertain = draft.stage == Stage.Uncertain
    FluentListRow("$due · ${value.name} · ${value.category}",
        subtitle = "$account · ${value.direction} ${value.currency} ${money(value.amount)}",
        tag = "cycle.preview.$suffix", trailing = {
            val items = if (uncertain) listOf(
                FluentMenuItem("已入账，移除草稿", "cycle.skip.$suffix") { send(CycleAction.Skip(item)) },
                FluentMenuItem("确认未入账，恢复", "cycle.reopen.$suffix") { send(CycleAction.Reopen(item)) },
            ) else listOf(
                FluentMenuItem("确认入账", "cycle.confirm.$suffix", enabled = target != null && due <= s.today) {
                    send(CycleAction.Confirm(item))
                },
                FluentMenuItem("只改本次", "cycle.edit.$suffix") { send(CycleAction.Edit(item)) },
                FluentMenuItem("跳过", "cycle.skip.$suffix") { send(CycleAction.Skip(item)) },
            )
            FluentMoreMenu(items, tag = "cycle.draft.menu.$suffix", label = "草稿操作", enabled = !s.busy)
        })
    Muted("确认入账后双方可见", Modifier.testTag("cycle.visibility.$suffix"))
    if (uncertain) Muted("结果待核对。请先到在线账本核对流水，再选择是否恢复草稿。")
    else {
        if (due > s.today) Muted("当地日期尚未到期，$due 起可确认入账", Modifier.testTag("cycle.early.$suffix"))
        if (draft.stage == Stage.Failed) Muted("入账失败，核对账户和金额后可重试。")
    }
}

@Preview
@Composable
private fun CycleSheetPreview(): Unit {
    FluentGlassTheme {
        CycleSheet(CycleState(accounts = listOf(Account("a", name = "现金", currency = "CNY")),
            form = CycleForm("房租", "1000", accountId = "a", anchor = "2026-01-31"), ready = true), {}) {}
    }
}
