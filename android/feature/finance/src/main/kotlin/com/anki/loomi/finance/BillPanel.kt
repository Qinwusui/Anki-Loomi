package com.anki.loomi.finance

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Add
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.anki.loomi.designsystem.*
import com.anki.loomi.model.Account
import com.anki.loomi.model.Membership
import com.anki.loomi.model.ledgerTime
import org.koin.compose.viewmodel.koinViewModel

/** 从聊天直达本人已确认的实际导入批次，重试仍沿用原有在线权限和重复检查。 */
@Composable
fun ChatBillRoute(id: String, close: () -> Unit): Unit {
    val member = LocalMember.current
    val ledger = remember(member.key) { State(ledgerKey = member.key) }
    if (member.writable) BillRoute(ledger, member, initialBatch = id, close = close)
}

/** 系统文件选择器授予临时读取权，预览结束不保留 URI。 */
@Composable
internal fun BillRoute(ledger: State, member: Membership, reconciling: Boolean = false,
    initialBatch: String = "", backToReconcile: (() -> Unit)? = null, close: () -> Unit): Unit {
    val vm = koinViewModel<BillImportModel>()
    val state by vm.state.collectAsStateWithLifecycle()
    DisposableEffect(vm, member.key, initialBatch) {
        vm.accept(ImportAction.Open(member, ledger, reconciling, initialBatch))
        onDispose { vm.accept(ImportAction.Close) }
    }
    Notices(vm.effects)
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        if (uris.isNotEmpty() && vm.state.value.owner.key == member.key) vm.accept(ImportAction.Files(uris))
    }
    if (state.owner.key != member.key) return
    val pick = { picker.launch(arrayOf("*/*")) }
    if (reconciling) {
        ComparisonPanel(state, pick, close, backToReconcile, vm::accept)
    } else {
        BillPanel(state, pick, close, vm::accept)
    }
}

/** 长账单只创建屏幕内的行，账户、金额和保存操作固定在列表下方。 */
@Composable
internal fun BillPanel(s: BillState, pick: () -> Unit, close: () -> Unit, send: (ImportAction) -> Unit): Unit {
    val selected = remember(s.rows) { s.rows.filter { it.bill.selected } }
    val account = remember(s.accounts, s.account) { s.accounts.find { it.id == s.account } }
    val batches = remember(s.journal) { s.journal.groupBy { it.batch } }
    val lines = remember(s.journal, s.batch) { s.lines }
    val changed = s.undo
    val draft = lines.singleOrNull()?.takeIf { it.discardable }
    var discarding by remember(draft) { mutableStateOf(false) }
    val batchOverview = s.batch.isNotEmpty() && changed == null && s.checking == null
    val title = when {
        s.settings -> "通知设置"
        changed != null -> "预览撤销"
        s.checking != null -> "核对流水"
        s.batch.isNotEmpty() -> "导入批次"
        s.reviewingNotices -> "核对支付通知"
        s.rows.isNotEmpty() -> "预览账单"
        else -> "账单导入"
    }
    val canBack = !s.busy && (s.rows.isNotEmpty() || s.batch.isNotEmpty() || s.settings)
    val back: (() -> Unit)? = if (canBack) { { send(ImportAction.Back) } } else null
    FluentSheet(title, close, Modifier.testTag("import.sheet"), sheetGesturesEnabled = false, onBack = back,
        headerActions = {
            if (s.rows.isNotEmpty() && !s.reviewingNotices && s.batch.isEmpty() && s.checking == null) {
                FluentIconButton(Icons.Rounded.Add, "重选文件", "import.pick", enabled = !s.busy, onClick = pick)
            }
            if (batchOverview) {
                val options = buildList {
                    if (draft != null) add(FluentMenuItem("放弃这笔本机草稿", "import.dropChat", destructive = true) {
                        discarding = true
                    })
                    if (lines.singleOrNull()?.reconciled == true && lines.first().pending) {
                        add(FluentMenuItem("取消未完成修正，重新对账", "reconcile.drop") { send(ImportAction.DropPending) })
                    }
                    if (lines.any { it.stage == Stage.Saved && !it.existing }) {
                        add(FluentMenuItem("预览撤销", "import.undo", destructive = true) { send(ImportAction.ReviewUndo) })
                    }
                }
                if (options.isNotEmpty()) {
                    FluentMoreMenu(options, tag = "import.batch.menu", label = "批次操作", enabled = !s.busy)
                }
            }
        }) {
        Column(Modifier.fillMaxWidth().fillMaxHeight(.88f).imePadding(), verticalArrangement = Arrangement.spacedBy(8.dp)) {
            if (s.notice.isNotEmpty()) Text(s.notice, Modifier.testTag("import.notice"))
            if (s.busy) Muted(if (s.progress == 0) "正在处理…" else "已处理 ${s.progress} 笔 · 关闭可暂停")
            key(s.batch, s.rows.isNotEmpty(), changed != null, s.checking, s.settings) {
                LazyColumn(Modifier.weight(1f).fillMaxWidth().testTag("import.list"),
                    verticalArrangement = Arrangement.spacedBy(10.dp)) {
                    when {
                        s.settings -> item { PaymentSettings(s, send) }
                        changed != null -> {
                            item {
                                Heading("撤销 ${changed.size} 笔中的 ${changed.approved(s.checked).size} 笔")
                                Muted("撤销会从双方账本删除流水。已修改的项目需要单独勾选。")
                                for (target in s.accounts.filter { a -> changed.any { it.live.accountId == a.id } }) {
                                    Text("${target.name}  ¥${money(target.balanceCents)} → ¥${money(changed.balanceAfter(target, s.checked))}")
                                }
                                if (changed.isEmpty()) Muted("没有可撤销的流水，可能已删除或权限已变更。")
                            }
                            items(changed, key = { it.live.id }) { item ->
                                val tx = item.live
                                Heading("${tx.note} · ${tx.category}")
                                Text("${tx.occurredAt.ledgerTime()} · ${if (tx.txType == "income") "收入" else "支出"} ¥${money(tx.amountCents)}")
                                if (item.changed) {
                                    Muted("已修改 · 原单 ${item.line.bill.summary()}")
                                    FluentChip("也撤销此笔", tx.id in s.checked, onClick = { send(ImportAction.Changed(tx.id)) },
                                        enabled = !s.busy, tag = "import.changed.${item.line.index}")
                                }
                            }
                        }
                        s.checking != null -> {
                            val line = s.checking
                            val possible = line.linkable(s.history, s.owner, s.journal)
                            item {
                                Heading("请对照在线流水")
                                Text(line.bill.summary())
                                s.duplicate?.let { match ->
                                    Text("匹配原单 · ${match.source} · ${match.merchant} · ${match.time} · ${match.direction} ¥${money(match.amount)}")
                                }
                                if (line.stage == Stage.Uncertain) {
                                    Muted("本人录入且完全匹配的未关联流水共 ${possible.size} 笔。确认关联后可随本批撤销。")
                                }
                                Muted("结果不明时请稍后核对，重复提交会再次入账。")
                            }
                            itemsIndexed(possible, key = { _, tx -> tx.id }) { i, tx ->
                                FluentListRow("${tx.note} · ${tx.category}",
                                    subtitle = "录入于 ${tx.createdAt.ledgerTime()} · 流水尾号 ${tx.id.takeLast(6)}",
                                    tag = "import.link.$i", enabled = !s.busy, showChevron = true) { send(ImportAction.Link(tx)) }
                            }
                            item {
                                FluentListRow(if (line.reconciled) "结束核对，不再发送" else "已有该笔，跳过",
                                    tag = "import.skip", enabled = !s.busy) {
                                    send(ImportAction.Resolve(false))
                                }
                                val keep = if (s.duplicate == null) "确认未入账，允许重试" else "保留两笔，立即入账"
                                if (!line.reconciled) FluentButton(keep, ButtonStyle.Primary, Modifier.testTag("import.missing"),
                                    enabled = !s.busy) { send(ImportAction.Resolve(true)) }
                            }
                        }
                        s.batch.isNotEmpty() -> {
                            item {
                                Heading(s.accounts.find { it.id == lines.firstOrNull()?.account }?.name ?: "导入批次")
                                Text(lines.resultSummary(), Modifier.testTag("import.result"))
                                if (lines.any { it.stage == Stage.Uncertain }) Muted("连接中断或结果不明，请核对后再处理。")
                                if (lines.any { it.existing }) Muted("关联既有流水，未重复入账。请在原流水处管理。")
                                if (lines.any { it.pending } && !(lines.singleOrNull()?.reconciled == true && lines.first().pending)) {
                                    Action("只重试未完成项", "import.retry", !s.busy) { send(ImportAction.Retry) }
                                }
                            }
                            items(lines, key = { it.index }) { line ->
                                line.repair?.let { repair ->
                                    val original = repair.original
                                    if (original.id.isNotBlank()) Muted("原单 ${original.note} · ${money(original.amountCents)} → ${money(repair.source.amount)}")
                                    if (original !in s.history) Muted("原单缺失或已变化，请核对是否撤销补差。")
                                }
                                val needsCheck = line.stage == Stage.Uncertain || line.stage == Stage.Conflict
                                FluentListRow(
                                    if (line.stage == Stage.Removed) "第 ${line.index + 1} 笔已移除" else line.stage.label,
                                    subtitle = line.bill.summary(), tag = "import.check.${line.index}",
                                    enabled = !s.busy, showChevron = needsCheck,
                                    onClick = if (!needsCheck) null else { { send(ImportAction.Check(line.index)) } },
                                )
                            }
                        }
                        s.rows.isNotEmpty() -> {
                            item {
                                Heading("仅本机预览 · 共 ${s.rows.size} 笔")
                                Muted("按原时间入账。失败、关闭和无法识别的记录只供核对。更换设备后可能无法精确识别重复。")
                                Actions {
                                    FluentChip("选择正常交易", false, onClick = { send(ImportAction.Normal) },
                                        enabled = !s.busy, tag = "import.normal")
                                    FluentChip("全不选", selected.isEmpty(), onClick = { send(ImportAction.None) },
                                        enabled = !s.busy, tag = "import.none")
                                }
                                Actions {
                                    for (target in s.accounts) FluentChip(target.name, target.id == s.account,
                                        onClick = { send(ImportAction.Target(target.id)) },
                                        tag = "import.account.${target.id}", enabled = !s.busy)
                                }
                                if (s.category == null) {
                                    FluentListRow("批量改分类", tag = "import.category", enabled = !s.busy && selected.isNotEmpty(), showChevron = true) {
                                        send(ImportAction.Category(""))
                                    }
                                } else {
                                    FluentInput("选中交易的新分类", s.category, Modifier.testTag("import.input")) {
                                        send(ImportAction.Category(it))
                                    }
                                    FluentButton("应用", ButtonStyle.Primary, Modifier.testTag("import.apply"),
                                        enabled = s.category.isNotBlank()) { send(ImportAction.Apply) }
                                }
                            }
                            itemsIndexed(s.rows, key = { index, _ -> index }) { index, row ->
                                PreviewLine(index, row, s, send)
                            }
                        }
                        else -> {
                            item {
                                Heading("从微信或支付宝导入")
                                Muted("选择 CSV 或 XLSX，可多选。压缩包请先自行解压。每份最多 8 MB，每次至多 16 份、合计 5000 笔。")
                                Muted("文件只在手机上读取。确认前可核对商户、时间与金额，保存后双方可见。")
                                if (s.accounts.isEmpty()) Text("请先在账本创建可编辑的人民币账户。")
                                FluentButton("选择账单文件", ButtonStyle.Primary,
                                    Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("import.pick"),
                                    enabled = !s.busy && s.accounts.isNotEmpty(), onClick = pick)
                            }
                            item { PaymentCard(s, send) }
                            if (batches.isNotEmpty()) item { Heading("本机导入记录") }
                            items(batches.values.toList(), key = { it.first().batch }) { batch ->
                                val head = batch.first()
                                FluentListRow("${head.created.ledgerTime()} · ${s.accounts.find { it.id == head.account }?.name.orEmpty()}",
                                    subtitle = batch.resultSummary(), tag = "import.batch.${head.batch}", enabled = !s.busy,
                                    showChevron = true) { send(ImportAction.Batch(head.batch)) }
                            }
                        }
                    }
                }
            }
            when {
                changed != null -> {
                    FluentButton("确认撤销 ${changed.approved(s.checked).size} 笔", ButtonStyle.Danger,
                        Modifier.fillMaxWidth().testTag("import.confirmUndo"), enabled = !s.busy && changed.approved(s.checked).isNotEmpty()) {
                        send(ImportAction.Undo)
                    }
                }
                s.batch.isEmpty() && s.rows.isNotEmpty() -> {
                    val income = remember(selected) { selected.sumOf { if (it.bill.kind == "income") it.bill.amount else 0L } }
                    val expense = remember(selected) { selected.sumOf { if (it.bill.kind == "expense") it.bill.amount else 0L } }
                    HorizontalDivider()
                    PillBadge("${account?.name ?: "请选择账户"} · 保存后双方可见", Tone.Warning)
                    Text("已选 ${selected.size} 笔 · 收入 ¥${money(income)} · 支出 ¥${money(expense)}", Modifier.testTag("import.total"))
                    FluentButton("确认保存", ButtonStyle.Primary, Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("import.save"),
                        enabled = selected.isNotEmpty() && account != null && !s.busy && s.category == null) { send(ImportAction.Save) }
                }
            }
        }
    }
    if (discarding && batchOverview && draft != null) {
        AlertDialog(
            onDismissRequest = { discarding = false },
            title = { Heading("放弃这笔本机草稿？") },
            text = { Text("确认后删除草稿和引用。") },
            dismissButton = { FluentButton("取消", ButtonStyle.Ghost, Modifier.testTag("import.dropChat.cancel")) { discarding = false } },
            confirmButton = {
                FluentButton("确认放弃", ButtonStyle.Danger, Modifier.testTag("import.dropChat.confirm"), enabled = !s.busy) {
                    discarding = false
                    send(ImportAction.DropChat(draft))
                }
            },
        )
    }
}

/** 逐笔核对重复项，保留两笔必须显式操作。 */
@Composable
private fun PreviewLine(index: Int, row: BillReview, s: BillState, send: (ImportAction) -> Unit) {
    val bill = row.bill
    val original = row.match
    var expanded by remember(row.match) { mutableStateOf(false) }
    HorizontalDivider()
    val options = buildList {
        if (s.reviewingNotices) add(FluentMenuItem("跳过并移除草稿", "payments.skip.$index", destructive = true) {
            send(ImportAction.SkipNotice(bill.digest))
        })
        if (row.candidate != null) add(FluentMenuItem(if (row.linked) "解除关联" else "关联通知，保存后合为一笔",
            "payments.pair.$index") { send(ImportAction.PairNotice(index)) })
        if (bill.selectable && original != null) {
            add(FluentMenuItem(if (expanded) "收起原单" else "查看原单", "import.original.$index") { expanded = !expanded })
        }
    }
    FluentListRow(
        "${index + 1} · ${bill.merchant.ifEmpty { "未提供商户" }} · ${bill.direction} ¥${money(bill.amount)}",
        subtitle = "${bill.source} · ${bill.time} · ${bill.category} · ${bill.status}",
        badgeText = if (bill.selected) "已选" else null,
        tag = "import.toggle.$index", enabled = !s.busy,
        onClick = if (!bill.selectable) null else { { send(ImportAction.Toggle(index)) } },
        trailing = if (options.isEmpty()) null else {
            { FluentMoreMenu(options, tag = "import.line.menu.$index", label = "账单行操作", enabled = !s.busy) }
        },
    )
    row.candidate?.let { Muted("可能是同一笔 · ${it.summary()}") }
    if (bill.problem.isNotEmpty()) Muted(bill.problem)
    if (bill.special) Muted("特殊交易 · 手动选择将按原收支方向记账")
    if (original != null) {
        PillBadge(if (original.exact) "同来源订单重复" else "疑似重复", Tone.Warning)
        if (!bill.selected && bill.selectable) Muted("已跳过 · 选择将保留两笔")
        if (expanded) {
            val account = s.accounts.find { it.id == original.account }?.name.orEmpty()
            Text("原单 · ${original.source} $account · ${original.merchant} · ${original.time} · ${original.category} · ${original.direction} ¥${money(original.amount)}")
        }
    }
}

private fun Bill.summary(): String = "$source $merchant · $time · $category · $direction ¥${money(amount)} · $status"

private fun List<BillLine>.resultSummary(): String = groupingBy { it.stage }.eachCount().entries
    .joinToString(" · ") { "${it.key.label} ${it.value} 笔" }

@Preview @Composable
private fun BillPreview() {
    FluentGlassTheme {
        BillPanel(BillState(accounts = listOf(Account(name = "我的钱包"))), {}, {}) {}
    }
}
