package com.anki.loomi.finance

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.PhotoCamera
import androidx.compose.material.icons.rounded.Image
import androidx.compose.material.icons.rounded.Refresh
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.PickVisualMediaRequest
import androidx.activity.result.contract.ActivityResultContracts.PickVisualMedia
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.anki.loomi.designsystem.*
import com.anki.loomi.model.*
import org.koin.compose.viewmodel.koinViewModel

/** 相机和选图仅返回给本次登录的核对页，生命周期暂停后等待清单重新授权。 */
@Composable
fun CheckoutRoute(rows: List<TodoItem>, session: String, back: () -> Unit, open: (String) -> Unit): Unit {
    val vm = koinViewModel<CheckoutModel>()
    // 只按首次进入时是否勾选判断，避免相机返回清单重载时误进恢复态。
    val recoveryOnly = remember { rows.isEmpty() }
    val state by vm.state.collectAsStateWithLifecycle()
    val member = LocalMember.current
    DisposableEffect(vm, member.key, session) {
        vm.accept(CheckoutIntent.Open(member, session))
        onDispose { vm.accept(CheckoutIntent.Close) }
    }
    val camera = rememberReceiptCamera(member.key) { uri ->
        if (!state.busy) vm.accept(CheckoutIntent.Scan(uri))
        !state.busy
    }
    val picker = rememberLauncherForActivityResult(PickVisualMedia()) { uri ->
        if (uri != null && !state.busy) vm.accept(CheckoutIntent.Scan(uri))
    }
    if (recoveryOnly && state.held == null && state.result.isEmpty()) {
        FluentSheet("核对未决付款", back) {
            Muted(when {
                state.busy -> "正在读取未决付款…"
                state.problem.isNotEmpty() -> state.problem
                else -> "暂无未决共享付款。仅本机购物请在账本工具的导入账单中查看。"
            })
        }
    } else {
        CheckoutPanel(state, member, rows, camera, { picker.launch(PickVisualMediaRequest(PickVisualMedia.ImageOnly)) },
            back, open, vm::accept)
    }
}

/** 草稿核对入口。修改总价清除先前关联，明确点击后才把通知从待核对区移入批次。 */
@Composable
internal fun CheckoutPanel(state: CheckoutState, member: Membership, rows: List<TodoItem>, camera: () -> Unit,
    gallery: () -> Unit, back: () -> Unit, open: (String) -> Unit, send: (CheckoutIntent) -> Unit): Unit {
    val title = when {
        state.result.isNotEmpty() -> "结账结果"
        state.held != null -> "核对未决付款"
        state.form.link != null -> "关联已有流水"
        else -> "核对实付"
    }
    val onBack: (() -> Unit)? = if (state.form.link != null && state.result.isEmpty() && !state.busy) {
        { send(CheckoutIntent.Edit(state.form.copy(link = null))) }
    } else null
    FluentSheet(title, { if (!state.busy) back() }, Modifier.testTag("pay.sheet"), onBack = onBack, headerActions = {
        if (state.result.isEmpty() && state.held == null && state.form.link == null) {
            FluentIconButton(Icons.Rounded.Refresh, "刷新账户和通知", "pay.retry", enabled = !state.busy) {
                send(CheckoutIntent.Reload)
            }
        }
    }) {
        CheckoutContents(state, member, rows, camera, gallery, open, send)
    }
}

/** 只有经过预览或核对的付款才允许入账或关联。 */
@Composable
private fun CheckoutContents(state: CheckoutState, member: Membership, rows: List<TodoItem>, camera: () -> Unit,
    gallery: () -> Unit, open: (String) -> Unit, send: (CheckoutIntent) -> Unit): Unit {
    if (state.result.isNotEmpty()) {
        val completed = state.result.count { it.stage == Stage.Saved }
        Heading(if (state.busy) "正在记账…" else "已同步 $completed / ${state.result.size} 笔")
        if (state.result.any { it.existing }) Muted("已关联原流水，没有新增支出。")
        else Muted("未完成的分项请在账本工具 → 导入账单 → 本机导入记录核对和重试，也可预览撤销。")
        state.result.forEach { line ->
            line.transaction?.let { tx ->
                FluentListRow(tx.category, trailingText = "¥${money(tx.amountCents)}", tag = "pay.tx.${line.index}", enabled = !state.busy, showChevron = true) { open(tx.id) }
            }
        }
        return
    }
    val held = state.held
    if (held != null) {
        Heading("上次共享购物待核对 · ¥${money(held.request.checkout.total)}")
        Muted("仅核对原订单，未成交才解除占用，不会重新扣账。也可从账本工具 → 导入账单核对。")
        if (state.problem.isNotEmpty()) Muted(state.problem)
        FluentButton("核对原订单", ButtonStyle.Primary, Modifier.fillMaxWidth().testTag("pay.recover"), enabled = !state.busy) { send(CheckoutIntent.Recover(held)) }
        return
    }
    val form = state.form
    val plan = remember(form, rows, state.accounts, member, state.zone) { form.plan(rows, member, state.accounts, state.zone) }
    val notices = remember(state.notices, form.total) { state.candidates() }
    fun edit(value: CheckoutForm) { send(CheckoutIntent.Edit(value)) }
    fun updateTotal(total: String) { edit(form.copy(total = total, notice = null)) }
    if (rows.isEmpty()) Muted("等待清单刷新。若商品已变更，请返回重新选择。")
    else {
        Heading(rows.first().task.shopping?.list.orEmpty())
        Muted(rows.joinToString("、") { it.task.title })
    }
    val existing = form.link
    if (existing != null) {
        Heading("仅关联已有流水 · 不新增支出")
        Muted("${existing.category} · ¥${money(existing.amountCents)} · ${existing.occurredAt.ledgerTime(state.zone)}")
        Muted("账户 · ${state.accounts.find { it.id == existing.accountId }?.name.orEmpty()} · 保留原分类、时间和备注")
        Muted("使用已有流水关联所选商品，不再拆分，不会获得撤销原流水的权限。")
        if (form.notice != null) Muted("已选择关联本人支付通知")
        if (state.problem.isNotEmpty()) Muted(state.problem)
        FluentButton("确认关联，不新增支出", ButtonStyle.Love, Modifier.heightIn(min = 48.dp).testTag("pay.confirm"),
            enabled = !state.busy && plan != null) { send(CheckoutIntent.Confirm(rows, form)) }
        return
    }
    FluentInput("实付总价 · 元", form.total, Modifier.testTag("pay.total")) { updateTotal(it) }
    Actions {
        FluentIconButton(Icons.Rounded.PhotoCamera, "拍照扫小票", "pay.scan", enabled = !state.busy, onClick = camera)
        FluentIconButton(Icons.Rounded.Image, "选图", "pay.gallery", enabled = !state.busy, onClick = gallery)
    }
    Muted("ML Kit 在本机读取金额，可能发送性能指标。原图不上传，无法识别可手填。")
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        state.scanned.forEach { value ->
            FluentChip("识别金额 ¥${money(value)}", form.total == money(value),
                onClick = { updateTotal(money(value)) }, enabled = !state.busy, tag = "pay.ocr.$value")
        }
    }
    val linked = form.notice
    if (linked != null) {
        FluentListRow(linked.merchant, subtitle = "已选本人通知 · ${linked.time} · ¥${money(linked.amount)}",
            tag = "pay.notice.linked", trailing = {
                FluentMoreMenu(listOf(FluentMenuItem("解除关联", "pay.unlink") { edit(form.copy(notice = null)) }),
                    tag = "pay.notice.menu", label = "通知操作", enabled = !state.busy)
            })
    } else if (notices.isNotEmpty()) {
        var show by remember { mutableStateOf(false) }
        FluentListRow("关联本人支付通知 · ${notices.size} 笔", tag = "pay.notices", enabled = !state.busy, showChevron = !show) { show = !show }
        if (show) notices.forEachIndexed { index, bill ->
            FluentListRow("${bill.source} · ${bill.merchant}",
                subtitle = "${bill.time} · ¥${money(bill.amount)}", tag = "pay.link.$index", enabled = !state.busy) { edit(form.copy(notice = bill, total = money(bill.amount), time = bill.time)) }
        }
    }
    if (form.parts.isEmpty()) {
        FluentInput("分类", form.category, Modifier.testTag("pay.category")) { edit(form.copy(category = it)) }
        FluentListRow("按分类拆分", tag = "pay.split", enabled = !state.busy) {
            edit(form.copy(parts = listOf(Part(form.category), Part())))
        }
    } else {
        form.parts.forEachIndexed { i, part ->
            fun replace(value: Part) { edit(form.copy(parts = form.parts.mapIndexed { j, p -> if (j == i) value else p })) }
            FluentInput("分类 ${i + 1}", part.category, Modifier.testTag("pay.category.$i")) { replace(part.copy(category = it)) }
            FluentInput("金额 · 元", part.amount, Modifier.testTag("pay.amount.$i")) { replace(part.copy(amount = it)) }
            if (form.parts.size > 2) FluentMoreMenu(
                listOf(FluentMenuItem("移除第 ${i + 1} 项", "pay.remove.$i", destructive = true) {
                    edit(form.copy(parts = form.parts.filterIndexed { j, _ -> j != i }))
                }), tag = "pay.part.menu.$i", label = "分项操作", enabled = !state.busy,
            )
        }
        FluentListRow("添加分类", tag = "pay.part", enabled = !state.busy && form.parts.size < 20) {
            edit(form.copy(parts = form.parts + Part()))
        }
        FluentListRow("合为一笔", tag = "pay.single", enabled = !state.busy) { edit(form.copy(parts = emptyList())) }
        Muted("每项金额须大于零，合计须等于实付总价，精确到分。")
    }
    FluentInput("时间 · 年-月-日 时:分:秒", form.time, Modifier.testTag("pay.time")) { edit(form.copy(time = it)) }
    if (state.accounts.isEmpty() && !state.busy) Muted("未读取到可写人民币账户，请在账本检查账户后刷新。")
    state.accounts.forEach { account ->
        val label = if (account.poolType == "personal") "个人" else "共同"
        val selected = form.account == account.id
        FluentChip("$label · ${account.name} · CNY", selected, onClick = { edit(form.copy(account = account.id)) },
            tag = "pay.account.${account.id}", enabled = !selected && !state.busy)
    }
    if (state.problem.isNotEmpty()) Muted(state.problem)
    if (state.duplicates.isNotEmpty()) {
        Heading("附近时间有同额支出，请先核对")
        state.duplicates.forEach { tx ->
            val canLink = tx.operatorId == member.uid && member.writable && tx.coupleId == member.pair.id
            FluentListRow(tx.category, subtitle = "${tx.occurredAt.ledgerTime()} · ¥${money(tx.amountCents)}",
                tag = "pay.match.${tx.id}", onClick = { open(tx.id) }, trailing = if (!canLink) null else {
                    {
                        FluentMoreMenu(listOf(FluentMenuItem("预览关联 ¥${money(tx.amountCents)}", "pay.existing.${tx.id}") {
                            edit(form.copy(link = tx))
                        }), tag = "pay.match.menu.${tx.id}", label = "流水关联操作", enabled = !state.busy)
                    }
                },
            )
            if (!canLink) Muted("伴侣已记这笔支出，请核对后再决定是否另记。")
        }
    }
    Muted("双方可见账户、实付、分类、时间和备注「购物」。本机清单和通知内容不分享。")
    val label = if (state.duplicates.isNotEmpty()) "仍要另记" else "确认记账"
    FluentButton(if (plan == null) label else "$label · ${plan.size} 笔 ¥${form.total}", ButtonStyle.Love,
        Modifier.heightIn(min = 48.dp).testTag("pay.confirm"), enabled = !state.busy && plan != null) {
        send(CheckoutIntent.Confirm(rows, form))
    }
}

@Preview
@Composable
private fun CheckoutPreview(): Unit {
    FluentGlassTheme { Column { CheckoutPanel(CheckoutState(), Membership(), emptyList(), {}, {}, {}, {}, {}) } }
}
