package com.anki.loomi.finance

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.anki.loomi.designsystem.*
import com.anki.loomi.model.ledgerTime
import org.koin.compose.viewmodel.koinViewModel

/** 复用账本正在监听的预算模型，关闭对账不清空退款关联。 */
@Composable
internal fun ReconcileRoute(close: () -> Unit, files: () -> Unit): Unit {
    val model = koinViewModel<BudgetModel>()
    val state by model.state.collectAsStateWithLifecycle()
    LaunchedEffect(model) { model.accept(BudgetAction.Recheck) }
    if (state.key == LocalMember.current.key) ReconcileSheet(state, close, files, model::accept)
}

/** 先选账户范围，再由本人选择退款与原单。文件核对另走导入的权限和回执流程。 */
@Composable
internal fun ReconcileSheet(s: BudgetState, close: () -> Unit, files: () -> Unit, send: (BudgetAction) -> Unit): Unit {
    var linking by remember(s.key, s.scope) { mutableStateOf(false) }
    val back = { if (linking) linking = false else close() }
    FluentSheet("对账", back, Modifier.testTag("reconcile.sheet"), sheetGesturesEnabled = false) {
        Column(Modifier.fillMaxWidth().fillMaxHeight(.82f), Arrangement.spacedBy(10.dp)) {
            if (s.error.isNotEmpty()) {
                Text(s.error)
                Action("重试", "reconcile.retry", !s.busy) { send(BudgetAction.Retry) }
            }
            if (linking) {
                RefundPicker(s, back, send)
                return@Column
            }
            LazyColumn(Modifier.weight(1f).fillMaxWidth().testTag("reconcile.list"),
                verticalArrangement = Arrangement.spacedBy(10.dp)) {
                item {
                    Muted("仅本机核对 · 退款回冲原消费月，收支保留实际到账日。")
                    if (s.cached) Muted("当前使用缓存，请联网刷新后再核对。")
                    Actions {
                        for (scope in s.choices) Action((if (scope == s.scope) "✓ " else "") + scope.label,
                            "reconcile.scope.${scope.shared}.${scope.currency}", !s.busy) { send(BudgetAction.Select(scope)) }
                    }
                    Heading("退款关联")
                    Muted("仅关联已到账的收入，每笔收入只用一次。同一原单可分多次退。")
                    Action("关联或解绑退款", "reconcile.refunds", s.scope != null && !s.busy) { linking = true }
                }
                itemsIndexed(s.expenses, key = { _, row -> row.id }) { _, row ->
                    val left = s.refundable.getValue(row.id)
                    Text("${row.occurredAt.ledgerTime()} · ${s.names[row.accountId].orEmpty()} · ${row.category} ${row.note}")
                    Muted("原额 ${money(row.amountCents)} · 已退 ${money(row.amountCents - left)} · 剩余可退 ${money(left)}")
                }
            }
            FluentButton("选账单核对差额和漏记", ButtonStyle.Primary,
                Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("reconcile.files"), onClick = files)
        }
    }
}

/** 每次仅能确认预览中的一笔，列表切换账户后按新账户重新核对。 */
@Composable
internal fun ComparisonPanel(s: BillState, pick: () -> Unit, close: () -> Unit, send: (ImportAction) -> Unit): Unit {
    val item = s.correction
    val posting = item?.posting
    val grouped = remember(s.comparisons) { s.comparisons.sortedBy { it.finding.ordinal } }
    Column(Modifier.fillMaxWidth().fillMaxHeight(.86f), Arrangement.spacedBy(8.dp)) {
        if (s.busy) Muted("正在核对…")
        if (s.notice.isNotBlank()) Text(s.notice, Modifier.testTag("reconcile.notice"))
        key(item) {
            LazyColumn(Modifier.weight(1f).fillMaxWidth().testTag("reconcile.results"),
                verticalArrangement = Arrangement.spacedBy(10.dp)) {
                if (item == null) {
                    item {
                        Muted("仅本机预览 · 选择微信或支付宝 CSV、XLSX。按同一账户核对，确认前不写账本。")
                        if (s.accounts.isEmpty()) Muted("请先创建可编辑的人民币账户。")
                        Actions {
                            for (account in s.accounts) Action((if (account.id == s.account) "✓ " else "") + account.name,
                                "reconcile.account.${account.id}", !s.busy) { send(ImportAction.CompareAccount(account.id)) }
                        }
                    }
                    itemsIndexed(grouped) { index, row ->
                        HorizontalDivider()
                        ComparisonDetails(row)
                        if (row.posting != null) Action("预览修正", "reconcile.preview.$index", !s.busy) {
                            send(ImportAction.Preview(row))
                        }
                    }
                } else if (posting != null && item.account != null) {
                    item {
                        ComparisonDetails(item)
                        Heading("新增${posting.direction} ¥${money(posting.amount)}")
                        Text("${posting.time} · ${posting.category} · ${posting.merchant}")
                        val target = item.account
                        val delta = if (posting.kind == "income") posting.amount else -posting.amount
                        Text("${target.name} · 余额 ¥${money(target.balanceCents)} → ¥${money(target.balanceCents + delta)}",
                            Modifier.testTag("reconcile.balance"))
                        PillBadge("保存后双方可见", Tone.Warning)
                        Muted("原流水不变。补差与分类的关联仅在本机生效，可在账本导入记录中撤销。")
                    }
                }
            }
        }
        if (item != null) {
            Action("返回核对", "reconcile.back", !s.busy) { send(ImportAction.Back) }
            FluentButton("确认修正", ButtonStyle.Primary, Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("reconcile.confirm"),
                enabled = posting != null && !s.busy) { send(ImportAction.Correct(item)) }
        } else {
            Actions {
                Action("返回对账", "reconcile.done", onClick = close)
                Action(if (grouped.isEmpty()) "选择账单文件" else "重选文件", "reconcile.pick",
                    !s.busy && s.accounts.isNotEmpty(), pick)
            }
        }
    }
}

/** 展示来源和原流水尾号，方向和差额金额均显式标注。 */
@Composable
private fun ComparisonDetails(row: Comparison): Unit {
    val bill = row.bill
    Heading("${row.finding.label} · ${bill.merchant}")
    Text("${bill.source} · ${bill.time} · ${bill.direction} ¥${money(bill.amount)} · ${bill.status}")
    row.original?.let {
        Muted("原单尾号 ${it.id.takeLast(6)} · ${it.occurredAt.ledgerTime()} · ${it.category} ${it.note} ¥${money(it.amountCents)}")
    }
    Muted(row.reason)
    if (row.finding == Finding.Difference) row.posting?.let { Text("补${it.direction} ¥${money(it.amount)}") }
}

/** 文件核对空态。 */
@Preview
@Composable
private fun ComparisonPreview(): Unit {
    FluentGlassTheme { ComparisonPanel(BillState(), {}, {}, {}) }
}

/** 暂无流水时的入口。 */
@Preview
@Composable
private fun ReconcilePreview(): Unit {
    FluentGlassTheme { ReconcileSheet(BudgetState(), {}, {}, {}) }
}
