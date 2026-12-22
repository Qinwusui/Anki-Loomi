package com.anki.loomi.finance

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Refresh
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.anki.loomi.designsystem.*
import com.anki.loomi.model.*
import java.math.BigDecimal
import java.math.BigInteger
import org.koin.compose.viewmodel.koinViewModel

/** 面板关闭、换配对或停止可写时销毁当前快照。 */
@Composable
internal fun AssetRoute(ledger: State, close: () -> Unit): Unit {
    val model = koinViewModel<AssetModel>()
    val state by model.state.collectAsStateWithLifecycle()
    val member = LocalMember.current
    DisposableEffect(model, member.key) { onDispose { model.accept(AssetIntent.Close) } }
    LaunchedEffect(model, member.key, ledger.ledgerKey, ledger.accounts, ledger.loaded) {
        model.accept(AssetIntent.Open(member, ledger))
    }
    Notices(model.effects)
    if (state.key == member.key && ledger.ledgerKey == member.key) AssetSheet(state, close, model::accept)
    else FluentSheet("资产", close) { Muted("正在等候当前账本…") }
}

private val AccountKind.title: String get() = when (this) {
    AccountKind.Cash -> "现金"
    AccountKind.Bank -> "银行"
    AccountKind.Payment -> "支付账户"
    AccountKind.Credit -> "信用卡"
    AccountKind.Debt -> "负债"
    AccountKind.Other -> "未分类"
}

private val Instrument.title: String get() = when (this) {
    Instrument.Stock -> "股票"
    Instrument.Fund -> "基金"
}

private val AssetAction.title: String get() = when (this) {
    AssetAction.Classify -> "账户分类"
    AssetAction.Buy -> "买入"
    AssetAction.Sell -> "卖出"
    AssetAction.Value -> "估值"
    AssetAction.Dividend -> "分红"
}

private fun BigInteger?.price(): String = this?.toBigDecimal(2)?.toPlainString() ?: "待估值"
private fun quantity(units: Long): String = BigDecimal.valueOf(units, 4).stripTrailingZeros().toPlainString()

/** 同一张表内查看、录入或核对迁移差异。 */
@Composable
internal fun AssetSheet(s: AssetState, close: () -> Unit, send: (AssetIntent) -> Unit): Unit {
    val wallet = s.wallet
    val review = s.review
    val draft = wallet?.pending?.get(review)
    val canDiscard = wallet != null && !wallet.offline && draft != null &&
        (!wallet.local || wallet.accounts.none { it.id == review } || review in wallet.unresolved)
    var discarding by remember(wallet, review) { mutableStateOf(false) }
    val onBack: (() -> Unit)? = if ((s.form != null || s.review != null) && !s.busy) {
        { send(AssetIntent.Back) }
    } else null
    val page = s.form?.action?.title ?: if (s.review != null) "资产记录" else "资产"
    // 提交中的表单和核对页等回执完成，避免主动关闭打断本机与线上状态的收尾。
    val dismiss: () -> Unit = { if (!s.busy || (s.form == null && review == null)) close() }
    FluentSheet(page, dismiss, Modifier.testTag("asset.sheet"), sheetGesturesEnabled = false, onBack = onBack,
        headerActions = {
            if (canDiscard) {
                FluentMoreMenu(listOf(FluentMenuItem("删除本机副本", "asset.askDiscard", destructive = true) { discarding = true }),
                    tag = "asset.review.menu", label = "本机记录操作", enabled = !s.busy)
            }
            if (wallet != null && s.form == null) {
                FluentIconButton(Icons.Rounded.Refresh, "刷新持仓", "asset.refresh", enabled = !s.busy) {
                    send(AssetIntent.Refresh)
                }
            }
        }) {
        Column(Modifier.fillMaxWidth().fillMaxHeight(.86f).imePadding(), Arrangement.spacedBy(8.dp)) {
            if (s.error.isNotBlank()) Text(s.error, Modifier.testTag("asset.error"))
            if (wallet == null) {
                if (s.busy) Muted("正在读取资产…")
                else Action("重试", "asset.retry") { send(AssetIntent.Refresh) }
                return@Column
            }
            val status = when {
                wallet.offline -> "离线只读 · 仅显示本机记录，请联网后刷新"
                wallet.unresolved.isNotEmpty() -> "线上历史不完整 · 请待服务恢复后刷新"
                wallet.local -> "持仓与分类仅本机 · 升级后确认同步"
                wallet.pending.isNotEmpty() -> "待同步 · 汇总只计已同步持仓"
                else -> "已同步 · 双方可见"
            }
            if (wallet.offline) Text(status, Modifier.testTag("asset.offline")) else Muted(status)
            if (wallet.cached) Muted("余额为缓存")
            if (wallet.unresolved.isNotEmpty()) Muted("缺少在线持仓，相关币种暂停计算净资产，相关账户暂停交易。")
            when {
                s.form != null -> AssetEditor(s.form, wallet, s.busy, send)
                s.review != null -> AssetHistory(wallet, s.review, s.busy, send)
                else -> AssetOverview(wallet, s.busy, send)
            }
        }
    }
    if (discarding && canDiscard) {
        AlertDialog(
            onDismissRequest = { discarding = false },
            title = { Heading("永久删除本机这 ${draft.entries.size} 条？") },
            text = { Text("已同步的内容保持原样。") },
            dismissButton = { FluentButton("取消", ButtonStyle.Ghost, Modifier.testTag("asset.cancelDiscard")) { discarding = false } },
            confirmButton = {
                FluentButton("确认删除", ButtonStyle.Danger, Modifier.testTag("asset.discard"), enabled = !s.busy) {
                    discarding = false
                    send(AssetIntent.Discard)
                }
            },
        )
    }
}

/** 每币种分别计算。负余额直接抵减资产，转账还款不再二次扣款。 */
@Composable
private fun ColumnScope.AssetOverview(wallet: AssetWallet, busy: Boolean, send: (AssetIntent) -> Unit): Unit {
    val uid = wallet.owner.member.uid
    LazyColumn(Modifier.weight(1f).testTag("asset.list"), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        wallet.report.totals.forEach { (currency, total) ->
            item("total.$currency") {
                Text("$currency 净资产  ${total.net.price()}", Modifier.testTag("asset.net.$currency"))
                Muted(total.balances.entries.joinToString("  ·  ") { "${it.key.title} ${it.value.price()}" })
                Muted("账外持仓 ${total.market.price()}")
            }
        }
        if (wallet.accounts.isEmpty()) item { Muted("请先在账本新建账户") }
        wallet.pending.forEach { (id, draft) ->
            if (!wallet.local || id in wallet.unresolved || wallet.accounts.none { it.id == id }) item("pending.$id") {
                FluentListRow(draft.account.name, subtitle = "本机 ${draft.entries.size} 条 · 核对记录",
                    tag = "asset.review.$id", enabled = !busy, showChevron = true) { send(AssetIntent.History(id)) }
            }
        }
        wallet.accounts.forEach { account ->
            val id = account.id
            val editable = !wallet.offline && account.editableBy(uid) && id !in wallet.unresolved &&
                (wallet.local || (!wallet.cached && id !in wallet.pending))
            item("account.$id") {
                val history: () -> Unit = { send(AssetIntent.History(id)) }
                FluentListRow(account.name,
                    subtitle = "${account.pool(uid).label} · ${wallet.report.kinds.getValue(id).title}" +
                        if (id in wallet.unresolved) " · 持仓历史待核对" else "",
                    trailingText = "${account.currency} ${money(account.balanceCents)}",
                    tag = "asset.history.$id", enabled = !busy, onClick = history,
                    trailing = if (!editable) null else {
                        {
                            FluentMoreMenu(listOf(
                                FluentMenuItem("登记买入", "asset.add.$id") { send(AssetIntent.Start(id, AssetAction.Buy)) },
                                FluentMenuItem("分类", "asset.kind.$id") { send(AssetIntent.Start(id, AssetAction.Classify)) },
                            ), tag = "asset.menu.$id", label = "资产操作", enabled = !busy)
                        }
                    },
                )
            }
            items(wallet.report.positions.getValue(id), key = { "$id.${it.firstId}" }) { h ->
                FluentListRow(
                    "${h.instrument.title} · ${h.name}  ${quantity(h.units)} 份",
                    subtitle = "成本 ${h.cost.price()} · 市值 ${h.market.price()} ${h.valued}",
                    tag = "asset.position.$id.${h.firstId}",
                    trailing = if (!editable || h.units <= 0) null else {
                        {
                            val items = listOf(AssetAction.Value, AssetAction.Buy, AssetAction.Sell, AssetAction.Dividend)
                                .map { action ->
                                    FluentMenuItem(action.title, "asset.$id.${h.firstId}.$action") {
                                        send(AssetIntent.Start(id, action, h))
                                    }
                                }
                            FluentMoreMenu(items, tag = "asset.position.menu.$id.${h.firstId}", label = "持仓操作", enabled = !busy)
                        }
                    },
                )
                Muted("已实现 ${h.realized.price()} · 未实现 ${h.unrealized.price()}")
            }
        }
        item {
            Muted("净资产为各账户余额加账外持仓市值。欠款用负余额，信用卡还款请用账本同币种转账。")
            Muted("平均成本含买入费。已实现为卖出净额减分摊成本加分红，未实现为估值减剩余成本。买卖后请重新估值。")
        }
    }
}

/** 展示目标、金额口径和范围，输入错误时保留全部字段。 */
@Composable
private fun ColumnScope.AssetEditor(form: AssetForm, wallet: AssetWallet, busy: Boolean,
    send: (AssetIntent) -> Unit): Unit {
    val target = wallet.accounts.firstOrNull { it.id == form.account } ?: return
    fun edit(next: AssetForm): Unit = send(AssetIntent.Edit(next))
    Column(Modifier.weight(1f).verticalScroll(rememberScrollState()), Arrangement.spacedBy(8.dp)) {
        Text("${target.name} · ${target.currency} · ${target.pool(wallet.owner.member.uid).label}")
        if (form.action == AssetAction.Classify) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                AccountKind.entries.forEach { kind ->
                    FluentChip(kind.title, form.kind == kind, onClick = { edit(form.copy(kind = kind)) },
                        enabled = !busy, tag = "asset.kind.$kind")
                }
            }
            Muted("分类不改变余额。欠款为负，溢缴为正。")
        } else {
            Muted("仅登记余额之外的持仓。不会自动收付款或改动流水，请另行维护现金余额。")
            if (form.action == AssetAction.Buy) {
                Actions {
                    Instrument.entries.forEach { type ->
                        FluentChip(type.title, form.instrument == type, onClick = { edit(form.copy(instrument = type)) },
                            enabled = !busy, tag = "asset.type.$type")
                    }
                }
                FluentInput("名称或代码", form.name, Modifier.testTag("asset.name")) { edit(form.copy(name = it)) }
            } else Text("${form.instrument.title} · ${form.name}")
            val trade = form.action == AssetAction.Buy || form.action == AssetAction.Sell
            if (trade) FluentInput("数量 · 最多四位小数", form.units, Modifier.testTag("asset.units")) {
                edit(form.copy(units = it))
            }
            val label = if (trade) "成交总额（不含费用）" else if (form.action == AssetAction.Value) "当前持仓总市值" else "实收分红"
            FluentInput(label, form.amount, Modifier.testTag("asset.amount")) { edit(form.copy(amount = it)) }
            if (trade) FluentInput("手续费 · 可空", form.fee, Modifier.testTag("asset.fee")) { edit(form.copy(fee = it)) }
            FluentInput("${form.action.title}日期 · YYYY-MM-DD", form.date, Modifier.testTag("asset.date")) {
                edit(form.copy(date = it))
            }
        }
    }
    FluentButton(if (wallet.local) "保存到本机" else "保存 · 双方可见", ButtonStyle.Primary,
        Modifier.fillMaxWidth().testTag("asset.save"), enabled = !busy) { send(AssetIntent.Save) }
}

/** 核对每条本机和在线记录，冲突内容只有本人明确选择才能追加或丢弃。 */
@Composable
private fun ColumnScope.AssetHistory(wallet: AssetWallet, id: String, busy: Boolean, send: (AssetIntent) -> Unit): Unit {
    val draft = wallet.pending[id]
    val account = wallet.accounts.firstOrNull { it.id == id }
    val target = account ?: draft?.account ?: return
    val online = wallet.remote?.get(id).orEmpty()
    val canMerge = id in wallet.mergeable
    Text("${target.name} · ${target.currency} · ${target.pool(wallet.owner.member.uid).label}")
    LazyColumn(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (draft != null) {
            item { Text("本机 · ${draft.entries.size} 条") }
            items(draft.entries.asReversed()) { Text(it.description()) }
        }
        if (id in wallet.unresolved) {
            item { Muted("未取得完整线上历史，请在服务恢复后刷新。") }
        } else if (wallet.remote != null) {
            item { Text("已同步 · ${online.size} 条") }
            items(online.asReversed()) { Text(it.description()) }
        } else if (draft == null) item { Muted("暂无记录") }
    }
    if (!wallet.offline && draft != null && (!wallet.local || account == null || id in wallet.unresolved)) {
        when {
            account == null -> Muted("原账户已不可用，记录仅本机保留，不计入净值。")
            id in wallet.unresolved -> Muted("请待服务恢复后刷新并核对，暂不计算受影响币种的净资产。")
            !canMerge -> Muted("当前无法合并，请核对时间、份额及账户权限。两份记录均保留。")
            online.isNotEmpty() -> Muted("请核对重复项。追加会保留在线历史，分类和估值以最后一条为准。")
        }
        if (canMerge) FluentButton("确认追加 · 双方可见", ButtonStyle.Primary,
            Modifier.fillMaxWidth().testTag("asset.confirm"), enabled = !busy) { send(AssetIntent.Confirm) }

    }
}

/** 交易总额、数量、费用分开呈现，不隐去零市值。 */
private fun AssetEntry.description(): String = when (action) {
    AssetAction.Classify -> "分类 · ${kind?.title}"
    AssetAction.Buy, AssetAction.Sell -> "$date ${instrument?.title} $name · ${action.title} ${quantity(units)} 份，成交 ${money(amount)}，费用 ${money(fee)}"
    AssetAction.Value, AssetAction.Dividend -> "$date ${instrument?.title} $name · ${action.title} ${money(amount)}"
}

@Preview @Composable
private fun AssetSheetPreview(): Unit {
    val member = Membership("me", Couple("pair", status = "active"))
    val account = Account("bank", "pair", "me", "personal", "储蓄", 5000, "CNY")
    val wallet = AssetWallet(CycleOwner(member, ""), listOf(account), false, emptyMap(), emptyMap())
    FluentGlassTheme { AssetSheet(AssetState(member.key, wallet), {}, {}) }
}
