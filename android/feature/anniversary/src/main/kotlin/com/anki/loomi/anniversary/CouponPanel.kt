package com.anki.loomi.anniversary

import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.anki.loomi.designsystem.*
import com.anki.loomi.model.*
import java.time.Instant
import java.time.ZoneId

/** 仅在当前生活页和账号内存中保留输入及操作号。重连只核对，不排队写入。 */
@Stable
internal class CouponDrafts {
    var title by mutableStateOf("")
    var cost by mutableStateOf("5")
    var composing by mutableStateOf(false)
    private var proposal = messageKey()
    private var submitted: Pair<String, String>? = null
    val purchases = mutableStateMapOf<String, String>()

    /** 保存提交时的原始输入，避免重连回执覆盖后来编辑的内容。 */
    fun submitProposal(): String {
        val input = title to cost
        if (submitted != null && submitted != input) proposal = messageKey()
        submitted = input
        return proposal
    }

    /** 发现已提交的提议时释放操作号。只有原始输入仍一致时才清空。 */
    fun reconcile(wallet: CouponWallet): Unit {
        if (wallet.rules.any { it.id == proposal && it.author == wallet.viewer }) {
            composing = submitted != (title to cost)
            if (!composing) {
                title = ""
                cost = "5"
            }
            submitted = null
            proposal = messageKey()
        }
        val seen = wallet.tickets.map { it.id }.toSet()
        purchases.filterValues { it in seen }.keys.forEach { purchases.remove(it) }
    }
}

/** 只有明确支持且已核对身份的响应才能进入共享流程。 */
@Composable
internal fun CouponPanel(s: HabitState, wallet: CouponWallet?, drafts: CouponDrafts,
    habitDrafts: HabitDrafts, close: () -> Unit, send: (HabitIntent) -> Unit): Unit {
    val book = s.book
    val enabled = s.ready && !s.busy && s.issue.isEmpty()
    val online = wallet != null && book != null
    val rules = remember(wallet) { wallet?.rules.orEmpty().filterNot { it.closed }.sortedBy { it.approved } }
    val tickets = remember(wallet) { wallet?.tickets.orEmpty().asReversed() }
    val titles = remember(wallet) { wallet?.rules.orEmpty().associate { it.id to it.title } }
    val history = remember(tickets) { tickets.partition { it.state == CouponState.Used || it.state == CouponState.Refunded } }
    var showHistory by remember { mutableStateOf(false) }
    LaunchedEffect(book) { if (online) habitDrafts.reconcile(book) }
    fun submit(id: String, order: CouponOrder) {
        if (book != null && wallet != null && enabled) {
            send(HabitIntent.Exchange(book.couple, wallet.viewer, book.revision, id, order))
        }
    }
    val back: (() -> Unit)? = if (rules.isNotEmpty() && drafts.composing) ({ drafts.composing = false }) else null
    FluentSheet(if (back == null) "兑换券" else "提议新规则", close, Modifier.imePadding().testTag("life.coupons"),
        onBack = back, backTag = "coupon.fold", headerActions = {
            val menu = buildList {
                if (!online || s.failure.isNotEmpty()) {
                    add(FluentMenuItem("刷新", "coupon.refresh", enabled = !s.busy) { send(HabitIntent.Refresh) })
                }
                if (history.first.isNotEmpty()) {
                    add(FluentMenuItem(if (showHistory) "收起已兑现与已撤销" else "已兑现与已撤销 · ${history.first.size}",
                        "coupon.history") { showHistory = !showHistory })
                }
            }
            if (menu.isNotEmpty()) FluentMoreMenu(menu, tag = "coupon.menu")
        }) {
        Muted("积分仅用于两人互动，不涉及真实货币。兑换、赠送和兑现记录双方可见。")
        if (s.issue.isNotBlank()) Muted(s.issue)
        if (!s.cottageReview && s.problem.isNotEmpty() && s.failure.isEmpty() && online) {
            FluentButton("已核对最新记录", ButtonStyle.Ghost, Modifier.testTag("coupon.reviewed"), enabled = !s.busy) { send(HabitIntent.Reviewed) }
        }
        if (!online) {
            Muted(if (book == null) "仅本机预览 · 联网并核对配对后才能分享和兑换，离开生活页后清除。"
                else "当前服务不支持兑换券 · 仅本机预览，离开生活页后清除。")
        } else if (s.failure.isNotEmpty()) {
            Muted("以下是上次同步的记录，刷新后才能操作。", Modifier.testTag("coupon.stale"))
        } else {
            Muted("已同步 · 兑换只扣我的积分，赠送不转移扣分。")
        }
        if (online) Pool(book, enabled, habitDrafts, send)
        if (rules.isEmpty() || drafts.composing) {
            LifeEditorInput(!s.busy, "券名和约定 · 如周末做早餐一次", drafts.title,
                Modifier.testTag("coupon.title")) { drafts.title = it }
            LifeEditorInput(!s.busy, "每张所需积分", drafts.cost, Modifier.testTag("coupon.cost")) { drafts.cost = it }
            val title = drafts.title.trim()
            val cost = drafts.cost.toLongOrNull()
            val valid = title.length in 1..80 && cost != null && cost > 0
            if (valid) Text("「$title」每张 $cost 分 · 对方同意后，双方均可用个人积分兑换。")
            else Muted("请输入 1 至 80 字的约定和正整数积分。")
            if (online) FluentButton("发给伴侣确认规则", ButtonStyle.Primary, Modifier.testTag("coupon.propose"), enabled = enabled && valid) {
                if (cost != null) submit(drafts.submitProposal(), CouponOrder(CouponAction.Propose, title = title, cost = cost))
            }
        } else FluentButton("提议新规则", ButtonStyle.Primary, Modifier.testTag("coupon.new")) { drafts.composing = true }
        if (book == null || wallet == null) return@FluentSheet
        val uid = wallet.viewer
        rules.forEach { rule ->
            key(rule.id, book.revision) {
                CouponTerms(rule, uid, book.available, enabled) { kind ->
                    if (kind == CouponAction.Buy) {
                        val id = drafts.purchases.getOrPut(rule.id) { messageKey() }
                        submit(id, CouponOrder(kind, rule.id))
                    } else submit(rule.id, CouponOrder(kind))
                }
            }
        }
        val rows = if (showHistory) tickets else history.second
        rows.forEach { ticket ->
            key(ticket.id, book.revision) {
                CouponRow(ticket, titles[ticket.ruleId].orEmpty(), uid, enabled) { kind -> submit(ticket.id, CouponOrder(kind)) }
            }
        }
    }
}

/** 规则发起人不能自批。购买预览只绑定当前版本，余额变化时销毁旧确认。 */
@Composable
private fun CouponTerms(rule: CouponRule, uid: String, available: Long, enabled: Boolean,
    act: (CouponAction) -> Unit): Unit {
    val id = rule.id
    val mine = rule.author == uid
    var buying by remember { mutableStateOf(false) }
    val enough = available >= rule.cost
    val menu = buildList {
        if (!rule.approved && !mine) {
            add(FluentMenuItem("同意规则", "coupon.approve.$id", enabled = enabled) { act(CouponAction.Approve) })
        }
        val label = when {
            rule.approved -> "停止新兑换 · 已有券保留"
            mine -> "撤回提议"
            else -> "拒绝"
        }
        if (!buying) add(FluentMenuItem(label, "coupon.close.$id", enabled = enabled, destructive = true) {
            act(CouponAction.Close)
        })
    }
    val subtitle = when {
        rule.approved -> if (enough) "兑换一张 · ${rule.cost} 分" else "个人积分不足 · 需 ${rule.cost} 分"
        mine -> "${rule.cost} 分 · 等待伴侣同意"
        else -> "${rule.cost} 分 · 伴侣提议，同意后双方均可兑换"
    }
    val canBuy = rule.approved && !buying
    FluentListRow(rule.title, subtitle = subtitle, showChevron = canBuy, enabled = !canBuy || enabled && enough,
        tag = if (canBuy) "coupon.buy.$id" else "coupon.rule.$id",
        trailing = if (menu.isEmpty()) null else ({ FluentMoreMenu(menu, tag = "coupon.rule.menu.$id") }),
        onClick = if (canBuy) ({ buying = true }) else null)
    if (buying) {
        Text("兑换一张「${rule.title}」，我的积分从 $available 减至 ${available - rule.cost}。共同池不变。")
        FluentButton("确认兑换", ButtonStyle.Primary, Modifier.testTag("coupon.confirm.$id"), enabled = enabled) { act(CouponAction.Buy) }
        FluentButton("取消兑换", ButtonStyle.Ghost, Modifier.testTag("coupon.cancel.$id")) { buying = false }
    }
}

/** 券面按实际持有人显示操作，确认结果明确说明积分归属。 */
@Composable
private fun CouponRow(ticket: Coupon, title: String, uid: String, enabled: Boolean, act: (CouponAction) -> Unit): Unit {
    val id = ticket.id
    val buyer = if (ticket.buyer == uid) "我" else "伴侣"
    val holder = if (ticket.heldBy(uid)) "我" else "伴侣"
    val mine = ticket.requestedBy == uid
    val at = remember(ticket.at) { Instant.ofEpochSecond(ticket.at).atZone(ZoneId.systemDefault()).toLocalDateTime() }
    val actions = remember(ticket, uid) { ticket.actions(uid) }
    var gifting by remember { mutableStateOf(false) }
    val details = "$buyer 兑换 · ${ticket.cost} 分 · $at" + if (ticket.gifted) " · 已赠给$holder" else ""
    val status = when (ticket.state) {
        CouponState.Ready -> "$holder 持有 · 可使用"
        CouponState.Using -> if (mine) "等待伴侣确认兑现" else "请核实约定已履行，兑现后不能退分"
        CouponState.Refunding -> if (mine) "等待伴侣确认撤销" else "伴侣申请撤销，同意后只退给$buyer"
        CouponState.Used -> "已兑现 · 不可撤销"
        CouponState.Refunded -> "已撤销 · 已退给$buyer"
    }
    FluentListRow(title, subtitle = "$details · $status")
    if (ticket.state == CouponState.Using || ticket.state == CouponState.Refunding) Text(status)
    if (gifting) {
        Text("赠给伴侣后，仅伴侣可以申请兑现。撤销须双方同意，积分只退给我。")
        FluentButton("确认赠送", ButtonStyle.Primary, Modifier.testTag("coupon.confirm.$id"), enabled = enabled) { act(CouponAction.Gift) }
        FluentButton("取消", ButtonStyle.Ghost, Modifier.testTag("coupon.cancel.$id")) { gifting = false }
        return
    }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        actions.forEach { action ->
            val label = when (action) {
                CouponAction.Use -> "申请兑现"
                CouponAction.Gift -> "赠给伴侣"
                CouponAction.Refund -> "撤销并退回我的 ${ticket.cost} 分"
                CouponAction.AskRefund -> "申请撤销 · 退给$buyer"
                CouponAction.ConfirmUse -> "确认已兑现"
                CouponAction.ConfirmRefund -> "同意撤销 · 退给$buyer"
                CouponAction.Dismiss -> if (mine) "撤回申请" else "拒绝申请"
                CouponAction.Approve, CouponAction.Propose, CouponAction.Close, CouponAction.Buy -> error("非券面操作")
            }
            FluentButton(label, ButtonStyle.Ghost, Modifier.semantics { contentDescription = "${label} · ${title}" }.testTag("coupon.$action.$id"), enabled = enabled) {
                if (action == CouponAction.Gift) gifting = true else act(action)
            }
        }
    }
}

@Preview
@Composable
private fun CouponPreview(): Unit {
    FluentGlassTheme {
        Column { CouponPanel(HabitState(ready = true), null, remember { CouponDrafts() }, remember { HabitDrafts() }, {}) {} }
    }
}
