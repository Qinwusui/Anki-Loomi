package com.anki.loomi.finance

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ReceiptLong
import androidx.compose.material.icons.automirrored.rounded.Reply
import androidx.compose.material.icons.rounded.*
import androidx.compose.runtime.saveable.rememberSaveable

import androidx.compose.foundation.*
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.foundation.shape.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.anki.loomi.designsystem.*
import com.anki.loomi.model.*
import org.koin.compose.viewmodel.koinViewModel
import android.Manifest
import android.net.Uri
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.core.content.FileProvider
import androidx.compose.animation.animateColorAsState
import kotlinx.coroutines.delay
import java.io.File

/** 仅路由层依赖 ViewModel。 */
@Composable
fun FinanceRoute(
    targetTransactionId: String? = null,
    targetTransactionTick: Int = 0,
    onTransactionTargetConsumed: () -> Unit = {},
    onQuoteToChat: (QuotedTransaction) -> Unit = {},
): Unit {
    val vm = koinViewModel<FinanceViewModel>()
    val state by vm.state.collectAsStateWithLifecycle()
    Notices(vm.effects)
    MonitorLedger(state, LocalMember.current)
    // 与退款选择器共享同一份已校验快照。收支和明细仍读取原始流水。
    val local by koinViewModel<BudgetModel>().state.collectAsStateWithLifecycle()
    val sameLedger = local.key == LocalMember.current.key && local.key == state.ledgerKey && local.month == state.month
    LedgerContent(
        s = state,
        categories = local.categories.takeIf { sameLedger },
        targetTransactionId = targetTransactionId,
        targetTransactionTick = targetTransactionTick,
        onTransactionTargetConsumed = onTransactionTargetConsumed,
        onQuoteToChat = onQuoteToChat,
        send = vm::accept,
        budget = { close -> BudgetRoute(close) },
    )
}

private enum class Editor { Account, Record, EditAccount }

/** 不同币种始终单独汇总。 */
internal fun balances(accounts: List<Account>): Map<String, Long> =
    accounts.groupBy { it.currency }.mapValues { (_, rows) -> rows.sumOf { it.balanceCents } }

/** 账户选择只允许本人及共同账户，转账目标还须同币种。 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
fun FinanceScreen(
    s: State,
    targetTransactionId: String? = null,
    targetTransactionTick: Int = 0,
    onTransactionTargetConsumed: () -> Unit = {},
    onQuoteToChat: (QuotedTransaction) -> Unit = {},
    send: (Intent) -> Unit,
): Unit {
    LedgerContent(s, targetTransactionId, targetTransactionTick, onTransactionTargetConsumed, onQuoteToChat, send) {
        close -> BudgetRoute(close)
    }
}

/** 将预算面板的装配留给路由，账本仍只处理打开和返回。 */
@OptIn(ExperimentalFoundationApi::class)
@Composable
internal fun LedgerContent(
    s: State, targetTransactionId: String?, targetTransactionTick: Int, onTransactionTargetConsumed: () -> Unit,
    onQuoteToChat: (QuotedTransaction) -> Unit, send: (Intent) -> Unit,
    categories: Map<String, List<Pair<String, Long>>>? = null,
    heat: @Composable (() -> Unit) -> Unit = { close -> HeatRoute(s, close) },
    jars: @Composable (() -> Unit) -> Unit = { close -> JarRoute(s, close) },
    assets: @Composable (() -> Unit) -> Unit = { close -> AssetRoute(s, close) },
    recurring: @Composable (() -> Unit) -> Unit = { close -> CycleRoute(close) },
    reconcile: @Composable (() -> Unit, () -> Unit) -> Unit = { close, files -> ReconcileRoute(close, files) },
    budget: @Composable (() -> Unit) -> Unit,
): Unit {
    val member = LocalMember.current
    val life = LocalLifeAI.current
    val p = LocalFluentPalette.current
    val f = s.form
    val context = LocalContext.current
    val editable = remember(s.accounts, member.uid) { s.accounts.filter { it.editableBy(member.uid) } }
    val pools = remember(s.accounts, member.uid) { s.accounts.groupBy { it.pool(member.uid) } }
    // 关闭或切换配对时销毁分析会话，明细授权不进入保存状态。
    var tools by remember(member.key, member.writable) { mutableStateOf(false) }
    var cycles by remember(member.key, member.writable) { mutableStateOf(false) }
    var showingHeat by remember(member.key, member.writable) { mutableStateOf(false) }
    var showingJars by remember(member.key, member.writable) { mutableStateOf(false) }
    var showingAssets by remember(member.key, member.writable) { mutableStateOf(false) }
    var reconciling by remember(member.key, member.writable) { mutableStateOf(false) }
    var comparing by rememberSaveable(member.key, member.writable) { mutableStateOf(false) }
    var budgeting by remember(member.key, member.writable) { mutableStateOf(false) }
    var importing by rememberSaveable(member.key, member.writable) { mutableStateOf(false) }
    var analysis by remember(member.key, member.writable) { mutableStateOf(false) }
    var editor by rememberSaveable { mutableStateOf<Editor?>(null) }
    var editingAccount by remember { mutableStateOf<Account?>(null) }
    var renameText by rememberSaveable { mutableStateOf("") }
    // 只保存选中的标识，详情跟随当前配对的最新流水，删除后不会留下旧内容。
    var detailId by remember(member.key) { mutableStateOf<String?>(null) }
    var deleteTxId by rememberSaveable { mutableStateOf<String?>(null) }
    var previewReceiptId by rememberSaveable { mutableStateOf<String?>(null) }
    var pickingFor by rememberSaveable { mutableLongStateOf(-1L) }
    // 保存成功后表单才清空，失败时保留填写内容。
    LaunchedEffect(s.draftId, s.saving) {
        if (editor == Editor.Record && !s.saving && f.source.isBlank()) editor = null
    }
    val receiptPicker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (editor == Editor.Record) uri?.let { send(Intent.AttachReceipt(it, pickingFor)) }
    }
    var captureUri by rememberSaveable { mutableStateOf<Uri?>(null) }
    val takeReceipt = rememberLauncherForActivityResult(ActivityResultContracts.TakePicture()) { ok ->
        if (ok && editor == Editor.Record) captureUri?.let { send(Intent.AttachReceipt(it, pickingFor)) }
    }
    val camPerm = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) {
            val dir = File(context.cacheDir, "capture").apply { mkdirs() }
            val uri = FileProvider.getUriForFile(context, "${context.packageName}.fileprovider", File(dir, "rcp_${System.currentTimeMillis()}.jpg"))
            captureUri = uri
            takeReceipt.launch(uri)
        }
    }
    val tablet = LocalTablet.current
    val listState = rememberLazyListState()
    val detailState = rememberLazyListState()
    val bringIntoView = remember { BringIntoViewRequester() }
    var pendingTargetTxId by remember { mutableStateOf<String?>(null) }
    var highlightedTxId by remember { mutableStateOf<String?>(null) }
    LaunchedEffect(targetTransactionTick, targetTransactionId) {
        val id = targetTransactionId ?: return@LaunchedEffect
        analysis = false
        importing = false
        budgeting = false
        tools = false
        pendingTargetTxId = id
        if (editor == Editor.Record) send(Intent.CancelRecord)
        editor = null
    }
    LaunchedEffect(pendingTargetTxId, s.loaded, s.transactions) {
        val id = pendingTargetTxId ?: return@LaunchedEffect
        if (!s.loaded) return@LaunchedEffect
        if (s.transactions.none { it.id == id }) {
            pendingTargetTxId = null
            Toast.makeText(context, "原流水已删除", Toast.LENGTH_SHORT).show()
            onTransactionTargetConsumed()
            return@LaunchedEffect
        }
        highlightedTxId = id
        withFrameNanos {}
        if (tablet) detailState.animateScrollToItem(0) else listState.animateScrollToItem(2)
        withFrameNanos {}
        withFrameNanos {}
        bringIntoView.bringIntoView()
        pendingTargetTxId = null
        onTransactionTargetConsumed()
    }
    LaunchedEffect(highlightedTxId) {
        val id = highlightedTxId ?: return@LaunchedEffect
        delay(1600)
        if (highlightedTxId == id) highlightedTxId = null
    }
    fun edit(form: Form) = send(Intent.Edit(form))
    fun record(id: String) {
        send(Intent.BeginRecord(Form(source = id)))
        editor = Editor.Record
    }
    fun manage(acc: Account) {
        editingAccount = acc
        renameText = acc.name
        editor = Editor.EditAccount
    }
    fun create() {
        if (f.source.isNotBlank()) edit(Form())
        editor = Editor.Account
    }
    if (cycles && member.writable) recurring {
        cycles = false
        send(Intent.Refresh)
    }
    if (showingHeat && member.writable) heat { showingHeat = false }
    if (showingJars && member.writable) jars { showingJars = false }
    if (showingAssets && member.writable) assets { showingAssets = false }
    if (comparing && member.writable) {
        BillRoute(s, member, reconciling = true) {
            comparing = false
            reconciling = true
            send(Intent.Refresh)
        }
    } else if (reconciling && member.writable) {
        reconcile({ reconciling = false }, { comparing = true })
    }
    if (budgeting && member.writable) budget { budgeting = false }
    if (tools && member.writable) {
        FluentSheet("全部", { tools = false }, Modifier.testTag("finance.all")) {
            Action("周期账单", "cycle.open") { tools = false; cycles = true }
            Action("预算", "budget.open") { tools = false; budgeting = true }
            Action("对账", "reconcile.open") { tools = false; reconciling = true }
            Action("消费热力图", "heat.open") { tools = false; showingHeat = true }
            Action("共同存钱罐", "jar.open") { tools = false; showingJars = true }
            Action("资产", "asset.open") { tools = false; showingAssets = true }
            if (life != null) {
                Action("智能记账", "receipt.open") { tools = false; life.open("receipt") }
            }
            Action("AI 账单分析", "bill.open") { tools = false; analysis = true }
        }
    }
    if (importing && member.writable) {
        BillRoute(s, member) {
            importing = false
            send(Intent.Refresh)
        }
    }
    if (analysis) {
        AnalysisRoute(s, member, onDismiss = { analysis = false }, onTransaction = { id ->
            analysis = false
            pendingTargetTxId = id
        })
    }
    FluentPage("finance", listState = listState, detailState = detailState, top = {
        FluentTopBar("账本", "花销与资产") {
            if (member.writable) {
                FluentButton("记账", ButtonStyle.Primary, Modifier.testTag("ledger.open"), Icons.Rounded.Add,
                    enabled = editable.isNotEmpty()) { record(editable.find { it.id == f.source }?.id ?: editable.first().id) }
                IconPill(Icons.Rounded.FileOpen, "导入账单", "import.open") { importing = true }
                FluentButton("账户", ButtonStyle.Ghost, Modifier.testTag("create.open"), Icons.Rounded.Add) { create() }
            }
        }
    }, master = {
        item {
            Row(Modifier.height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                listOf(Pool.Mine, Pool.Partner).forEach { pool ->
                    val title = if (pool == Pool.Partner) "${member.partnerName}资产" else pool.label
                    GlassCard(title, "pool." + pool.name, Modifier.weight(1f).fillMaxHeight()) {
                        PillBadge(if (pool == Pool.Partner || !member.writable) "只读" else "可编辑",
                            if (pool == Pool.Mine) Tone.Success else Tone.Primary)
                        Accounts(pools[pool].orEmpty(), ::record, ::manage)
                    }
                }
            }
        }
        item {
            HeroGlassCard("pool.Shared") {
                Heading(Pool.Shared.label)
                Accounts(pools[Pool.Shared].orEmpty(), ::record, ::manage)
                HorizontalDivider(color = p.textPrimary.copy(.1f))
                Row(Modifier.fillMaxWidth().testTag("month"), Arrangement.SpaceBetween, Alignment.CenterVertically) {
                    IconPill(Icons.Rounded.ChevronLeft, "上月", "previous") { send(Intent.Month(s.month.minusMonths(1))) }
                    Heading(s.month.toString())
                    IconPill(Icons.Rounded.ChevronRight, "下月", "next") { send(Intent.Month(s.month.plusMonths(1))) }
                    IconPill(Icons.Rounded.Refresh, "刷新", "finance.refresh") { send(Intent.Refresh) }
                }
                if (member.writable) {
                    Action("全部", "finance.tools") { tools = true }
                }
                if (s.summary.isEmpty()) Muted("本月暂无流水")
                s.summary.forEach { summary ->
                    val status = when {
                        summary.split > 0 -> "应收 " + money(summary.split)
                        summary.split < 0 -> "应付 " + money(-summary.split)
                        else -> "已平衡"
                    }
                    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                        PillBadge("${summary.currency} · 共同分摊$status", if (summary.split == 0L) Tone.Success else Tone.Warning)
                        val sharedTarget = pools[Pool.Shared].orEmpty().firstOrNull { it.currency == summary.currency }
                        if (member.writable && summary.split != 0L && sharedTarget != null) {
                            Action("一键结清", "finance.settle") {
                                send(Intent.BeginRecord(Form(
                                    source = sharedTarget.id,
                                    type = "income",
                                    amount = money(kotlin.math.abs(summary.split)),
                                    category = "分摊结清",
                                    note = "${s.month} 共同分摊平衡",
                                )))
                                editor = Editor.Record
                            }
                        }
                    }
                    Text("全账本收入 ${money(summary.income)}  ·  支出 ${money(summary.expense)}", fontSize = 13.sp)
                }
                if (categories != null) {
                    categories.forEach { (unit, totals) -> CategoryBreakdownBar(totals, unit) }
                } else if (s.breakdown.isNotEmpty()) {
                    CategoryBreakdownBar(s.breakdown, s.accounts.firstOrNull()?.currency.orEmpty())
                }
                Muted("共同支出按操作人代付估算，转账不计入收支。")
            }
        }
    }, detail = {
        item {
            GlassCard("近期收支流水", "transactions") {
                val accounts = remember(s.accounts) { s.accounts.associateBy { it.id } }
                if (s.transactions.isEmpty()) Muted("暂无交易记录")
                s.transactions.forEachIndexed { index, tx ->
                    if (index > 0) HorizontalDivider(color = p.textSecondary.copy(.14f))
                    val account = accounts[tx.accountId]
                    val date = remember(tx.occurredAt) { tx.occurredAt.ledgerTime() }
                    val (sign, color) = when (tx.txType) {
                        "income" -> "+" to p.success
                        "expense" -> "-" to p.danger
                        else -> "" to p.primary
                    }
                    var quoteMenuOpen by remember(tx.id) { mutableStateOf(false) }
                    val targetHighlight by animateColorAsState(
                        targetValue = if (highlightedTxId == tx.id) p.primary.copy(.13f) else Color.Transparent,
                        label = "txTargetHighlight",
                    )
                    Box(Modifier.fillMaxWidth()) {
                        Row(
                            Modifier.fillMaxWidth().testTag("tx." + tx.id)
                                .clip(RoundedCornerShape(10.dp)).background(targetHighlight)
                                .then(if (tx.id == highlightedTxId) Modifier.bringIntoViewRequester(bringIntoView) else Modifier)
                                .combinedClickable(
                                    onClickLabel = "查看账单详情",
                                    onClick = { detailId = tx.id },
                                    onLongClick = if (member.writable) ({ quoteMenuOpen = true }) else null,
                                )
                                .padding(vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            Column(Modifier.weight(1f), Arrangement.spacedBy(4.dp)) {
                                Heading(tx.note.ifBlank { tx.category.ifBlank { account?.name.orEmpty() } })
                                Muted("$date · " + account?.name.orEmpty())
                                if (tx.note.isNotBlank() && tx.category.isNotBlank() && tx.category != tx.note) Muted(tx.category)
                                if (tx.toAccountId != null) Muted("转入 " + accounts[tx.toAccountId]?.name.orEmpty())
                                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                                    PillBadge("操作人 · " + if (tx.operatorId == member.uid) "我" else member.partnerName, Tone.Primary)
                                    if (!tx.receiptMediaId.isNullOrBlank()) {
                                        FluentButton("查看凭证", ButtonStyle.Love, Modifier.testTag("tx.receipt." + tx.id),
                                            icon = Icons.AutoMirrored.Rounded.ReceiptLong) {
                                            send(Intent.OpenReceipt(tx.receiptMediaId!!))
                                            previewReceiptId = tx.receiptMediaId
                                        }
                                    }
                                }
                            }
                            Column(horizontalAlignment = Alignment.End, verticalArrangement = Arrangement.spacedBy(6.dp)) {
                                Text(sign + account?.currency.orEmpty() + " " + money(tx.amountCents), color = color,
                                    fontWeight = FontWeight.Bold)
                                if (member.writable && account?.editableBy(member.uid) == true) {
                                    IconPill(Icons.Rounded.DeleteOutline, "删除流水", "tx.del." + tx.id) {
                                        deleteTxId = tx.id
                                    }
                                }
                            }
                        }
                        DropdownMenu(expanded = quoteMenuOpen, onDismissRequest = { quoteMenuOpen = false }) {
                            DropdownMenuItem(
                                text = { Text("引用到聊天") },
                                leadingIcon = { Icon(Icons.AutoMirrored.Rounded.Reply, null) },
                                onClick = {
                                    quoteMenuOpen = false
                                    onQuoteToChat(transactionQuote(tx, accounts))
                                },
                            )
                        }
                    }
                }
            }
        }
    })
    if (member.writable) when (editor) {
        Editor.Account -> FluentSheet("新建账户", { editor = null }, Modifier.testTag("create")) {
            FluentInput("名称", f.name, Modifier.testTag("account.name")) { edit(f.copy(name = it)) }
            FluentInput("初始余额 · 元", f.opening, Modifier.testTag("opening")) { edit(f.copy(opening = it)) }
            Actions {
                Action("个人账户", "create.mine", f.name.isNotBlank()) { send(Intent.Create(false)); editor = null }
                Action("共同账户", "create.shared", f.name.isNotBlank()) { send(Intent.Create(true)); editor = null }
            }
        }
        Editor.Record -> FluentSheet("记一笔", {
            if (!s.saving) { send(Intent.CancelRecord); editor = null }
        }, Modifier.testTag("ledger")) {
            val source = editable.find { it.id == f.source }
            val types = listOf("expense", "income", "transfer")
            FluentSegmentedControl(listOf("支出", "收入", "转账"), types.indexOf(f.type),
                tags = types.map { "tx.$it" }) { edit(f.copy(type = types[it])) }
            Muted("记入账户")
            Actions {
                editable.forEach { a ->
                    Action(a.name, "from." + a.id, a != source) { edit(f.copy(source = a.id, target = "")) }
                }
            }
            if (f.type == "transfer") {
                val targets = editable.filter { it != source && it.currency == source?.currency }
                if (targets.isEmpty()) Muted("没有可转入的同币种账户")
                Actions {
                    targets.forEach { a ->
                        Action("转到 " + a.name, "to." + a.id, f.target != a.id) { edit(f.copy(target = a.id)) }
                    }
                }
            }
            FluentInput("金额 · 元", f.amount, Modifier.testTag("amount")) { edit(f.copy(amount = it)) }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                listOf("餐饮", "交通", "礼物", "约会", "日用").forEach { cat ->
                    FluentButton(cat, if (f.category == cat) ButtonStyle.Primary else ButtonStyle.Ghost) {
                        edit(f.copy(category = cat))
                    }
                }
            }
            FluentInput("分类", f.category, Modifier.testTag("category")) { edit(f.copy(category = it)) }
            FluentInput("备注", f.note, Modifier.testTag("note")) { edit(f.copy(note = it)) }
            Actions {
                Action("选凭证照片", "receipt.pick", !s.saving) {
                    pickingFor = s.draftId
                    receiptPicker.launch(arrayOf("image/*"))
                }
                Action("拍小票凭证", "receipt.cam", !s.saving) {
                    pickingFor = s.draftId
                    camPerm.launch(Manifest.permission.CAMERA)
                }
                when (s.receipt) {
                    ReceiptPhase.Empty -> Unit
                    ReceiptPhase.Uploading -> Muted("凭证上传中…")
                    ReceiptPhase.Failed -> Muted("凭证上传失败，请重新选择或移除")
                    ReceiptPhase.Ready -> s.media[f.receiptMediaId]?.let {
                        LoomiImage(it, "已附凭证", Modifier.size(60.dp).testTag("receipt.preview"))
                    }
                }
                if (s.receipt != ReceiptPhase.Empty)
                    Action("移除凭证", "receipt.remove", !s.saving) { send(Intent.ClearReceipt) }
            }
            Actions {
                FluentButton("记入账本", ButtonStyle.Primary, modifier = Modifier.testTag("record"),
                    enabled = s.canRecord && source != null && f.amount.isNotBlank() && (f.type != "transfer" || f.target.isNotBlank())) {
                    send(Intent.Record)
                }
                Action("取消", "tx.cancel", !s.saving) { send(Intent.CancelRecord); editor = null }
            }
        }
        Editor.EditAccount -> editingAccount?.let { acc ->
            FluentSheet("管理账户 · ${acc.name}", { editor = null }) {
                FluentInput("账户名称", renameText, Modifier.testTag("account.rename")) { renameText = it }
                Actions {
                    FluentButton("保存名称", ButtonStyle.Primary, enabled = renameText.isNotBlank()) {
                        send(Intent.RenameAccount(acc.id, renameText))
                        editor = null
                    }
                    FluentButton("删除账户", ButtonStyle.Danger) {
                        send(Intent.DeleteAccount(acc.id))
                        editor = null
                    }
                }
                Muted("删除需无流水、无未清仓资产。删除会清除已同步持仓历史，请先核对本机待同步记录。")
            }
        }
        null -> Unit
    }
    detailId?.let { id ->
        val tx = s.transactions.find { it.id == id }
        if (tx != null) {
            val account = s.accounts.find { it.id == tx.accountId }
            val target = s.accounts.find { it.id == tx.toAccountId }
            FluentSheet("账单详情", { detailId = null }, Modifier.testTag("tx.detail")) {
                val kind = mapOf("expense" to "支出", "income" to "收入", "transfer" to "转账")[tx.txType] ?: "收支"
                Heading("$kind · ${account?.currency.orEmpty()} ${money(tx.amountCents)}")
                Text("商户或用途 / 备注  ${tx.note.ifBlank { "未填写" }}", Modifier.testTag("tx.detail.note"))
                Text("分类  ${tx.category.ifBlank { "未分类" }}")
                Text("账户  ${account?.name ?: "未知账户"}")
                if (tx.toAccountId != null) Text("转入  ${target?.name ?: "未知账户"}")
                Text("操作人  " + if (tx.operatorId == member.uid) "我" else member.partnerName)
                Text("交易时间  ${tx.occurredAt.ledgerTime()}", Modifier.testTag("tx.detail.occurred"))
                Text("录入时间  ${tx.createdAt.ledgerTime()}", Modifier.testTag("tx.detail.created"))
                tx.receiptMediaId?.takeIf { it.isNotBlank() }?.let { mediaId ->
                    Action("查看凭证", "tx.detail.receipt") {
                        detailId = null
                        previewReceiptId = mediaId
                        send(Intent.OpenReceipt(mediaId))
                    }
                }
            }
        }
    }
    deleteTxId?.let { tid ->
        AlertDialog(onDismissRequest = { deleteTxId = null },
            title = { Heading("删除这笔流水？") },
            text = { Text("删除后将自动回滚对应账户余额。") },
            confirmButton = {
                FluentButton("删除", ButtonStyle.Danger) { send(Intent.DeleteTx(tid)); deleteTxId = null }
            },
            dismissButton = { Action("取消", "tx.del.cancel") { deleteTxId = null } })
    }
    previewReceiptId?.let { rid ->
        val file = s.media[rid]
        if (file != null) FullscreenImageDialog(file) { previewReceiptId = null }
    }
}

@Composable
private fun CategoryBreakdownBar(items: List<Pair<String, Long>>, currency: String) {
    val p = LocalFluentPalette.current
    val total = items.sumOf { it.second }.coerceAtLeast(1L)
    val palette = listOf(p.primary, p.loveAccent, p.secondary, p.warning, p.success)
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Muted("$currency · 本月消费分类占比")
        Row(Modifier.fillMaxWidth().height(8.dp).clip(CircleShape), horizontalArrangement = Arrangement.spacedBy(2.dp)) {
            items.forEachIndexed { idx, (_, amt) ->
                Box(Modifier.weight(amt.toFloat() / total.toFloat()).fillMaxHeight().background(palette[idx % palette.size]))
            }
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            items.forEachIndexed { idx, (cat, amt) ->
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    Box(Modifier.size(8.dp).clip(CircleShape).background(palette[idx % palette.size]))
                    Muted("$cat ${money(amt)}")
                }
            }
        }
    }
}

/** 个人资产与共同基金共用明细入口。 */
@Composable
private fun Accounts(rows: List<Account>, record: (String) -> Unit, manage: (Account) -> Unit) {
    val member = LocalMember.current
    if (rows.isEmpty()) Muted("暂无账户")
    remember(rows) { balances(rows) }.forEach { (currency, total) ->
        Muted(currency)
        BigMetric(money(total))
    }
    rows.forEach { account ->
        val canEdit = member.writable && account.editableBy(member.uid)
        Row(Modifier.fillMaxWidth().testTag("edit." + account.id)
            .clickable(enabled = canEdit) { record(account.id) }.padding(vertical = 5.dp),
            verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Muted(account.name + " · " + money(account.balanceCents), Modifier.weight(1f))
            if (canEdit) {
                Icon(Icons.Rounded.Edit, "管理账户",
                    Modifier.size(16.dp).clickable { manage(account) }, tint = LocalFluentPalette.current.textSecondary)
                Icon(Icons.Rounded.AddCircle, "记账", Modifier.size(20.dp), tint = LocalFluentPalette.current.primary)
            }
        }
    }
}

@Preview @Composable
private fun FinancePreview() {
    FluentGlassTheme { FinanceScreen(State()) {} }
}
