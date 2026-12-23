package com.anki.loomi.decision

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.draw.rotate
import androidx.compose.ui.Alignment
import androidx.compose.ui.graphics.SolidColor
import androidx.compose.ui.graphics.Color
import java.time.Instant
import java.time.ZoneId
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.anki.loomi.designsystem.*
import com.anki.loomi.model.*
import org.koin.compose.viewmodel.koinViewModel

/** 把候选方案交给原有邀请编辑页，发送与替换邀请均由用户确认。 */
val LocalDateDecision: ProvidableCompositionLocal<((List<String>) -> Unit)?> = compositionLocalOf { null }

/** 只预填一个选项，另一项由本人输入，不会自动发出邀请。 */
internal fun favoriteTopic(option: String): Topic = Topic("自定义", "一起选哪个？", listOf(option, ""))

/** 为三个候选标号，截短相似标题后仍能区分，避免拆分代理对。 */
internal fun dateTopic(options: List<String>): Topic = Topic(
    "去哪里", "这次约会选哪个方案？", options.mapIndexed { i, label ->
        val short = label.trim().take(21).dropLastWhile { it.isHighSurrogate() }
        "${i + 1} ·$short"
    },
)

/** 共用同一份轮次状态，驱动首页、个人页、聊天邀请和决定抽屉。 */
@Composable
fun DecisionHost(session: String, member: Membership, hidden: Boolean, content: @Composable () -> Unit): Unit {
    val active = member.writable && !hidden
    val vm = koinViewModel<DecisionModel>(key = "decisions:" + session + ":" + member.key)
    val state by vm.state.collectAsStateWithLifecycle()
    val send = remember(vm) { vm::accept }
    LifecycleResumeEffect(vm, active) {
        if (active) send(Event.Start(session, member.pair.id))
        onPauseOrDispose { send(Event.Stop) }
    }
    Notices(vm.effects)
    // Drawer navigation and draft edits must not invalidate the chat's decision subscription.
    val slots = remember(active, state.snap, state.ready, state.busy, state.error, send) {
        val s = state
        val current = s.current
        val cards = (s.snap.history + listOfNotNull(current)).associateBy { it.invite }
        if (!active) null else DecisionSlots(
            home = { DecisionStyle { HomeCard(s, send) } },
            profile = { DecisionStyle { ProfileEntry(send) } },
            launch = {
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    FluentIconButton(Icons.Rounded.Casino, "一起决定", "decision.chat.new") { send(Event.Show(Page.Topics)) }
                    Muted("一起决定")
                }
            },
            invitations = cards.keys,
            pendingAction = current?.pendingAction(),
            openDecision = { send(Event.Show(if (current == null || current.done) Page.Topics else Page.Current)) },
            invitation = { message ->
                cards[message]?.let { round ->
                    DecisionStyle {
                        Invitation(round) {
                            send(if (current?.id == round.id) Event.Show(Page.Current) else Event.Show(Page.Detail,round))
                        }
                    }
                }
            },
        )
    }
    val dateEditor: ((List<String>) -> Unit)? = remember(active, send) {
        if (!active) null else { options -> send(Event.Edit(dateTopic(options))) }
    }
    val favoriteEditor: ((String) -> Unit)? = remember(active, send) {
        if (!active) null else { option -> send(Event.Edit(favoriteTopic(option))) }
    }
    CompositionLocalProvider(LocalDecisions provides slots, LocalDateDecision provides dateEditor,
        LocalFavoriteDecision provides favoriteEditor) { content() }
    if (active && state.page != Page.Closed) DecisionStyle { Panel(state, send) }
}

/** 保留决定模块的玻璃材质，交互色从当前主题继承。 */
@Composable
private fun DecisionStyle(content: @Composable () -> Unit): Unit {
    val theme = LocalTheme.current
    CompositionLocalProvider(LocalTheme provides theme.copy(tint = .68f, blur = 26f, card = 15f, font = 1f)) {
        GlassPillButtons(content)
    }
}

/** 已确认、等待另一方或已完成的轮次不打扰用户。 */
internal fun DecisionRound.pendingAction(): String? =
    if (done || confirmed || (mine != null && !other_submitted)) null else actionLabel()

internal fun DecisionRound.actionLabel(): String = when {
    done -> "查看共同决定"
    ready && choice < 0 -> "调整选择"
    ready -> "查看推荐"
    mine != null -> "等待对方填写"
    else -> "填写我的偏好"
}

/** 首页只展示当前轮次的摘要，空态统一进入主题选择。 */
@Composable
internal fun HomeCard(s: Screen, send: (Event) -> Unit): Unit {
    val round = s.current
    val summary = when {
        !s.ready -> if (s.error.isBlank()) "同步中…" else s.error
        round == null -> "今天想一起决定什么？"
        round.done -> "已选定 · " + round.selected
        round.ready && round.choice < 0 -> "暂无共同选项"
        round.ready -> "待确认 · " + round.selected
        else -> "${round.options.size} 个候选 · ${listOfNotNull(round.mine, true.takeIf { round.other_submitted }).size} / 2 已填写"
    }
    val openPage = if (round == null) Page.Topics else Page.Current
    val enabled = s.ready && !s.busy
    Box(Modifier.testTag("decision.home")) {
        HeroGlassCard(
            tag = if (round == null) "decision.topics" else "decision.open",
            modifier = Modifier.clickable(enabled = enabled, role = Role.Button) { send(Event.Show(openPage)) },
        ) {
            FluentListRow(
                title = round?.title ?: "一起决定",
                subtitle = if (s.ready && round != null) "$summary\n${round.actionLabel()}" else summary,
                leadingIcon = Icons.Rounded.Casino,
                tag = "decision.summary",
                enabled = enabled,
                trailing = {
                    FluentMoreMenu(tag = "decision.menu", items = buildList {
                        if (round != null) add(FluentMenuItem("发起新决定", "decision.new", Icons.Rounded.Add) {
                            send(Event.Show(Page.Topics))
                        })
                        add(FluentMenuItem("决策历史", "decision.history", Icons.Rounded.History) {
                            send(Event.Show(Page.History))
                        })
                        if (s.error.isNotBlank()) add(FluentMenuItem("重试", "decision.retry", enabled = !s.busy) {
                            send(Event.Refresh)
                        })
                    })
                },
            )
            if (s.ready && s.error.isNotBlank()) Muted(s.error)
        }
    }
}

/** 决策历史作为行主操作，隐私说明从同一行的菜单打开。 */
@Composable
private fun ProfileEntry(send: (Event) -> Unit): Unit {
    Box(Modifier.testTag("decision.profile")) {
        FluentListRow("共同决定", subtitle = "决策历史",
            leadingIcon = Icons.Rounded.Casino, showChevron = true, tag = "decision.me.history", trailing = {
                FluentMoreMenu(tag = "decision.profile.menu", items = listOf(
                    FluentMenuItem("本轮偏好与隐私", "decision.privacy", Icons.Rounded.Lock) { send(Event.Show(Page.Privacy)) },
                ))
            }) { send(Event.Show(Page.History)) }
    }
}

@Composable
private fun Invitation(r: DecisionRound, open: () -> Unit) {
    GlassCard("", "decision.invitation." + r.invite) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Muted("一起决定")
                Heading(r.title)
            }
            Icon(Icons.Rounded.Casino, null, tint = LocalFluentPalette.current.primary)
        }
        Muted(if (r.done) "我们选了 " + r.selected else r.options.joinToString(" · "))
        Primary(if (r.mine == null && !r.done) "参与决定" else r.actionLabel(), "decision.join", true, open)
    }
}

@Composable
private fun Primary(label: String, tag: String, enabled: Boolean, click: () -> Unit) {
    FluentButton(label, ButtonStyle.Primary, Modifier.fillMaxWidth().testTag(tag), enabled = enabled, onClick = click)
}

@Composable
private fun Categories(send: (Event) -> Unit) {
    val icons = listOf(Icons.Rounded.Restaurant, Icons.Rounded.Place, Icons.Rounded.Movie,
        Icons.Rounded.ShoppingBag, Icons.Rounded.SportsEsports, Icons.Rounded.Edit)
    topics.chunked(3).forEachIndexed { row, items ->
        Row(horizontalArrangement = Arrangement.spacedBy(7.dp)) {
            items.forEachIndexed { col, t ->
                val index = row * 3 + col
                GlassSurface(Modifier.weight(1f).testTag("decision.topic.$index").clickable { send(Event.Edit(t)) }) {
                    Column(Modifier.fillMaxWidth().padding(vertical = 10.dp), horizontalAlignment = Alignment.CenterHorizontally) {
                        Icon(icons[index], null, tint = LocalFluentPalette.current.primary)
                        Text(t.name, fontSize = 13.sp)
                    }
                }
            }
        }
    }
}

@Composable
private fun Retry(s: Screen, send: (Event) -> Unit) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        Muted(s.error, Modifier.weight(1f))
        Action("重试", "decision.retry", !s.busy) { send(Event.Refresh) }
    }
}

/** 决定抽屉按子页保留独立滚动状态，返回与关闭由标题栏统一处理。 */
@Composable
internal fun Panel(s: Screen, send: (Event) -> Unit): Unit {
    val r = s.current
    val title = when {
        s.page != Page.Current || r == null -> s.page.title
        r.done -> "共同决定"
        r.ready -> "一起看看结果"
        r.mine == null -> "填写我的偏好"
        else -> "等待另一半"
    }
    val backPage = when (s.page) {
        Page.Create -> Page.Topics
        Page.Detail -> Page.History
        Page.Replace -> Page.Create
        Page.Revise -> Page.Current
        Page.Closed, Page.Demo, Page.Topics, Page.Current, Page.History, Page.Privacy -> null
    }
    FluentSheet(
        title, { send(Event.Show(Page.Closed)) }, Modifier.testTag("decision.panel"), sheetGesturesEnabled = false,
        onBack = backPage?.takeUnless { s.busy }?.let { page -> { send(Event.Show(page)) } },
        headerActions = {
            if (s.page == Page.History || s.page == Page.Privacy) {
                FluentIconButton(Icons.Rounded.Add, "发起新决定", "decision.new", enabled = !s.busy) {
                    send(Event.Show(Page.Topics))
                }
            }
        },
    ) {
        key(s.page, r?.id, r?.ready, r?.mine != null, r?.done) {
            val scroll = rememberScrollState()
            Column(Modifier.weight(1f, fill = false).verticalScroll(scroll), verticalArrangement = Arrangement.spacedBy(14.dp)) {
                if (s.error.isNotBlank()) Retry(s, send)
                when (s.page) {
                    Page.Closed -> Unit
                    Page.Demo -> DinnerDemo()
                    Page.Topics -> Categories(send)
                    Page.Create -> Editor(s.topic, send)
                    Page.Replace -> Muted("本轮尚未结束。发送新邀请将结束当前决定，并清除双方本轮填写的偏好。")
                    Page.Revise -> Muted("重新填写会清除当前推荐和确认，保留对方的选择。重新提交后会按新的偏好生成推荐。")
                    Page.Current -> if (r != null) {
                        Heading(r.title)
                        when {
                            r.ready -> {
                                Summary(r, s.busy, send)
                                if (!r.done && r.choice >= 0) Muted(s.snap.confirmationNotice())
                            }
                            r.mine == null -> Ballot(r, s, send)
                            else -> {
                                Muted("你已填写 · 等待对方提交")
                                Muted("对方看不到你填写的原文和逐项选择。")
                                Action(if (r.reminded) "已提醒对方" else "提醒对方", "decision.remind", !r.reminded && !s.busy) {
                                    send(Event.Send("remind"))
                                }
                            }
                        }
                    }
                    Page.History -> {
                        Muted(if (s.snap.history.isEmpty()) "还没有共同确认的决定" else "最近确认的共同决定")
                        s.snap.history.forEach { record ->
                            FluentListRow(record.selected,
                                subtitle = record.title + " · " + Instant.ofEpochSecond(record.created)
                                    .atZone(ZoneId.systemDefault()).toLocalDate(),
                                tag = "decision.record." + record.id, showChevron = true,
                            ) { send(Event.Show(Page.Detail, record)) }
                        }
                    }
                    Page.Detail -> s.record?.let { Heading(it.title); Summary(it, false, send) }
                    Page.Privacy -> {
                        Heading(if (s.snap.available) "自动文字分析" else "当前仅按勾选评分")
                        Muted("偏好只用于本轮，双方各自填写。对方仅能查看提交状态、共同得分和结果。分数可能反映彼此的偏好。")
                        Muted("启用文字分析后，双方提交时会自动向 Google 发送本轮问题、未被排除的选项和补充想法。不读取聊天、位置、账本或日历。没有补充文字时仅按勾选评分。")
                        Muted("双方确认或替换邀请后，服务端清除本轮个人填写内容。决定和已发出的聊天消息仍会保留。")
                    }
                }
            }
        }
        if (s.busy) Muted("正在同步…") else Footer(s, send)
    }
}

@Composable
private fun Footer(s: Screen, send: (Event) -> Unit) {
    val r = s.current
    when (s.page) {
        Page.Create -> Primary("发送聊天邀请", "decision.send", s.ready) { send(Event.Send("create")) }
        Page.Replace -> Primary("替换并发送", "decision.replace", true) { send(Event.Send("create")) }
        Page.Current -> when {
            r == null -> Unit
            r.done -> Muted(when {
                r.shared -> "共同决定已发到聊天"
                !s.snap.auto_card -> "当前服务暂不支持自动发到聊天"
                else -> "双方已确认"
            })
            r.ready && r.choice >= 0 -> Primary(
                when {
                    r.confirmed -> "等待对方 · 撤销我的确认"
                    r.partner_confirmed -> "确认共同决定"
                    else -> "就这么定了"
                }, "decision.confirm", true
            ) { send(Event.Send(if (r.confirmed) "undo" else "confirm")) }
            r.ready -> Primary("调整候选", "decision.change", true) { send(Event.Edit(Topic("自定义",r.title,r.options))) }
            r.mine == null -> Primary("提交我的选择", "decision.submit", s.vote.ratings.size == r.options.size) { send(Event.Send("submit")) }
            else -> Primary("修改我的选择", "decision.modify", true) { send(Event.Send("revise")) }
        }
        Page.Revise -> Primary("重新填写", "decision.revise", true) { send(Event.Send("revise")) }
        Page.Demo -> Primary("结束模拟", "decision.demo.close", true) { send(Event.Show(Page.Closed)) }
        Page.Closed, Page.Topics, Page.History, Page.Privacy, Page.Detail -> Unit
    }
}

@Composable
private fun Editor(topic: Topic, send: (Event) -> Unit) {
    FluentInput("想一起决定什么？",topic.title,Modifier.testTag("decision.title")) {
        if (it.length <= 48) send(Event.Edit(topic.copy(title = it)))
    }
    Heading("候选方案  ${topic.options.size} / 8")
    topic.options.forEachIndexed { i, name ->
        Row(verticalAlignment = Alignment.CenterVertically) {
            FluentInput("选项 ${i + 1}", name, Modifier.weight(1f).testTag("decision.option.$i")) { text ->
                if (text.length <= 24) send(Event.Edit(topic.copy(options = topic.options.mapIndexed { k, v -> if (i == k) text else v })))
            }
            if (topic.options.size > 2) IconPill(Icons.Rounded.Close,"移除","decision.remove.$i") {
                send(Event.Edit(topic.copy(options = topic.options.filterIndexed { index, _ -> i != index })))
            }
        }
    }
    if (topic.options.size < 8) Action("添加候选","decision.add") { send(Event.Edit(topic.copy(options = topic.options + ""))) }
    Muted("双方都能看到问题和选项。发出后各自填写偏好。")
}

@Composable
private fun Toggle(label: String, tag: String, checked: Boolean, toggle: () -> Unit) {
    Row(Modifier.fillMaxWidth().testTag(tag).clickable(onClick = toggle),
        horizontalArrangement = Arrangement.spacedBy(9.dp), verticalAlignment = Alignment.CenterVertically) {
        Icon(if (checked) Icons.Rounded.CheckCircle else Icons.Rounded.RadioButtonUnchecked,
            label, tint = if (checked) LocalFluentPalette.current.primary else LocalFluentPalette.current.textSecondary)
        Text(label, fontSize = 14.sp)
    }
}

@Composable
private fun Ballot(r: DecisionRound, s: Screen, send: (Event) -> Unit) {
    val vote = s.vote
    Muted("具体选择仅自己可见。任何一方选「不接受」都会排除该项。")
    Toggle("我都可以，优先考虑对方", "decision.flex", vote.flexible) {
        send(Event.Fill(vote.copy(flexible = !vote.flexible, consent = false)))
    }
    val labels = if (vote.flexible) listOf("不接受","可以") else listOf("不接受","可以","喜欢","首选")
    r.options.forEachIndexed { i, name ->
        GlassCard(name, "decision.row.$i") {
            val selected = (vote.ratings.getOrNull(i) ?: 1).coerceAtMost(labels.lastIndex)
            Row(horizontalArrangement = Arrangement.spacedBy(5.dp)) {
                labels.forEachIndexed { k, text ->
                    val p = LocalFluentPalette.current
                    val active = k == selected
                    val fill = if (k == 0) p.danger else p.primary
                    GlassSurface(Modifier.weight(if (k == 0) 1.4f else 1f).testTag("decision.rating.$i.$k")
                        .clickable(enabled = !s.busy) {
                            send(Event.Fill(vote.copy(ratings = vote.ratings.mapIndexed { n, old -> if (n == i) k else old })))
                        }, pill = true, overlay = if (active) SolidColor(fill) else null) {
                        Box(Modifier.fillMaxWidth().heightIn(min = 38.dp), contentAlignment = Alignment.Center) {
                            Text(text, fontSize = 12.sp, color = if (!active) p.textPrimary else if (p.dark) Color.Black else Color.White)
                        }
                    }
                }
            }
        }
    }
    if (!vote.flexible) FluentInput("补充想法（可选）", vote.note, Modifier.testTag("decision.note"), lines = 2) {
        if (it.length <= 180) send(Event.Fill(vote.copy(note = it)))
    }
    if (s.snap.available) {
        Muted("双方提交后由AI进行决策。仅发送本轮问题、未被排除的选项和补充想法；留空或调用失败时只按勾选评分。")
    } else Muted("当前只按勾选评分，文字不发送给 Google。")
}

@Composable
private fun Summary(r: DecisionRound, busy: Boolean, send: (Event) -> Unit) {
    val list = r.ranking.orEmpty()
    val winner = list.find { it.index == r.choice }
    if (winner == null) {
        Heading("暂无共同选项")
        Muted("每个选项都有人不接受。可以增加新方案，或调整自己的选择。")
    } else {
        GlassCard(if (r.done) "双方已确认" else if (winner == list.first()) "共同推荐" else "待确认的备选", "decision.winner") {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(r.selected, Modifier.weight(1f), color = LocalFluentPalette.current.primary,
                    fontSize = 22.sp, fontWeight = FontWeight.Bold)
                DiceArt()
            }
            var explain by remember { mutableStateOf(false) }
            Text(if (winner.score < 0) "了解选择方式" else "匹配分 · ${winner.score} 分",
                Modifier.testTag("decision.score").clickable { explain = !explain }, textDecoration = TextDecoration.Underline)
            if (explain) Muted("首选 100 分，喜欢 80 分，可以 55 分。有文字分析时，该方勾选占 80%，文字占 20%。综合分取较低分的 60% 加双方均分的 40%。「都可以」不计分，否决始终生效。分数仅供讨论。")
            Muted(when {
                r.done -> "你们都接受了这个选择。"
                winner.score < 0 -> "双方都可以，按候选顺序推荐。"
                winner != list.first() -> "你们正在考虑另一个双方都能接受的选项。"
                list.size == 1 -> "只有这个选项符合双方的限制。"
                list[1].score == winner.score -> "多个方案并列最高，先推荐排在前面的选项。"
                else -> "在双方都能接受的选项里，它的综合分最高。评分优先照顾意愿较低的一方。"
            })
            Muted(when (r.mode) {
                "assisted" -> "已结合本轮文字偏好"
                "fallback" -> "文字分析不可用，已按勾选评分"
                else -> "按勾选评分"
            })
        }
        if (!r.done) {
            Muted(when {
                r.confirmed -> "你已确认，等待对方确认"
                r.partner_confirmed -> "对方已确认，等你确认"
                else -> "换选后需双方重新确认"
            })
            list.filterNot { it.index == r.choice }.forEach { item ->
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Heading(r.options[item.index], Modifier.weight(1f))
                    if (item.score >= 0) Muted("${item.score} 分")
                    Action("换选", "decision.choose.${item.index}", !busy) { send(Event.Send("choose",item.index)) }
                }
            }
        }
    }
    if (r.options.size > list.size) Muted("已排除 ${r.options.size - list.size} 个选项")
    if (!r.done) Action("重新填写我的偏好", "decision.edit", !busy) { send(Event.Show(Page.Revise)) }
}

/** Overlapping themed dice echo the approved illustration without requiring another asset download. */
@Composable
private fun DiceArt() {
    val palette = LocalFluentPalette.current
    Box(Modifier.size(82.dp, 66.dp)) {
        Icon(Icons.Rounded.Casino, null, Modifier.size(53.dp).align(Alignment.TopEnd).rotate(13f), tint = palette.secondary)
        Icon(Icons.Rounded.Casino, null, Modifier.size(57.dp).align(Alignment.BottomStart).rotate(-16f), tint = palette.primary)
    }
}

@Preview @Composable
private fun DecisionPreview() {
    FluentGlassTheme { DecisionStyle { HomeCard(Screen(ready = true)) {} } }
}

@Preview @Composable
private fun VotePreview() {
    val r = DecisionRound("a", 1, "今晚吃什么？", listOf("椰子鸡","烤肉"), "m", -1, false, false, false, "", 1)
    FluentGlassTheme { DecisionStyle { Column { Ballot(r, Screen(vote = DecisionVote(listOf(2,1)))) {} } } }
}

/** 在任一方确认之前说明结果的发送方式和额外 AI 取材范围。 */
internal fun DecisionSnapshot.confirmationNotice(): String = when {
    !auto_card -> "当前服务暂不支持自动发到聊天"
    available -> "双方确认后自动发到聊天。仅将决定名和最终已选项脱敏后发送给 Google 生成简短评价。"
    else -> "双方确认后自动发到聊天，包含决定名、已选项和未选项。"
}
