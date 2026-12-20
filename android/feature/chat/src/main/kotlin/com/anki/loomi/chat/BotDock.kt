package com.anki.loomi.chat

import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.anki.loomi.designsystem.*
import com.anki.loomi.model.*

/** 指令面板附着于聊天输入框。等待操作的表单不进入对方可见的消息列表。 */
@Composable
internal fun BotDock(ui: BotUi, text: String, member: Membership, pickReceipt: () -> Unit, scanPhoto: () -> Unit, send: (BotEvent) -> Unit): Unit {
    val input = remember(text) { botInput(text) }
    val mention = text.firstOrNull() == '@' || text.firstOrNull() == '＠'
    val slash = text.firstOrNull() == '/' || text.firstOrNull() == '／'
    val filter = text.drop(1).takeWhile { !it.isWhitespace() }
    val bots = remember(mention, filter, ui.selected) {
        if (mention && ui.selected == null) BotIdentity.entries.filter { filter in it.display || filter in it.duty }
        else emptyList()
    }
    val commands = remember(slash, filter, text.length) {
        if (slash && text.length == filter.length + 1 && input?.acceptsReceipt != true) BotCommand.entries.filter { filter in it.label }
        else emptyList()
    }
    val pending = ui.draft
    if (pending?.kind == BotKind.Ledger && !ui.folded && needsUnlock(LockArea.Ledger)) return
    if (pending != null && !ui.folded && (!ui.success || ui.busy != null)) {
        DraftCard(pending, ui, send)
    } else if (ui.busy != null || ui.scanning) {
        GlassSurface(Modifier.fillMaxWidth().testTag("bot.working")) {
            Heading(if (ui.scanning) "正在本机处理票据…" else "机器人正在处理…",
                Modifier.fillMaxWidth().botShimmer(true).padding(12.dp))
        }
    } else if (bots.isNotEmpty() || commands.isNotEmpty()) {
        GlassSurface(Modifier.fillMaxWidth().testTag("bot.menu")) {
            Column(Modifier.heightIn(max = 170.dp).verticalScroll(rememberScrollState()).padding(6.dp)) {
                bots.forEach { bot ->
                    ChoiceRow("@" + bot.display, bot.duty, bot, "bot.choose.$bot") {
                        val suffix = if (input?.recipient == bot) input.body else ""
                        send(BotEvent.Complete("@${bot.display} $suffix", bot))
                    }
                }
                commands.forEach { command ->
                    ChoiceRow("/" + command.label, command.hint, command.recipient, "bot.command.$command") {
                        send(BotEvent.Complete("/${command.label} "))
                    }
                }
            }
        }
    } else if (input != null) {
        GlassSurface(Modifier.fillMaxWidth().testTag("bot.notice")) {
            Column(Modifier.padding(horizontal = 12.dp, vertical = 6.dp)) {
                val page = input.command?.page
                if (page != null) Muted("只打开「${page.title}」，不发送聊天消息")
                else Muted("${input.recipient.display} · 仅自己可见 · 写入先核对，分享结果才发到聊天")
                if (input.acceptsReceipt) {
                    Actions {
                        Action(if (ui.receiptCount == 0) "拍照扫描" else "继续拍照", "bot.scan", ui.receiptCount < 4, scanPhoto)
                        Action("添加票据", "bot.receipt", ui.receiptCount < 4, pickReceipt)
                        if (ui.receiptCount > 0) Action("清空", "bot.receipt.clear") { send(BotEvent.Receipt(emptyList())) }
                    }
                    Muted("已选 ${ui.receiptCount}/4 张 · 识别 ${ui.paymentCount}/12 笔 · 原图不上传")
                }
            }
        }
    } else if (pending != null) {
        if (ui.folded) Action("查看待确认草稿", "bot.unfold") { send(BotEvent.FoldDraft) }
        else if (pending.kind != BotKind.Ledger || !needsUnlock(LockArea.Ledger)) DraftCard(pending, ui, send)
    }
    ui.page?.let { page ->
        val close = { send(BotEvent.Open(null)) }
        FluentSheet(page.title, close, Modifier.testTag("bot.page.$page")) {
            val ledger = (page == BotPage.Answer && ui.ledgerAnswer) ||
                (page == BotPage.Local && ui.local?.kind == BotKind.Ledger) ||
                (page == BotPage.Edit && pending?.kind == BotKind.Ledger)
            if (ledger && needsUnlock(LockArea.Ledger)) return@FluentSheet
            when (page) {
                BotPage.Local -> {
                    Muted("未收到私有草稿回执。联网并支持私有指令后再重试，或返回修改。")
                    ui.local?.let { draft ->
                        when (draft.kind) {
                            BotKind.Ledger -> draft.entries.forEach { entry ->
                                val direction = if (entry.type == "income") "收入" else "支出"
                                Text("$direction " + entry.amountCents.botMoney() + " · " + entry.note)
                                Muted(entry.occurredAt.ledgerTime())
                            }
                            BotKind.Decision -> {
                                Text(draft.title)
                                draft.options.forEach { Text(it) }
                            }
                        }
                    }
                    Actions {
                        Action("返回修改", "bot.localEdit", onClick = close)
                        Action("重试私有草稿", "bot.localRetry") { send(BotEvent.RetryLocal) }
                    }
                }
                BotPage.Clarify -> {
                    Text(ui.hint)
                    Muted("已保留输入，点返回后可继续手动修改。")
                    Action("返回修改", "bot.manual", onClick = close)
                    if (ui.receiptCount == 0 && ui.prompt.length in 1..1800) {
                        Action("仍无法识别？预览云端请求", "bot.previewCloud") { send(BotEvent.PreviewCloud) }
                    }
                }
                BotPage.Cloud -> {
                    Muted("仅将下面的文字交给生活助手模型帮助理解指令。不会附加聊天、流水或图片。模型可能收费，取消后已受理的请求也可能计费。")
                    Text(ui.prompt, Modifier.heightIn(max = 200.dp).verticalScroll(rememberScrollState()).testTag("bot.cloudText"))
                    Actions {
                        Action("取消", "bot.cloudCancel", ui.busy == null, close)
                        Action("确认并调用一次", "bot.consult", ui.busy == null) { send(BotEvent.Consult) }
                    }
                }
                BotPage.Answer -> {
                    if (ui.suggestion) Muted("模型建议可能有误，尚未执行。采用后仍需本机解析并核对。")
                    Text(ui.answer, Modifier.heightIn(max = 240.dp).verticalScroll(rememberScrollState()).testTag("bot.answer"))
                    Actions {
                        Action("返回修改", "bot.answerClose", ui.busy == null, close)
                        if (ui.suggestion && botInput(ui.answer)?.command != null) {
                            Action("填入指令", "bot.suggestion", ui.busy == null) { send(BotEvent.UseSuggestion) }
                        }
                        Action("分享结果到双人聊天", "bot.share", ui.busy == null) { send(BotEvent.Share) }
                    }
                }
                BotPage.Edit -> pending?.let { DraftEditor(it, ui.accounts, send) }
                BotPage.Replace -> {
                    Text("原决定尚未结束。发起「${pending?.title.orEmpty()}」将替换原决定，并清除其未完成的偏好。")
                    Actions {
                        Action("保留原决定", "bot.keep", onClick = close)
                        FluentButton("确认替换", ButtonStyle.Danger, Modifier.testTag("bot.replace")) {
                            send(BotEvent.Write(BotAction.Confirm, replace = true))
                        }
                    }
                }
                BotPage.Rewrite -> {
                    var prompt by remember(ui.correction) { mutableStateOf(ui.correction) }
                    Muted("修正内容仅自己可见，不调用云端模型。多笔请点编辑逐笔调整。")
                    FluentInput("例如：其实是昨晚的晚餐", prompt, Modifier.testTag("bot.correction"), lines = 4) {
                        prompt = it.take(500)
                    }
                    Action("开始重写", "bot.regenerate") { send(BotEvent.Write(BotAction.Rewrite, prompt)) }
                }
                BotPage.Profiles, BotPage.Weekly -> ReadingPanel(ui, member, send)
                BotPage.Help -> {
                    Text("输入 / 选择指令，或输入 @ 选择一位机器人。点击发送后执行，跨职责的问题会转给合适的机器人。")
                    Muted("指令和结果先自己看。账目和决定只在确认后按原规则共享。联网失败可返回手动修改。")
                    BotCommand.entries.forEach { command ->
                        ChoiceRow("/" + command.label, command.hint, command.recipient, "bot.help.$command") {
                            close()
                            send(BotEvent.Complete("/${command.label} "))
                        }
                    }
                    Muted("未撤回的普通聊天可按任务筛选，脱敏后用于 AI 回答、周报和画像。图片先在本机处理，仍请避免输入隐私信息。")
                }
            }
        }
    }
}

/** 不复用双方头像，机器人以名称末字作为辨识标记。 */
@Composable
private fun ChoiceRow(title: String, detail: String, bot: BotIdentity, tag: String, choose: () -> Unit) {
    Row(Modifier.fillMaxWidth().testTag(tag).clip(RoundedCornerShape(12.dp)).clickable(onClick = choose)
        .padding(horizontal = 8.dp, vertical = 9.dp), Arrangement.spacedBy(10.dp), Alignment.CenterVertically) {
        GradientAvatar(bot.display.takeLast(1), 30.dp)
        Text(title, fontWeight = FontWeight.SemiBold, fontSize = 14.sp)
        Muted(detail, Modifier.weight(1f))
    }
}

/** 动画仅在重写期间运行，按绘制帧移动高光，避免每帧重组。 */
@Composable
private fun Modifier.botShimmer(active: Boolean): Modifier {
    if (!active) return this
    val tint = LocalFluentPalette.current.primary
    val fraction by rememberInfiniteTransition(label = "bot").animateFloat(
        initialValue = -.5f, targetValue = 1f,
        animationSpec = infiniteRepeatable(tween(1150, easing = LinearEasing)), label = "rewrite",
    )
    return drawWithContent {
        val x = size.width * fraction
        drawRect(Brush.horizontalGradient(
            listOf(tint.copy(.025f), tint.copy(.21f), tint.copy(.025f)), x, x + size.width * .5f
        ))
        drawContent()
    }
}

/** 确认期间禁用并置灰操作，写入成功后保留个人结果；共同结果由实时消息接管。 */
@Composable
private fun DraftCard(draft: BotDraft, ui: BotUi, send: (BotEvent) -> Unit) {
    val writing = ui.busy == BotAction.Confirm
    val live = ui.busy == null
    val complete = remember(draft, ui.accounts) {
        draft.validForConfirm(ui.accounts.map { it.id }.toSet())
    }
    val title = when {
        ui.success -> "记账成功"
        writing -> "正在写入…"
        ui.busy == BotAction.Cancel -> "正在取消…"
        ui.busy == BotAction.Rewrite -> "正在重写…"
        draft.kind == BotKind.Decision -> "小选 · 核对决定"
        else -> "小账 · 核对账目"
    }
    GlassSurface(Modifier.fillMaxWidth().testTag("bot.draft").alpha(if (writing) .48f else 1f)) {
        Column(Modifier.fillMaxWidth().botShimmer(ui.busy == BotAction.Rewrite).padding(12.dp),
            verticalArrangement = Arrangement.spacedBy(5.dp)) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Heading(title, Modifier.weight(1f))
                PillBadge("仅自己可见", if (ui.success) Tone.Success else Tone.Primary)
            }
            Column(Modifier.heightIn(max = 104.dp).verticalScroll(rememberScrollState())) {
                when (draft.kind) {
                    BotKind.Decision -> {
                        Muted("确认后向伴侣发出决定邀请，双方可见题目和候选项。")
                        Text(draft.title)
                        draft.options.forEachIndexed { i, option -> Muted("${i + 1} · $option") }
                    }
                    BotKind.Ledger -> {
                        draft.entries.forEach { item ->
                            val account = ui.accounts.find { it.id == item.accountId }
                            val type = if (item.type == "expense") "支出" else "收入"
                            Text("${account?.name ?: "请选择账户"} · $type ${item.amountCents.botMoney()} ${account?.currency.orEmpty()}")
                            val scope = when (account?.poolType) {
                                "shared" -> "共同账户"
                                "personal" -> "个人账户"
                                else -> ""
                            }
                            Muted(listOf(scope, item.occurredAt.ledgerTime(), item.category, item.note).filter(String::isNotBlank).joinToString(" · "))
                        }
                        Muted("入账后双方都能在账本查看。个人账户的成功卡仅本人可见。")
                    }
                }
            }
            if (ui.unsupported) {
                Muted("旧服务暂不能确认或取消此草稿。可先收起使用本机功能，服务升级后再处理。")
            }
            if (!ui.success && !complete && draft.kind == BotKind.Ledger) {
                Muted("请点编辑，逐笔核对账户、金额和其他必填项。")
            }
            if (ui.duplicates.isNotEmpty()) {
                Muted("第 ${ui.duplicates.joinToString("、") { (it + 1).toString() }} 笔疑似重复，可编辑跳过，或再次确认保留。")
            }
            if (ui.success) Action("完成", "bot.done") { send(BotEvent.DismissSuccess) }
            else Actions {
                FluentButton(if (ui.duplicates.isEmpty()) "确认" else "确认保留", ButtonStyle.Primary, Modifier.testTag("bot.confirm"), enabled = live && complete) {
                    send(BotEvent.Write(BotAction.Confirm))
                }
                Action("重写", "bot.rewrite", live) { send(BotEvent.Open(BotPage.Rewrite)) }
                Action("取消", "bot.cancel", live) { send(BotEvent.Write(BotAction.Cancel)) }
                Action("编辑", "bot.edit", live) { send(BotEvent.Open(BotPage.Edit)) }
                Action("收起", "bot.fold", live) { send(BotEvent.FoldDraft) }
            }
        }
    }
}

@Composable
private fun ReadingPanel(ui: BotUi, member: Membership, send: (BotEvent) -> Unit) {
    when {
        ui.loading -> Muted("正在读取…")
        ui.problem.isNotEmpty() -> {
            Muted(ui.problem)
            Action("重试", "bot.retry") { send(BotEvent.Refresh) }
        }
        ui.page == BotPage.Profiles -> {
            Muted("画像来自近期对话，可能理解有误。双方均可查看，只能修改自己的条目。")
            listOf(member.uid to "我", member.pair.partnerId to member.partnerName).forEach { (id, label) ->
                Heading(label)
                val items = ui.traits.filter { it.owner == id }
                if (items.isEmpty()) Muted("暂时没有足够的对话依据")
                items.forEach { trait ->
                    if (id != member.uid) Text(trait.text)
                    else key(trait.id) {
                        var value by remember(trait.text) { mutableStateOf(trait.text) }
                        FluentInput("我的偏好", value, Modifier.testTag("bot.trait.${trait.id}"), lines = 4) {
                            if (it.codePointCount(0, it.length) <= 80) value = it
                        }
                        Actions {
                            Action("修正", "bot.save.${trait.id}", value.isNotBlank() && value.trim() != trait.text) {
                                send(BotEvent.Correct(trait.id, value))
                            }
                            Action("删除", "bot.delete.${trait.id}") { send(BotEvent.Correct(trait.id, "")) }
                        }
                    }
                }
            }
        }
        ui.reports.isEmpty() -> Muted("第一份周报将在周日早上 10 点发到聊天。")
        else -> ui.reports.forEachIndexed { index, report ->
            key(report.id) {
                var expanded by remember { mutableStateOf(index == 0) }
                GlassCard(report.title, "bot.report.${report.id}") {
                    Muted(report.createdAt.botDay())
                    if (expanded) Text(report.body)
                    Action(if (expanded) "收起" else "查看周报", "bot.report.open.${report.id}") { expanded = !expanded }
                }
            }
        }
    }
}

@Preview
@Composable
private fun BotDockPreview() {
    FluentGlassTheme { BotDock(BotUi(), "@", Membership(), {}, {}) {} }
}

@Preview
@Composable
private fun DraftCardPreview() {
    val sample = BotDraft("preview", 1, BotKind.Decision, title = "周末去哪儿", options = listOf("看展", "徒步"))
    FluentGlassTheme { DraftCard(sample, BotUi(draft = sample)) {} }
}
