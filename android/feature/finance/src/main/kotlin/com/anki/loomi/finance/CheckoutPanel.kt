package com.anki.loomi.finance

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
    CheckoutPanel(state, member, rows, camera, { picker.launch(PickVisualMediaRequest(PickVisualMedia.ImageOnly)) },
        back, open, vm::accept)
}

/** 草稿核对入口。修改总价清除先前关联，明确点击后才把通知从待核对区移入批次。 */
@Composable
internal fun CheckoutPanel(state: CheckoutState, member: Membership, rows: List<TodoItem>, camera: () -> Unit,
    gallery: () -> Unit, back: () -> Unit, open: (String) -> Unit, send: (CheckoutIntent) -> Unit): Unit {
    if (state.result.isNotEmpty()) {
        val completed = state.result.count { it.stage == Stage.Saved }
        Heading(if (state.busy) "正在记账…" else "已同步 $completed / ${state.result.size} 笔")
        Muted("未完成的分项请在账本 → 导入 → 本机导入记录核对和重试，也可预览撤销。")
        state.result.forEach { line ->
            line.transaction?.let { tx ->
                Action("查看 ${tx.category} · ¥${money(tx.amountCents)}", "pay.tx.${line.index}", !state.busy) { open(tx.id) }
            }
        }
        Action("返回清单", "pay.done", !state.busy, back)
        return
    }
    val form = state.form
    val plan = remember(form, rows, state.accounts, member, state.zone) { form.plan(rows, member, state.accounts, state.zone) }
    val notices = remember(state.notices, form.total) { state.candidates() }
    fun edit(value: CheckoutForm) { send(CheckoutIntent.Edit(value)) }
    fun updateTotal(total: String) { edit(form.copy(total = total, notice = null)) }
    Action("取消，返回清单", "pay.cancel", !state.busy, back)
    if (rows.isEmpty()) Muted("等待清单刷新。若商品已变更，请返回重新选择。")
    else {
        Heading(rows.first().task.shopping?.list.orEmpty())
        Muted(rows.joinToString("、") { it.task.title })
    }
    FluentInput("实付总价 · 元", form.total, Modifier.testTag("pay.total")) { updateTotal(it) }
    Actions {
        Action("拍照扫小票", "pay.scan", !state.busy, camera)
        Action("选图", "pay.gallery", !state.busy, gallery)
    }
    Muted("ML Kit 在本机读取金额，可能发送性能指标。原图不上传，无法识别可手填。")
    state.scanned.forEach { value ->
        Action("使用识别金额 ¥${money(value)}", "pay.ocr.$value", !state.busy) { updateTotal(money(value)) }
    }
    val linked = form.notice
    if (linked != null) {
        Muted("已选本人通知 · ${linked.merchant} · ${linked.time} · ¥${money(linked.amount)}")
        Action("解除关联", "pay.unlink", !state.busy) { edit(form.copy(notice = null)) }
    } else if (notices.isNotEmpty()) {
        var show by remember { mutableStateOf(false) }
        Action("关联本人支付通知 · ${notices.size} 笔", "pay.notices", !state.busy) { show = !show }
        if (show) notices.forEachIndexed { index, bill ->
            Action("${bill.source} · ${bill.merchant} · ${bill.time} · ¥${money(bill.amount)}",
                "pay.link.$index", !state.busy) { edit(form.copy(notice = bill, total = money(bill.amount), time = bill.time)) }
        }
    }
    if (form.parts.isEmpty()) {
        FluentInput("分类", form.category, Modifier.testTag("pay.category")) { edit(form.copy(category = it)) }
        Action("按分类拆分", "pay.split", !state.busy) {
            edit(form.copy(parts = listOf(Part(form.category), Part())))
        }
    } else {
        form.parts.forEachIndexed { i, part ->
            fun replace(value: Part) { edit(form.copy(parts = form.parts.mapIndexed { j, p -> if (j == i) value else p })) }
            FluentInput("分类 ${i + 1}", part.category, Modifier.testTag("pay.category.$i")) { replace(part.copy(category = it)) }
            FluentInput("金额 · 元", part.amount, Modifier.testTag("pay.amount.$i")) { replace(part.copy(amount = it)) }
            if (form.parts.size > 2) Action("移除第 ${i + 1} 项", "pay.remove.$i", !state.busy) {
                edit(form.copy(parts = form.parts.filterIndexed { j, _ -> j != i }))
            }
        }
        Actions {
            Action("添加分类", "pay.part", !state.busy && form.parts.size < 20) { edit(form.copy(parts = form.parts + Part())) }
            Action("合为一笔", "pay.single", !state.busy) { edit(form.copy(parts = emptyList())) }
        }
        Muted("每项金额须大于零，合计须等于实付总价，精确到分。")
    }
    FluentInput("时间 · 年-月-日 时:分:秒", form.time, Modifier.testTag("pay.time")) { edit(form.copy(time = it)) }
    if (state.accounts.isEmpty() && !state.busy) Muted("未读取到可写人民币账户，请在账本检查账户后刷新。")
    state.accounts.forEach { account ->
        val label = if (account.poolType == "personal") "个人" else "共同"
        val selected = form.account == account.id
        Action((if (selected) "已选 · " else "") + "$label · ${account.name} · CNY",
            "pay.account.${account.id}", !selected && !state.busy) { edit(form.copy(account = account.id)) }
    }
    if (state.problem.isNotEmpty()) Muted(state.problem)
    Action("刷新账户和通知", "pay.retry", !state.busy) { send(CheckoutIntent.Reload) }
    if (state.duplicates.isNotEmpty()) {
        Heading("附近时间有同额支出，请先核对")
        state.duplicates.forEach { tx -> Action("查看 ${tx.category} · ${tx.occurredAt.ledgerTime()}", "pay.match.${tx.id}") { open(tx.id) } }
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
