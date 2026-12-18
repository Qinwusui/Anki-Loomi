package com.anki.loomi.finance

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.anki.loomi.designsystem.*
import com.anki.loomi.model.*
import java.time.Instant
import java.time.ZoneId
import org.koin.compose.viewmodel.koinViewModel

/** 面板只展示当前有效配对的快照。 */
@Composable
internal fun JarRoute(ledger: State, close: () -> Unit): Unit {
    val model = koinViewModel<JarModel>()
    val state by model.state.collectAsStateWithLifecycle()
    val member = LocalMember.current
    DisposableEffect(model, member.key) { onDispose { model.accept(JarIntent.Close) } }
    LaunchedEffect(model, member.key, ledger.ledgerKey, ledger.loaded, ledger.transactions, ledger.accounts) {
        model.accept(JarIntent.Open(member, ledger))
    }
    Notices(model.effects)
    if (state.key == member.key && member.key == ledger.ledgerKey) JarSheet(state, close, model::accept)
    else FluentSheet("共同存钱罐", close) { Muted("正在等候当前账本…") }
}

private val JarKind.title: String get() = when (this) {
    JarKind.Open -> "新建存钱罐"
    JarKind.Deposit -> "存入"
    JarKind.Withdraw -> "提款"
    JarKind.Unlink -> "解除转账关联"
    JarKind.Detach -> "解除目标关联"
}

/** 不显示转账备注，日期和双端账户用于区分同额流水。 */
private fun JarWallet.label(id: String): String {
    val tx = transfers[id] ?: return "原转账不可用"
    val date = Instant.ofEpochSecond(tx.occurredAt).atZone(ZoneId.systemDefault()).toLocalDate()
    return "$date  ${accounts[tx.accountId]?.name} → ${accounts[tx.toAccountId]?.name}  ${money(tx.amountCents)}"
}

/** 页面内的预览、编辑和返回都由状态机驱动。 */
@Composable
internal fun JarSheet(s: JarState, close: () -> Unit, send: (JarIntent) -> Unit): Unit {
    val page = s.page
    val back: () -> Unit = { if (page == JarPage.Overview) close() else send(JarIntent.Back) }
    val title = when (page) {
        JarPage.Overview -> "共同存钱罐"
        is JarPage.Create -> if (page.sources == null) "新建存钱罐" else "选择目标"
        is JarPage.History -> page.jar.info.name
        is JarPage.Choose -> page.kind.title
        is JarPage.Check -> "确认${page.item.kind.title}"
        is JarPage.Review -> "核对本机记录"
    }
    FluentSheet(title, back, Modifier.testTag("jar.sheet"), sheetGesturesEnabled = false) {
        Column(Modifier.fillMaxWidth().fillMaxHeight(.86f).imePadding(), Arrangement.spacedBy(8.dp)) {
            val wallet = s.wallet
            if (s.error.isNotBlank()) Text(s.error, Modifier.testTag("jar.error"))
            if (wallet == null) {
                if (s.busy) Muted("正在读取…") else Action("重试", "jar.retry") { send(JarIntent.Refresh) }
                return@Column
            }
            val status = when {
                wallet.historyMissing -> "线上历史不完整，已暂停操作，请联网刷新"
                wallet.offline -> "离线只读 · 仅显示本机记录"
                wallet.missing -> "关联转账缺失，已暂停计算。请刷新或解除失效关联"
                !wallet.ledger.loaded -> "账本为缓存，暂时只读"
                wallet.local -> "仅本机 · 服务升级后由你确认同步"
                wallet.archive.pending.isNotEmpty() -> "待同步 · 进度仅计已同步记录"
                else -> "已同步 · 双方可见"
            }
            Muted(status)
            when (page) {
                JarPage.Overview -> JarOverview(s, wallet, send)
                is JarPage.Create -> JarCreate(page, wallet, s.busy, send)
                is JarPage.Choose -> JarTransfers(page, wallet, s.busy, send)
                is JarPage.Check -> JarCheck(page.item, wallet, s.busy, send)
                is JarPage.History -> JarHistory(page.jar, wallet, s.busy, send)
                is JarPage.Review -> JarReview(page, wallet, s.busy, send)
            }
            Action(if (page == JarPage.Overview) "关闭" else "返回", "jar.back", !s.busy, back)
        }
    }
}

/** 分罐展示同币种余额、进度和按月计划。 */
@Composable
private fun ColumnScope.JarOverview(s: JarState, w: JarWallet, send: (JarIntent) -> Unit): Unit {
    val edit = w.writable && !w.missing && !s.busy
    LazyColumn(Modifier.weight(1f).testTag("jar.list"), verticalArrangement = Arrangement.spacedBy(10.dp)) {
        item {
            Muted("只关联已有转账，不划款，不改变账户余额。")
            if (w.archive.pending.isNotEmpty() && !w.local && !w.historyMissing && !w.refreshRequired)
                Action("核对本机记录", "jar.review", !s.busy) { send(JarIntent.Navigate(JarPage.Review())) }
            if (edit) Action("新建存钱罐", "jar.new") { send(JarIntent.Navigate(JarPage.Create(JarForm()))) }
            Action("刷新", "jar.refresh", !s.busy) { send(JarIntent.Refresh) }
        }
        items(s.jars, key = { it.info.id }) { jar ->
            val info = jar.info
            val id = info.id
            Text("${info.name} · ${info.currency}")
            if (!w.missing) {
                Text("${money(jar.balance)} / ${money(info.amount)} · ${jar.progress}%", Modifier.testTag("jar.progress.$id"))
                Muted("我存入 ${money(jar.mine)} · 对方存入 ${money(jar.partner)} · 已提 ${money(jar.withdrawn)}")
                Muted(when {
                    jar.balance >= info.amount -> "已达成"
                    info.monthly == 0L -> "未设每月计划，暂无法预计达成日期"
                    jar.estimate == null -> "预计日期超出范围"
                    else -> "从今天起每月存 ${money(info.monthly)}，预计 ${jar.estimate} 达成"
                })
            }
            if (edit) {
                Action("存入", "jar.deposit.$id") { send(JarIntent.Pick(jar, JarKind.Deposit)) }
                Action("提款", "jar.withdraw.$id", jar.balance > 0) { send(JarIntent.Pick(jar, JarKind.Withdraw)) }
            }
            Action("查看记录", "jar.history.$id", !s.busy) { send(JarIntent.Navigate(JarPage.History(jar))) }
        }
    }
}

/** 来源由本人主动选择。预览共享字段后才允许提交。 */
@Composable
private fun ColumnScope.JarCreate(page: JarPage.Create, w: JarWallet, busy: Boolean, send: (JarIntent) -> Unit): Unit {
    val form = page.form
    fun edit(next: JarForm): Unit = send(JarIntent.Navigate(JarPage.Create(next)))
    if (page.sources != null) {
        LazyColumn(Modifier.weight(1f)) {
            if (page.sources.partial) item { Muted("当前服务暂不能读取储蓄目标") }
            if (page.sources.rows.isEmpty()) item { Muted("暂无共同心愿或本人储蓄目标，可返回手动填写。") }
            items(page.sources.rows) { row ->
                val type = if (row.goal.isBlank()) "心愿" else "储蓄目标 · CNY ${money(row.amount)}"
                Action("$type · ${row.title}", "jar.source.${row.goal}${row.wish}", !busy) { edit(form.select(row)) }
            }
        }
        return
    }
    Column(Modifier.weight(1f).verticalScroll(rememberScrollState()), Arrangement.spacedBy(8.dp)) {
        val source = form.source
        if (source == null) Action("从心愿或储蓄目标选择", "jar.sources", !busy) { send(JarIntent.Sources) }
        else {
            Text("关联来源 · ${source.title}")
            Action("取消关联", "jar.clear", !busy) { edit(JarForm()) }
        }
        FluentInput("公开罐名", form.name, Modifier.testTag("jar.name")) { edit(form.copy(name = it)) }
        if (source?.goal.isNullOrEmpty()) {
            Text("币种 · ${form.currency}")
            for (currency in w.currencies) if (currency != form.currency)
                Action("改用 $currency", "jar.currency.$currency", !busy) { edit(form.copy(currency = currency)) }
            FluentInput("目标金额", form.amount, Modifier.testTag("jar.amount")) { edit(form.copy(amount = it)) }
            FluentInput("每月计划 · 可选", form.monthly, Modifier.testTag("jar.monthly")) { edit(form.copy(monthly = it)) }
        } else {
            Text("目标 CNY ${form.amount} · 每月 ${form.monthly}")
            Muted("只取当前金额快照，不带入私人备注、正文和已存额。")
        }
        Muted("余额从零开始。仅记录计划，不发起划款。")
        Muted(if (w.local) "仅本机保存，升级后再确认共享。" else "双方可见罐名、目标、月计划、币种和关联标识。")
        Action(if (w.local) "保存到本机" else "确认共享", "jar.save", !busy) { send(JarIntent.Save) }
    }
}

/** 仅列本人可用的同币种转账，超额提款不可选。 */
@Composable
private fun ColumnScope.JarTransfers(page: JarPage.Choose, w: JarWallet, busy: Boolean, send: (JarIntent) -> Unit): Unit {
    LazyColumn(Modifier.weight(1f)) {
        item {
            Text("${page.jar.info.name} · ${page.jar.info.currency} · 余额 ${money(page.jar.balance)}")
            Muted("选择本人已有转账，按整笔金额关联。提款不能超过余额。")
            if (page.choices.isEmpty()) Muted("暂无可选转账。可返回账本，记一笔同币种转账后再来。")
        }
        items(page.choices, key = { it.id }) { tx ->
            val allowed = page.kind != JarKind.Withdraw || tx.amountCents <= page.jar.balance
            Action(w.label(tx.id), "jar.tx.${tx.id}", allowed && !busy) {
                send(JarIntent.Preview(page.jar, page.kind, tx.id))
            }
        }
    }
}

/** 当前关联和解除动作都须先核对原转账与可见范围。 */
@Composable
private fun ColumnScope.JarCheck(item: JarItem, w: JarWallet, busy: Boolean, send: (JarIntent) -> Unit): Unit {
    Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
        JarLine(item, w)
        if (item.kind == JarKind.Detach) Muted("保留已共享的目标金额和罐名。")
        Muted(if (w.local) "仅本机生效，不改变原流水。" else "双方可见，不改原流水，不划款。")
        Action("确认${item.kind.title}", "jar.save", !busy) { send(JarIntent.Save) }
    }
}

/** 双方可见明细，仅操作者可解绑。 */
@Composable
private fun ColumnScope.JarHistory(jar: Jar, w: JarWallet, busy: Boolean, send: (JarIntent) -> Unit): Unit {
    LazyColumn(Modifier.weight(1f)) {
        item {
            JarLine(jar.info, w)
            if (w.writable && jar.info.user == w.uid && (jar.info.wish.isNotEmpty() || jar.info.goal.isNotEmpty()))
                Action("解除目标关联", "jar.detach", !busy) { send(JarIntent.Preview(jar, JarKind.Detach)) }
        }
        items(jar.entries, key = { it.id }) { entry ->
            JarLine(entry, w)
            if (w.writable && entry.user == w.uid) {
                val allowed = entry.kind == JarKind.Withdraw || entry.amount <= jar.balance
                if (!allowed) Muted("请先解除相关提款，避免余额为负")
                Action("解除转账关联", "jar.unlink.${entry.id}", allowed && !busy) {
                    send(JarIntent.Preview(jar, JarKind.Unlink, entry.transfer))
                }
            }
        }
    }
}

/** 统一显示当前及待同步记录，不展开原助手内容。 */
@Composable
private fun JarLine(item: JarItem, w: JarWallet): Unit {
    val actor = if (item.user == w.uid) "我" else "对方"
    if (item.kind == JarKind.Open) {
        Text("$actor · ${item.name} · ${item.currency} ${money(item.amount)} · 每月 ${money(item.monthly)}")
        if (item.wish.isNotEmpty()) Muted("已关联共同心愿")
        if (item.goal.isNotEmpty()) Muted("已关联储蓄目标 · 金额为创建时快照")
    } else {
        val jar = w.items.find { it.id == item.jar } ?: w.archive.pending.find { it.id == item.jar }
        Text("$actor · ${jar?.name.orEmpty()} ${jar?.currency.orEmpty()} · ${item.kind.title}")
        if (item.transfer.isNotBlank()) {
            if (item.transfer !in w.transfers && item.amount > 0) Muted("原始金额 ${money(item.amount)}")
            Muted(w.label(item.transfer))
        }
    }
}

/** 升级只追加预览过的本机差异，冲突时两份都保留。 */
@Composable
private fun ColumnScope.JarReview(page: JarPage.Review, w: JarWallet, busy: Boolean, send: (JarIntent) -> Unit): Unit {
    val selected = page.repair
    if (selected != null) {
        Column(Modifier.weight(1f).verticalScroll(rememberScrollState()), Arrangement.spacedBy(8.dp)) {
            JarLine(selected, w)
            Muted(if (selected.kind == JarKind.Open) "仅解除本机目标来源，保留罐名、金额和月计划。"
                else "仅从本机存钱罐移除此笔记录，不删除原转账。")
            Muted("其他记录保持不变，重新核对后再确认同步。")
            Action("确认解除", "jar.repairConfirm", !busy && w.canRepair(selected)) { send(JarIntent.Repair) }
        }
        return
    }
    LazyColumn(Modifier.weight(1f).testTag("jar.review.list"), verticalArrangement = Arrangement.spacedBy(8.dp)) {
        item { Text("已同步 · ${w.items.size} 条") }
        items(w.items) { JarLine(it, w) }
        item { Text("本机待同步 · ${w.archive.pending.size} 条") }
        items(w.archive.pending) { item ->
            JarLine(item, w)
            if (!page.discarding) {
                if (w.canRepair(item)) {
                    val label = if (item.kind == JarKind.Open) "解除本机目标关联" else "解除本机转账关联"
                    Action(label, "jar.repair.${item.id}", !busy) {
                        send(JarIntent.Navigate(JarPage.Review(repair = item)))
                    }
                } else if (item.kind == JarKind.Deposit && w.ledger.loaded) {
                    Muted("请先解除本机相关提款，避免余额为负。")
                }
            }
        }
        item {
            if (page.discarding) {
                Muted("仅清除以上本机副本，不会撤销已提交的记录。")
                Action("确认清除", "jar.discard", !busy) { send(JarIntent.Discard) }
            } else {
                Muted("同步后双方可见罐名、目标、月计划、币种、关联标识与转账明细，不会划款。")
                if (!w.canConfirm) Muted("请刷新并核对重复或缺失的关联。可逐项解除本机关联，保留其他记录。")
                Action("确认同步", "jar.confirm", !busy && w.canConfirm) { send(JarIntent.Confirm) }
                Action("清除本机副本", "jar.askDiscard", !busy) { send(JarIntent.Navigate(JarPage.Review(true))) }
            }
        }
    }
}

@Preview @Composable
private fun JarSheetPreview(): Unit {
    val member = Membership("me", Couple("pair", status = "active"))
    val wallet = JarWallet(CycleOwner(member, ""), State(loaded = true), null, JarArchive())
    FluentGlassTheme { JarSheet(JarState(member.key, wallet), {}, {}) }
}
