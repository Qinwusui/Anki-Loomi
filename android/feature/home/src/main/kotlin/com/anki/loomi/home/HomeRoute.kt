package com.anki.loomi.home

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.foundation.selection.toggleable
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextDecoration
import kotlinx.coroutines.launch
import androidx.compose.foundation.*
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
import java.time.Instant
import java.time.ZoneId

private fun display(seconds: Long): String =
    Instant.ofEpochSecond(seconds).atZone(ZoneId.systemDefault()).toLocalDateTime().toString().replace("T", " ")

/** 仅路由层依赖 ViewModel。 */
@Composable
fun HomeRoute(): Unit {
    val vm = koinViewModel<HomeViewModel>()
    val state by vm.state.collectAsStateWithLifecycle()
    Notices(vm.effects)
    HomeScreen(state, vm::accept)
}

private enum class Panel(val title: String) {
    Ask("每日一问"), Answer("写下答案"), Pin("标记足迹"), Capsule("时光胶囊"),
    Safety("安全守护"), Wish("添加见面愿望"), Meeting("约定下次见面"), Map("共同足迹交互地图")
}

/** 手机顺序与原型一致，宽屏把地图与见面计划放在第二栏。 */
@Composable
fun HomeScreen(s: State, send: (Intent) -> Unit): Unit {
    val member = LocalMember.current
    val write = member.writable
    var panel by rememberSaveable { mutableStateOf<Panel?>(null) }
    var questionId by rememberSaveable { mutableStateOf("") }
    var dailyExpanded by rememberSaveable { mutableStateOf(false) }
    val fence = s.partner?.geofenceLabel.orEmpty().ifBlank { "安全区状态未共享" }
    FluentPage("home", top = {
        FluentTopBar("此刻 · 异地空间站", s.partner?.updatedAt?.takeIf { it > 0 }?.let {
            "同步于 " + display(it)
        } ?: "等待对方分享近况") {
            IconPill(Icons.Rounded.Refresh, "刷新", "home.refresh") { send(Intent.Refresh) }
        }
    }, master = {
        item { Partner(s, write, send) }
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                GlassCard("", "home.days", Modifier.weight(1f)) {
                    Muted("我们已经相恋")
                    BigMetric(s.days?.let { "$it 天" } ?: "待确认", color = LocalFluentPalette.current.loveAccent)
                    Muted("始于 " + member.pair.loveStartDate.ifBlank { "待确认" })
                }
                GlassCard("", "home.meeting", Modifier.weight(1f).clickable(enabled = write) {
                    send(Intent.Edit(s.draft.copy(meetingDate = member.pair.nextMeetingDate, meetingNote = member.pair.nextMeetingNote)))
                    panel = Panel.Meeting
                }) {
                    Muted("距离下次见面")
                    BigMetric(when {
                        s.meetingDays == null -> "待约定"
                        s.meetingDays == 0L -> "就是今天"
                        s.meetingDays > 0L -> "${s.meetingDays} 天"
                        else -> "已过去 ${-s.meetingDays} 天"
                    })
                    Muted(member.pair.nextMeetingNote.ifBlank {
                        member.pair.nextMeetingDate.ifBlank { if (write) "点击约定见面日" else "一起计划下次见面" }
                    })
                }
            }
        }
        item {
            val orderedQuestions = remember(s.questions) {
                val pending = s.questions.filter { !it.mine }
                val rest = s.questions.filter { it.mine }
                pending + rest
            }
            val visibleQuestions = if (dailyExpanded) orderedQuestions else orderedQuestions.take(1)
            val hiddenCount = (orderedQuestions.size - visibleQuestions.size).coerceAtLeast(0)
            val pendingCount = s.questions.count { !it.mine }

            GlassCard("", "daily") {
                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    Heading("每日一问", Modifier.weight(1f))
                    if (pendingCount > 0) PillBadge("$pendingCount 条待答", Tone.Warning)
                    if (write) FluentButton("提问", ButtonStyle.Tonal, Modifier.testTag("daily.open"), Icons.Rounded.Add) {
                        panel = Panel.Ask
                    }
                }
                if (orderedQuestions.isEmpty()) Muted("写下今天想问对方的事，两人回答后解锁。")
                visibleQuestions.forEach { q ->
                    val locked = q.answers.isEmpty()
                    PillBadge(if (!locked) "双方已解锁" else if (q.mine) "等待对方" else "待回答",
                        if (locked) Tone.Warning else Tone.Success, icon = if (locked) Icons.Rounded.Lock else Icons.Rounded.LockOpen)
                    Text("“${q.title}”")
                    q.answers.forEach { Muted((if (it.authorId == member.uid) "我：" else "${member.partnerName}：") + it.content.orEmpty()) }
                    if (locked && !q.mine) Muted("🔒 你回答后即可查看 ${member.partnerName} 的答案")
                    if (write && !q.mine) Action("回答", "answer.open." + q.id) {
                        if (questionId != q.id) send(Intent.Edit(s.draft.copy(answer = "")))
                        questionId = q.id
                        panel = Panel.Answer
                    }
                }
                if (orderedQuestions.size > 1) {
                    FluentButton(
                        if (dailyExpanded) "收起历史问答" else "展开其余 $hiddenCount 条问答",
                        ButtonStyle.Ghost,
                        modifier = Modifier.fillMaxWidth().testTag("daily.toggle"),
                        icon = if (dailyExpanded) Icons.Rounded.ExpandLess else Icons.Rounded.ExpandMore,
                    ) { dailyExpanded = !dailyExpanded }
                }
            }
        }
    }, detail = {
        item {
            GlassCard("", "places") {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Heading("共同足迹地图", Modifier.weight(1f))
                    Action("交互地图", "places.map") { panel = Panel.Map }
                }
                ArcFootprintPreview(
                    member.partnerName,
                    s.partner?.city.orEmpty(),
                    s.myCity,
                    s.places,
                ) { panel = Panel.Map }
                Muted("已点亮 ${s.places.size} 处足迹")
                s.places.forEach { place ->
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Muted(place.title + " · " + display(place.createdAt), Modifier.weight(1f))
                        if (write) IconPill(Icons.Rounded.DeleteOutline, "删除足迹", "pin.del." + place.id) {
                            send(Intent.RemovePin(place.id))
                        }
                    }
                }
                if (write) FluentButton("标记足迹", ButtonStyle.Tonal, Modifier.testTag("pin.open"), Icons.Rounded.AddLocation) {
                    panel = Panel.Pin
                }
            }
        }
        item {
            Row(Modifier.height(IntrinsicSize.Min), horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                GlassCard("时光胶囊", "capsules", Modifier.weight(1f).fillMaxHeight().clickable { panel = Panel.Capsule }) {
                    Icon(Icons.Rounded.HourglassTop, null, tint = LocalFluentPalette.current.loveAccent)
                    Muted("${s.capsules.count { it.content == null }} 封封存中")
                }
                GlassCard("安全守护", "safety", Modifier.weight(1f).fillMaxHeight().clickable { panel = Panel.Safety }) {
                    Icon(Icons.Rounded.Shield, null, tint = LocalFluentPalette.current.success)
                    Muted(fence)
                }
            }
        }
        item {
            GlassCard("", "wishes") {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Heading("见面愿望清单", Modifier.weight(1f))
                    if (write) FluentButton("添加", ButtonStyle.Tonal, Modifier.testTag("wish.open"), Icons.Rounded.Add) {
                        panel = Panel.Wish
                    }
                }
                if (s.wishes.isEmpty()) Muted("还没有愿望")
                s.wishes.forEach { wish ->
                    val done = wish.done == 1
                    Row(Modifier.fillMaxWidth().testTag("done." + wish.id)
                        .toggleable(done, enabled = write, role = Role.Checkbox) { send(Intent.ToggleWish(wish.id, !done)) }
                        .padding(vertical = 4.dp), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
                        Checkbox(done, null)
                        Text(wish.title, Modifier.weight(1f), textDecoration = if (done) TextDecoration.LineThrough else null,
                            color = if (done) LocalFluentPalette.current.textSecondary else LocalFluentPalette.current.textPrimary)
                        if (write) IconPill(Icons.Rounded.Close, "删除愿望", "wish.del." + wish.id) {
                            send(Intent.RemoveWish(wish.id))
                        }
                    }
                }
            }
        }
    })
    panel?.let { selected ->
        val settings = LocalOpenSettings.current
        val d = s.draft
        fun edit(value: Draft) = send(Intent.Edit(value))
        fun save(intent: Intent) {
            send(intent)
            panel = null
        }
        FluentSheet(selected.title, { panel = null }, Modifier.testTag("home.sheet")) {
            when (selected) {
                Panel.Ask -> if (write) {
                    FluentInput("今天想问什么？", d.question, Modifier.testTag("question")) { edit(d.copy(question = it)) }
                    Action("提问", "ask", d.question.isNotBlank()) { save(Intent.Ask) }
                }
                Panel.Answer -> if (write) {
                    Text(s.questions.find { it.id == questionId }?.title.orEmpty())
                    FluentInput("你的答案", d.answer, Modifier.testTag("answer.$questionId"), lines = 4) { edit(d.copy(answer = it)) }
                    Action("提交答案", "submit.$questionId", d.answer.isNotBlank()) { save(Intent.Answer(questionId)) }
                }
                Panel.Pin -> if (write) {
                    FluentInput("地点名称", d.place, Modifier.testTag("place")) { edit(d.copy(place = it)) }
                    Action("分享当前位置并标记", "pin", d.place.isNotBlank()) { save(Intent.Pin) }
                }
                Panel.Wish -> if (write) {
                    FluentInput("见面一起做的事", d.wish, Modifier.testTag("wish")) { edit(d.copy(wish = it)) }
                    Action("加入心愿", "wish.add", d.wish.isNotBlank()) { save(Intent.Wish()) }
                }
                Panel.Capsule -> {
                    s.capsules.forEach { Text(it.content ?: "将在 ${display(it.unlockAt)} 开启") }
                    if (write) {
                        FluentInput("给未来的你", d.capsule, Modifier.testTag("capsule"), lines = 4) { edit(d.copy(capsule = it)) }
                        FluentInput("解锁日 · YYYY-MM-DD", d.date, Modifier.testTag("unlock")) { edit(d.copy(date = it)) }
                        Action("封存", "seal", d.capsule.isNotBlank() && d.date.isNotBlank()) { save(Intent.Seal) }
                    }
                }
                Panel.Safety -> {
                    Text(fence)
                    Muted("在隐私权限中设置自己的安全区和共享范围。")
                    Action("隐私权限", "safety.settings") { panel = null; settings() }
                }
                Panel.Meeting -> if (write) {
                    FluentInput("见面日期 · YYYY-MM-DD", d.meetingDate, Modifier.testTag("meeting.date")) { edit(d.copy(meetingDate = it)) }
                    FluentInput("计划备注（如：虹桥接机）", d.meetingNote, Modifier.testTag("meeting.note")) { edit(d.copy(meetingNote = it)) }
                    FluentButton("保存约定", ButtonStyle.Primary, Modifier.fillMaxWidth().testTag("meeting.save"),
                        enabled = d.meetingDate.isNotBlank()) {
                        save(Intent.SaveMeeting(d.meetingDate, d.meetingNote))
                    }
                }
                Panel.Map -> {
                    if (!LocalInspectionMode.current) Box(Modifier.clip(RoundedCornerShape(14.dp))) { Footprints(s.places) }
                    Muted("共 ${s.places.size} 处打卡足迹")
                }
            }
        }
    }
}

/** 动画只响应主动点击，重组不会重复发送想念。 */
@Composable
private fun Partner(s: State, write: Boolean, send: (Intent) -> Unit) {
    val p = s.partner
    val member = LocalMember.current
    val pulse = remember { Animatable(1f) }
    val scope = rememberCoroutineScope()
    HeroGlassCard("partner") {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Box(Modifier.size(44.dp).clip(CircleShape)) {
                if (s.partnerAvatar != null) LoomiImage(s.partnerAvatar, member.partnerName, Modifier.fillMaxSize())
                else GradientAvatar(member.partnerName, 44.dp)
            }
            Column(Modifier.weight(1f)) {
                Heading("${member.partnerName} · " + p?.city.orEmpty().ifBlank { "城市未共享" })
                Muted(if (p == null || p.weatherSummary.isBlank()) "天气未共享" else "${p.weatherSummary}  ${p.tempC} ℃")
            }
            if (write) FluentButton("想你了", ButtonStyle.Love, Modifier.testTag("nudge")
                .graphicsLayer { scaleX = pulse.value; scaleY = pulse.value }, Icons.Rounded.Favorite) {
                send(Intent.Nudge)
                scope.launch {
                    pulse.snapTo(1.08f)
                    pulse.animateTo(1f, spring(dampingRatio = .34f))
                }
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FlowRow(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                PillBadge(s.distance.ifBlank { "距离未共享" }, Tone.Primary, icon = Icons.Rounded.Place)
                if (p != null) {
                    val lowBat = p.batteryPct in 1..20 && p.isCharging == 0
                    PillBadge(if (p.batteryPct > 0) "电量 ${p.batteryPct}%" else "电量未知",
                        if (lowBat) Tone.Danger else Tone.Success, icon = Icons.Rounded.BatteryFull)
                    if (p.isCharging == 1) PillBadge("充电中", Tone.Success, icon = Icons.Rounded.Bolt)
                    if (p.dndEnabled == 1) PillBadge("勿扰已开", Tone.Warning, icon = Icons.Rounded.NotificationsOff)
                    if (p.goodnightAt > 0) PillBadge(display(p.goodnightAt) + " 晚安", Tone.Love, icon = Icons.Rounded.Bedtime)
                }
            }
            if (write) PillBadge("晚安", Tone.Love, Modifier.clip(CircleShape).clickable { send(Intent.Night) }.testTag("night"), Icons.Rounded.Bedtime)
        }
    }
}

@Preview @Composable
private fun HomePreview() {
    FluentGlassTheme { HomeScreen(State()) {} }
}
