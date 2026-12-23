package com.anki.loomi.finance

import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.anki.loomi.designsystem.*
import com.anki.loomi.model.*
import org.koin.compose.viewmodel.koinViewModel
import java.math.BigInteger
import java.time.Instant
import java.time.YearMonth
import java.time.format.DateTimeFormatter

/** 打开时才获取分析数据。关闭弹层同时销毁预览和私有问答。 */
@Composable
internal fun AnalysisRoute(ledger: State, member: Membership, onDismiss: () -> Unit,
    onTransaction: (String) -> Unit): Unit {
    val vm = koinViewModel<AnalysisModel>()
    val state by vm.state.collectAsStateWithLifecycle()
    if (!member.writable || ledger.ledgerKey != member.key) return
    val ids = remember(ledger.accounts) { ledger.accounts.map { it.id }.toSet() }
    DisposableEffect(vm, member.key, ids) {
        vm.accept(AnalysisIntent.Open(member, ledger))
        onDispose { vm.accept(AnalysisIntent.Close) }
    }
    LifecycleStartEffect(vm, member.key, ids) {
        val observer = vm.watch()
        onStopOrDispose { observer.cancel() }
    }
    Notices(vm.effects)
    val current = state ?: return
    val stats by produceState<List<LiveBill>?>(null, current.report, current.combined, ledger.transactions) {
        value = null
        if (current.report != null) value = vm.liveBills(current, ledger.transactions)
    }
    val selected = remember(current.selected, current.report, current.sibling, current.combined) {
        val report = current.report
        if (report == null) current.selected
        else (report.accounts + if (current.combined) current.sibling?.accounts.orEmpty() else emptyList()).toSet()
    }
    val month = remember(current.report, current.month) {
        current.report?.month?.let { YearMonth.parse(it) } ?: current.month
    }
    // 换月、换账号或账本刷新时，先撤下原结果。计算随弹层关闭而取消。
    val local = key(member.key, ledger, month, selected, current.localAllowed, current.busy) {
        produceState<LocalAnalysis?>(null) {
            if (current.localAllowed && selected.isNotEmpty() && month <= current.localLatest) {
                value = vm.local(member, ledger.copy(month = month), selected)
            }
        }.value
    }
    AnalysisPanel(current, stats, onDismiss, onTransaction, vm::accept, local)
}

private val billTime = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm").withZone(billZone)
private val scopes = BillScope.entries.map { it.title }
private val scopeTags = BillScope.entries.map { "bill.scope.${it.name}" }

/** 输入、预览、报告和删除分屏，确认与编辑不能同时出现。 */
@Composable
internal fun AnalysisPanel(s: AnalysisState, live: List<LiveBill>?, onClose: () -> Unit,
    onTransaction: (String) -> Unit, send: (AnalysisIntent) -> Unit, local: LocalAnalysis? = null): Unit {
    val title = when {
        s.sharing != null -> "分享前核对"
        s.deletion != null -> "确认删除"
        s.pending != null -> "发送前核对"
        s.report != null -> "账单报告"
        else -> "AI 账单分析"
    }
    val reviewing = s.sharing != null || s.deletion != null || s.pending != null
    val back: (() -> Unit)? = when {
        s.busy -> null
        reviewing -> { { send(AnalysisIntent.Cancel) } }
        s.report != null -> { { send(AnalysisIntent.Read("")) } }
        else -> null
    }
    key(s.reportId, s.deletion, s.pending != null, s.sharing) {
        FluentSheet(title, onClose, Modifier.testTag("bill.sheet"), onBack = back, headerActions = {
            if (!reviewing) {
                FluentIconButton(Icons.Rounded.Refresh, "刷新报告", "bill.refresh", enabled = !s.busy) {
                    send(AnalysisIntent.Refresh)
                }
                val report = s.report
                if (report != null && !s.busy) {
                    val actions = buildList {
                        if (s.share() != null) add(FluentMenuItem("分享这份解读", "bill.share") { send(AnalysisIntent.Share) })
                        if (!s.combined && !report.requestedByMe) {
                            val label = when {
                                report.pendingDelete -> "确认伴侣的删除申请"
                                report.shared && !report.privateReview && !s.data.testing -> "申请共同删除"
                                else -> "删除报告"
                            }
                            add(FluentMenuItem(label, "bill.delete", destructive = true) { send(AnalysisIntent.Delete()) })
                        }
                    }
                    if (actions.isNotEmpty()) FluentMoreMenu(actions, tag = "bill.report.menu", label = "报告操作")
                }
            }
        }) {
            if (s.sharing == null) s.data.tasks.forEach { task ->
                val target = task.parts.firstOrNull { part -> s.data.reports.any { it.id == part.resultId } }?.resultId
                if (task.succeeded && target != null) {
                    if (s.reportId != target && s.pending == null && s.deletion == null) {
                        FluentListRow("${task.month} ${task.summary}", tag = "bill.result.${task.requestId}",
                            enabled = !s.busy, showChevron = true) {
                            send(AnalysisIntent.Read(target))
                        }
                    }
                } else {
                    val options = buildList {
                        if (task.pending) {
                            add(FluentMenuItem("取消处理", "bill.stop.${task.requestId}",
                                enabled = !s.busy || s.confirming == task.requestId) {
                                send(AnalysisIntent.CancelTask(task.requestId))
                            })
                        } else if (!s.busy && s.pending == null && s.deletion == null) {
                            if (s.canRetry(task) && s.retryId != task.requestId) {
                                add(FluentMenuItem("选择未完成的账户", "bill.retry.${task.requestId}") {
                                    send(AnalysisIntent.Retry(task.requestId))
                                })
                            }
                            add(FluentMenuItem("知道了", "bill.ack.${task.requestId}") { send(AnalysisIntent.Acknowledge(task.requestId)) })
                        }
                    }
                    FluentListRow("${task.month} ${task.summary}".trim(), tag = "bill.task.${task.requestId}",
                        trailing = if (options.isEmpty()) null else {
                            {
                                FluentMoreMenu(options, tag = "bill.task.menu.${task.requestId}", label = "分析任务操作")
                            }
                        })
                }
            }
            if (s.notice.isNotBlank()) Text(s.notice, Modifier.testTag("bill.notice"))
            when {
                s.busy -> {
                    Muted("正在处理，请稍候…", Modifier.testTag("bill.busy"))
                    if (!s.ready && s.localAllowed && s.month <= s.localLatest) LocalPanel(local)
                }
                s.sharing != null -> SharePanel(s, send)
                s.deletion != null -> DeletePanel(s, send)
                s.pending != null -> {
                    val picked = remember(s.pending, s.accounts) {
                        s.accounts.filter { it.id in s.pending.accounts }.joinToString("、") { it.name }
                    }
                    if (picked.isNotBlank()) Muted("选择的账户（名称仅在本机展示） $picked")
                    Muted("本次将发给 Gemini 的数据")
                    Text(s.data.preview, Modifier.testTag("bill.payload"))
                    Muted(when {
                        s.data.testing -> "测试回答仅自己可见。"
                        s.pending.action == BillAction.PrivatePreview -> "报告仅本人可见。查看后可单独分享一份解读。"
                        else -> "确认后会将 AI 解读或追问答案自动发到两人聊天。删除报告不会撤回已发卡片。"
                    })
                    FluentButton(if (s.pending.details) "含明细，确认发送" else "确认发送",
                        ButtonStyle.Primary, Modifier.fillMaxWidth().testTag("bill.confirm")) { send(AnalysisIntent.Confirm) }
                }
                else -> {
                    if (s.data.testing) PillBadge("隔离测试 · 仅自己可见", Tone.Warning)
                    if (!s.ready && !s.localAllowed) return@FluentSheet
                    if (s.data.enabled && !s.data.autoChat) Muted("升级服务端后可继续生成报告。")
                    if (s.ready && !s.data.enabled) Muted("账单 AI 暂未启用，仍可查看已有报告。")
                    val current = s.report
                    if (current == null) AnalysisPicker(s, local, send)
                    else ReportPanel(s, current, live, local, onTransaction, send)
                }
            }
        }
    }
}

/** 报告可见性在点击预览前即可查看。 */
@Composable
private fun AnalysisPicker(s: AnalysisState, local: LocalAnalysis?, send: (AnalysisIntent) -> Unit): Unit {
    val data = s.data
    Row(Modifier.fillMaxWidth(), Arrangement.SpaceBetween, Alignment.CenterVertically) {
        FluentIconButton(Icons.Rounded.ChevronLeft, "上月", "bill.previous") {
            send(AnalysisIntent.Month(s.month.minusMonths(1)))
        }
        Heading(s.month.toString())
        if (s.month < s.lastSelectable) {
            FluentIconButton(Icons.Rounded.ChevronRight, "下月", "bill.next") {
                send(AnalysisIntent.Month(s.month.plusMonths(1)))
            }
        } else Muted(if (s.month > s.localLatest) "北京本月" else "本月")
    }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        BillScope.entries.forEachIndexed { i, scope ->
            FluentChip(scopes[i], s.scope == scope, onClick = { send(AnalysisIntent.Scope(scope)) }, tag = scopeTags[i])
        }
    }
    if (s.scope == BillScope.Combined) Muted("个人与共同账户各选至少一个，分开出报告。")
    val candidates = remember(s.accounts, s.scope) { s.accounts.filter(s.scope::includes) }
    if (candidates.isEmpty()) Muted("此范围暂无可选账户")
    candidates.forEach { account ->
        val active = account.id in s.selected
        val kind = if (account.poolType == "shared") "共同" else "个人"
        FluentChip("$kind · ${account.name} · ${account.currency}", active, onClick = { send(AnalysisIntent.Toggle(account.id)) },
            icon = if (active) Icons.Rounded.CheckCircle else Icons.Rounded.RadioButtonUnchecked,
            tag = "bill.account.${account.id}")
    }
    HorizontalDivider()
    if (s.month <= s.localLatest) LocalPanel(local, s.selected.isEmpty())
    else Muted("设备尚在 ${s.localLatest}，${s.month} 仅可查看北京时间的云端月报。",
        Modifier.testTag("bill.month.cloudOnly"))
    if (s.legacyRetry) {
        Muted("正在补做旧版报告。正式结果会自动发送到两人聊天。")
        FluentListRow("改用新的私密分析", tag = "bill.retry.reset", showChevron = true) { send(AnalysisIntent.Scope(s.scope)) }
    }
    if (s.month > s.cloudLatest) {
        Muted("北京尚在 ${s.cloudLatest}，暂不能生成 ${s.month} 云端月报。北京时间跨月后重新打开即可。",
            Modifier.testTag("bill.month.localOnly"))
    } else if (s.cloudAvailable) {
        HorizontalDivider()
        Heading(if (s.legacyRetry) "旧版 AI 补单" else "AI 月报 · 先本人查看")
        Muted("Gemini 按北京时间分析云端原账收支、上月同期及分类变化，提供异常提示和节省建议。本机预算、退款关联和补差关系不上传，金额可能不同。")
        ConsentPicker(s, send)
    } else if (!data.privatePreview) {
        Muted("当前无法生成私密 AI 月报，可查看本机分析。服务升级或联网后请刷新。", Modifier.testTag("bill.local.only"))
    }
    if (!s.ready) return
    HorizontalDivider()
    Heading("已生成的报告")
    if (data.reports.isEmpty()) Muted("还没有报告")
    data.reports.forEach { item ->
        val status = when {
            item.pendingDelete -> " · 待确认删除"
            else -> ""
        }
        val kind = if (item.shared) "共同" else "个人"
        FluentListRow("${item.month} · $kind · ${item.audience(data.testing)}$status",
            subtitle = "生成于 ${billTime.format(Instant.ofEpochSecond(item.createdAt))}", tag = "bill.read.${item.id}",
            showChevron = true) { send(AnalysisIntent.Read(item.id)) }
    }
}

/** 每个问题或报告都先预览，明细开关不从历史请求中继承。 */
@Composable
private fun ConsentPicker(s: AnalysisState, send: (AnalysisIntent) -> Unit) {
    val selection = when {
        s.details -> "附所选月脱敏明细"
        s.reportId.isNotBlank() -> "汇总与报告 · 不含明细"
        else -> "仅发送汇总"
    }
    FluentChip(selection, s.details, onClick = { send(AnalysisIntent.Details) }, tag = "bill.details")
    Muted(if (s.details) "每部分最多 200 笔，含日期、类型、分类、币种和金额。"
        else "点上方可附所选月份明细。汇总与明细均排除账户名、备注和凭证。")
    val valid = remember(s) { s.preview() != null }
    FluentButton("预览发送内容", ButtonStyle.Primary,
        Modifier.fillMaxWidth().testTag("bill.preview"), enabled = valid) {
        send(AnalysisIntent.Preview)
    }
}

/** 测试账户的共同数据也只在本人的隔离区可见。 */
private fun BillReport.audience(testing: Boolean): String =
    when {
        privateReview -> "仅本人可见"
        shared && !testing -> "共同报告"
        else -> "本人报告"
    }

/** 快照与实时数据分区。问答可见性与删除权限按当前单份报告判断。 */
@Composable
private fun ReportPanel(s: AnalysisState, report: BillReport, live: List<LiveBill>?, local: LocalAnalysis?,
    onTransaction: (String) -> Unit, send: (AnalysisIntent) -> Unit) {
    val sibling = s.sibling
    val kind = when {
        s.combined -> "个人与共同合计"
        report.shared -> "共同"
        else -> "个人"
    }
    Heading("${report.month} · $kind")
    val visibility = report.audience(s.data.testing)
    PillBadge(visibility, Tone.Primary)
    val accountNames = remember(report, sibling, s.combined, s.accounts) {
        val ids = if (s.combined) report.accounts + sibling?.accounts.orEmpty() else report.accounts
        s.accounts.filter { it.id in ids }.joinToString("、") { it.name }
    }
    if (accountNames.isNotBlank()) Muted(accountNames)
    Muted("快照 · ${billTime.format(Instant.ofEpochSecond(report.createdAt))} 北京时间")
    if (sibling != null) {
        Actions {
            FluentChip(if (sibling.shared) "查看共同" else "查看个人与合计", false,
                onClick = { send(AnalysisIntent.Read(sibling.id)) }, tag = "bill.sibling")
            if (!report.shared) FluentChip("合并查看", s.combined,
                onClick = { send(AnalysisIntent.Combine) }, tag = "bill.combine")
        }
    }
    val totals = remember(report, sibling, s.combined) { s.aggregate() }
    totals.forEach { SummaryPanel(it, report.shared || s.combined, report.month == s.cloudLatest.toString()) }
    if (s.combined) Muted("合计由程序按币种相加，分类对比和 AI 建议请分别查看。")
    else {
        Heading("AI 解读与建议")
        Text(report.answer)
        Muted("AI 生成内容仅供参考，金额以账本统计为准。")
    }
    if (report.privateReview) {
        if (report.published) Muted("这份解读已分享，报告仍仅本人可见。")
        HorizontalDivider()
        if (report.month <= s.localLatest.toString()) LocalPanel(local)
        else Muted("设备尚在 ${s.localLatest}，本机分析将在当地跨月后可用。")
    }
    Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
        Heading(if (report.privateReview) "实时收支 · 云端原账口径" else "实时收支")
        if (live == null) Muted("更新中…")
        else if (live.isEmpty()) Muted("当前没有可匹配的收支")
        live.orEmpty().forEach { stat ->
            Text("${stat.currency} · 收入 ${money(stat.income)} · 支出 ${money(stat.expense)}（${stat.count} 笔）")
            if (stat.added > 0) PillBadge("快照后新增 ${stat.added} 笔，未计入报告", Tone.Warning)
            if (stat.large.isNotEmpty()) Muted("大额支出超过同币种支出中位数的 3 倍，点击查看流水。")
            stat.large.forEach { tx ->
                val date = billTime.format(Instant.ofEpochSecond(tx.occurredAt))
                FluentListRow("大额支出 · ${money(tx.amountCents)}", subtitle = date, tag = "bill.tx.${tx.id}", showChevron = true) { onTransaction(tx.id) }
            }
        }
    }
    HorizontalDivider()
    if (!report.privateReview) Heading(if (report.shared) "共同问答 · $visibility" else "个人及合并问答 · $visibility")
    report.questions.forEach { item ->
        val who = if (item.mine) "我" else "伴侣"
        FluentListRow(who, tag = "bill.question.row.${item.id}", trailing = if (!item.mine) null else {
            {
                FluentMoreMenu(listOf(FluentMenuItem("删除这组问答", "bill.question.delete.${item.id}", destructive = true) {
                    send(AnalysisIntent.Delete(item.id))
                }), tag = "bill.question.menu.${item.id}", label = "问答操作")
            }
        })
        Text(item.question)
        Text(item.answer)
    }
    if (s.data.enabled && s.writable && !report.privateReview) {
        if (report.shared && !s.data.testing) {
            PillBadge("问题和回答均对伴侣可见", Tone.Warning)
            Muted("切换到个人报告后，追问原文保存在个人报告中，答案仍将发给双方。")
            if (sibling != null) FluentListRow("转到个人报告", tag = "bill.ask.private", showChevron = true) {
                send(AnalysisIntent.Read(sibling.id))
            }
        }
        Muted("问题会过滤后交给 Gemini，正式答案自动发给双方。请勿填写隐私信息。")
        FluentInput("$kind · 提问（最多 300 字）", s.question, Modifier.testTag("bill.question"), lines = 3) {
            send(AnalysisIntent.Ask(it))
        }
        ConsentPicker(s, send)
    }
    if (!s.combined && report.requestedByMe) Muted("已申请删除，等待伴侣确认。")
}

/** 展示服务端计算的分币种明细和环比原因，转账等独立列示。 */
@Composable
private fun SummaryPanel(total: BillTotal, shared: Boolean, current: Boolean) {
    Heading("${total.currency} · 结余 ${money(total.income - total.expense)}")
    Text("收入 ${money(total.income)} · 支出 ${money(total.expense)}")
    Muted("上月同期收入 ${money(total.previousIncome)} · 支出 ${money(total.previous)} · 结余 ${money(total.previousIncome - total.previous)}")
    if (current) Muted("按日均支出预计全月 ${money(total.forecast)}")
    if (shared) Muted(when {
        total.split > 0 -> "共同均摊 · 预计应收 ${money(total.split)}"
        total.split < 0 -> "共同均摊 · 预计应付 ${money(-total.split)}"
        else -> "共同均摊 · 已平衡"
    })
    Muted("已排除转账 ${money(total.transfer)} · 期初 ${money(total.opening)} · 结清 ${money(total.settlement)}")
    total.categories.forEach { group ->
        Text("${group.category} · ${money(group.expense)} · ${group.driver}")
        Muted("${group.count} 笔 · 客单价 ${money(group.average)}，上月同期 ${group.previousCount} 笔 · 客单价 ${money(group.previousAverage)}")
        if (group.largeCount > 0) Muted("大额 ${group.largeCount} 笔，共 ${money(group.largeCents)}")
    }
}

/** 明确区分发起申请和不可逆的最终删除。 */
@Composable
private fun DeletePanel(s: AnalysisState, send: (AnalysisIntent) -> Unit) {
    val report = s.report ?: return
    Text(when {
        s.deletion?.action == BillAction.DeleteQuestion -> "删除自己提出的问题和对应回答？"
        report.privateReview -> "删除本人报告？已分享的解读不会从聊天中撤回。"
        report.pendingDelete -> "伴侣已申请删除。确认后双方将无法再查看此报告和问答。"
        report.shared && !report.privateReview && !s.data.testing -> "申请删除共同报告和问答？待伴侣确认后才会删除。"
        else -> "删除本报告及其问答？"
    })
    FluentButton("确认", ButtonStyle.Danger, Modifier.fillMaxWidth().testTag("bill.delete.confirm")) {
        send(AnalysisIntent.Confirm)
    }
}

/** 分析选择与预览入口。 */
@Preview @Composable
private fun AnalysisPreview() {
    FluentGlassTheme {
        val month = YearMonth.of(2026, 12)
        AnalysisPanel(AnalysisState(emptyList(), month, month, true,
            data = BillSnapshot(enabled = true), ready = true), emptyList(), {}, {}, {})
    }
}

/** 明确展示发布内容，合并页必须先切换至单一范围。 */
@Composable
private fun SharePanel(s: AnalysisState, send: (AnalysisIntent) -> Unit): Unit {
    val report = s.report ?: return
    val ledger = if (report.shared) "共同" else "个人"
    Text("将向两人聊天发送 ${report.month} · ${ledger}账单分析和下方解读全文。", Modifier.testTag("bill.share.scope"))
    Muted("解读可能包含金额。不会附带明细、本机预算或其他报告。删除报告不会撤回聊天卡片。")
    Text(report.answer, Modifier.testTag("bill.share.answer"))
    FluentButton("确认分享", ButtonStyle.Primary, Modifier.fillMaxWidth().testTag("bill.share.confirm"),
        enabled = s.sharing != null && s.sharing == s.share()) { send(AnalysisIntent.Confirm) }
}

/** 同时展示期间和净消费，避免把自然月支出与发薪日起算的预算直接比较。 */
@Composable
private fun LocalPanel(local: LocalAnalysis?, empty: Boolean = false): Unit {
    Text("本机分析 · 仅本人可见", Modifier.testTag("bill.local"))
    when {
        empty -> Muted("请选择账户。")
        local == null -> Muted("正在核对本机预算与消费…")
        local.error -> Muted("暂时无法核对本机记录，请刷新重试。")
        local.reports.isEmpty() -> Muted("没有可分析的账户。")
        else -> {
            if (local.cached) Muted("当前使用本机缓存，结果可能不完整。")
            Muted("按本机自然月计算净消费，已扣关联退款并计入有效补差。")
            local.reports.forEach { item ->
                Heading(item.scope.label)
                Text("净消费 ${item.spent.amount()} · ${item.count} 笔")
                val budget = item.budget
                when {
                    !item.completeScope -> Muted("只选了部分账户，选全此范围后可比较预算。")
                    budget == null -> Muted("本期未设置预算，暂不比较。")
                    else -> {
                        Muted("预算期 ${budget.start} 至 ${budget.end}，可用额含结转。")
                        budget.lines.forEach { line ->
                            val name = line.category.ifBlank { "总额" }
                            val delta = if (line.remaining.signum() < 0) "超出" else "剩余"
                            Text("$name · 已用 ${line.spent.amount()} / ${line.available.amount()}，$delta ${line.remaining.abs().amount()}")
                        }
                    }
                }
                when {
                    item.count < 3 -> Muted("不足三笔，暂不判断异常。")
                    item.unusual.isEmpty() -> Muted("未发现超过中位数 3 倍的支出。")
                    else -> Muted("异常提示 · ${item.unusual.size} 笔超过中位数 3 倍，最大 ${money(item.unusual.first())}，请核对。")
                }
                if (item.saving.signum() > 0) {
                    Text("节省建议 · 若「${item.category}」可减少一成，按本月已发生金额可省约 ${item.saving.amount()}。")
                }
            }
        }
    }
}

/** 总额保留分的精度，跨账户累计不转回 Long。 */
private fun BigInteger.amount(): String = toBigDecimal(2).toPlainString()
