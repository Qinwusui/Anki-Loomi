package com.anki.loomi.home

import com.anki.loomi.designsystem.LocalDecisions

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Reply
import androidx.compose.material.icons.rounded.*
import androidx.compose.animation.animateColorAsState
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.spring
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.relocation.BringIntoViewRequester
import androidx.compose.foundation.relocation.bringIntoViewRequester
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.platform.LocalInspectionMode
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextDecoration
import androidx.compose.ui.text.style.TextOverflow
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
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.anki.loomi.designsystem.*
import com.anki.loomi.model.*
import org.koin.compose.viewmodel.koinViewModel
import kotlinx.coroutines.delay
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/** 传情使用独立弹层，未装配的宿主不显示无效入口。 */
val LocalOpenDesk = staticCompositionLocalOf<(() -> Unit)?> { null }

private fun display(seconds: Long): String =
    Instant.ofEpochSecond(seconds).atZone(ZoneId.systemDefault()).toLocalDateTime().toString().replace("T", " ")

/** 仅路由层依赖 ViewModel，直接进入聊天由宿主的 [onOpenChat] 处理。 */
@Composable
fun HomeRoute(
    onOpenChat: () -> Unit,
    dailyTargetId: String? = null,
    dailyTargetTick: Int = 0,
    onDailyTargetConsumed: () -> Unit = {},
    onQuoteToChat: (QuotedQuestion) -> Unit = {},
): Unit {
    val vm = koinViewModel<HomeViewModel>()
    val state by vm.state.collectAsStateWithLifecycle()
    val member = LocalMember.current
    // 导航恢复可能比会员信息流更早，冷静期的第一帧也不得展示上一对的位置。
    val current = remember(state, member.key, member.writable) {
        when {
            member.key != state.memberKey -> State()
            member.writable -> state.visibleAt(now())
            else -> state.copy(partner = null, myPresence = null, myCity = "", distance = "", locationShared = false,
                meeting = null, myArrival = null, peerArrival = null)
        }
    }
    LifecycleResumeEffect(member.key, member.writable) {
        vm.accept(Intent.MeetingVisible(member.writable))
        onPauseOrDispose { vm.accept(Intent.MeetingVisible(false)) }
    }
    Notices(vm.effects)
    HomeScreen(
        s = current,
        onOpenChat = onOpenChat,
        dailyTargetId = dailyTargetId,
        dailyTargetTick = dailyTargetTick,
        onDailyTargetConsumed = onDailyTargetConsumed,
        onQuoteToChat = onQuoteToChat,
        send = vm::accept,
    )
}

private enum class Panel(val title: String) {
    Ask("每日一问"), Answer("写下答案"), Pin("标记足迹"), Capsule("时光胶囊"),
    Safety("安全守护"), Wish("添加见面愿望"), Meeting("约定下次见面"), Map("共同足迹交互地图")
}

/** 手机和平板均从伴侣卡通过 [onOpenChat] 进入聊天，宽屏把地图与见面计划放在第二栏。 */
@Composable
fun HomeScreen(
    s: State,
    onOpenChat: () -> Unit,
    dailyTargetId: String? = null,
    dailyTargetTick: Int = 0,
    onDailyTargetConsumed: () -> Unit = {},
    onQuoteToChat: (QuotedQuestion) -> Unit = {},
    send: (Intent) -> Unit,
): Unit {
    val member = LocalMember.current
    val write = member.writable
    val assistant = LocalLifeAI.current?.takeIf { write }
    var panel by rememberSaveable { mutableStateOf<Panel?>(null) }
    var expandedMap by rememberSaveable(member.key, write) { mutableStateOf(false) }
    var questionId by rememberSaveable { mutableStateOf("") }
    var dailyExpanded by rememberSaveable { mutableStateOf(false) }
    var highlightedQuestionId by remember { mutableStateOf<String?>(null) }
    var meetingPickerOpen by remember { mutableStateOf(false) }
    var capsulePickerOpen by remember { mutableStateOf(false) }
    val listState = rememberLazyListState()
    val navigationInset = if (LocalTablet.current) 0.dp else LocalNavInset.current
    val inset = with(LocalDensity.current) { navigationInset.roundToPx() }
    // 预取的列表项并不代表用户在看地图。排除浮动导航遮挡和其他抽屉覆盖。
    val mapInView by remember(listState, inset) {
        derivedStateOf {
            val layout = listState.layoutInfo
            layout.visibleItemsInfo.any {
                it.key == "location" && it.offset < layout.viewportEndOffset - inset &&
                    it.offset + it.size > layout.viewportStartOffset
            }
        }
    }
    val dispatch by rememberUpdatedState(send)
    if (write && panel == null && (expandedMap || mapInView)) {
        LifecycleResumeEffect(member.key) {
            dispatch(Intent.MapVisible(true))
            onPauseOrDispose { dispatch(Intent.MapVisible(false)) }
        }
    }
    if (write && expandedMap) {
        FullLocationMap(s, { send(Intent.RefreshLocation) }) { expandedMap = false }
    }
    val bringIntoView = remember { BringIntoViewRequester() }
    LaunchedEffect(dailyTargetTick, dailyTargetId) {
        val target = dailyTargetId ?: return@LaunchedEffect
        dailyExpanded = true
        expandedMap = false
        panel = null
        highlightedQuestionId = target
        withFrameNanos {}
        listState.animateScrollToItem(3)
        withFrameNanos {}
        withFrameNanos {}
        bringIntoView.bringIntoView()
        onDailyTargetConsumed()
    }
    LaunchedEffect(highlightedQuestionId) {
        val target = highlightedQuestionId ?: return@LaunchedEffect
        delay(1600)
        if (highlightedQuestionId == target) highlightedQuestionId = null
    }
    val fence = when {
        s.partner?.geofenceLabel.isNullOrBlank() -> "安全区状态未共享"
        s.partnerStale -> "定位已过时，安全区状态待确认"
        else -> s.partner.geofenceLabel
    }
    FluentPage("home", top = {
        FluentTopBar("此刻 · 异地空间站", s.partner?.updatedAt?.takeIf { it > 0 }?.let {
            "同步于 " + display(it)
        } ?: "等待对方分享近况") {
            IconPill(Icons.Rounded.Refresh, "刷新", "home.refresh") { send(Intent.Refresh) }
        }
    }, listState = listState, master = {
        item {
            Column(verticalArrangement = Arrangement.spacedBy(10.dp)) {
                Partner(s, write, onOpenChat, send)
                if (assistant != null) Actions {
                    FluentButton("生活助手", ButtonStyle.Primary, Modifier.testTag("life.home")) { assistant.open("") }
                    Action("月报与年报", "life.review") { assistant.open("review") }
                    Action("计划约会", "life.date") { assistant.open("date") }
                }
            }
        }
        item(key = "location") {
            LocationCard(s, write, mapInView && !expandedMap && panel == null,
                onRefresh = { send(Intent.RefreshLocation) }, onExpand = { expandedMap = true },
                onMeeting = { send(Intent.MeetingChange(it)) })
        }
        if (member.writable) item(key = "decision") { LocalDecisions.current?.home?.invoke() }
        item {
            Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                GlassCard("", "home.days", Modifier.weight(1f)) {
                    Muted("我们已经相恋")
                    BigMetric(s.days?.let { "$it 天" } ?: "待确认", color = LocalFluentPalette.current.loveAccent)
                    Muted("始于 " + member.pair.loveStartDate.ifBlank { "待确认" })
                }
                GlassCard("", "home.meeting", Modifier.weight(1f).clickable(enabled = write) {
                    val initial = initialMeetingDate(member.pair.nextMeetingDate, LocalDate.now())
                    send(Intent.Edit(s.draft.copy(meetingDate = initial.toString(), meetingNote = member.pair.nextMeetingNote)))
                    meetingPickerOpen = false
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
                if (assistant != null) Action("生成 30 天话题", "life.daily") { assistant.open("daily") }
                if (orderedQuestions.isEmpty()) Muted("写下今天想问对方的事，两人回答后解锁。")
                val palette = LocalFluentPalette.current
                visibleQuestions.forEach { q ->
                    val locked = q.answers.isEmpty()
                    val targetHighlight by animateColorAsState(
                        if (q.id == highlightedQuestionId) palette.primary.copy(alpha = .12f) else Color.Transparent,
                        label = "dailyTarget",
                    )
                    Column(
                        Modifier.fillMaxWidth().clip(RoundedCornerShape(12.dp))
                            .background(targetHighlight)
                            .then(if (q.id == highlightedQuestionId) Modifier.bringIntoViewRequester(bringIntoView) else Modifier)
                            .testTag("daily.question." + q.id).padding(vertical = 4.dp),
                        verticalArrangement = Arrangement.spacedBy(4.dp),
                    ) {
                        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            PillBadge(if (!locked) "双方已解锁" else if (q.mine) "等待对方" else "待回答",
                                if (locked) Tone.Warning else Tone.Success, icon = if (locked) Icons.Rounded.Lock else Icons.Rounded.LockOpen)
                            if (!locked && write) {
                                IconPill(Icons.AutoMirrored.Rounded.Reply, "引用到聊天", "daily.quote." + q.id) {
                                    onQuoteToChat(QuotedQuestion(
                                        id = q.id,
                                        title = q.title,
                                        answers = q.answers.map { QuotedAnswer(it.authorId.orEmpty(), it.content.orEmpty()) },
                                    ))
                                }
                            }
                        }
                        Text("“${q.title}”")
                        q.answers.forEach { Muted((if (it.authorId == member.uid) "我：" else "${member.partnerName}：") + it.content.orEmpty()) }
                        if (!locked && assistant != null) Action("一起看答案解读", "life.reflect." + q.id) {
                            assistant.open("reflect", ids = listOf(q.id))
                        }
                        if (locked && !q.mine) Muted("🔒 你回答后即可查看 ${member.partnerName} 的答案")
                        if (write && !q.mine) Action("回答", "answer.open." + q.id) {
                            if (questionId != q.id) send(Intent.Edit(s.draft.copy(answer = "")))
                            questionId = q.id
                            panel = Panel.Answer
                        }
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
                        if (write) LinkToChat("place", place.id)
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
                GlassCard("时光胶囊", "capsules", Modifier.weight(1f).fillMaxHeight().clickable {
                    send(Intent.Edit(s.draft.copy(date = initialCapsuleDate(s.draft.date, LocalDate.now()).toString())))
                    capsulePickerOpen = false
                    panel = Panel.Capsule
                }) {
                    Icon(Icons.Rounded.HourglassTop, null, tint = LocalFluentPalette.current.loveAccent)
                    Muted("${s.capsules.count { it.content == null }} 封封存中")
                }
                GlassCard("安全守护", "safety", Modifier.weight(1f).fillMaxHeight().clickable { panel = Panel.Safety }) {
                    val palette = LocalFluentPalette.current
                    Icon(Icons.Rounded.Shield, null, tint = when {
                        s.partnerStale || fence == "位置待确认" -> palette.warning
                        fence == "已到安全区域" -> palette.success
                        else -> palette.textSecondary
                    })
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
                if (assistant != null) Action("拆解心愿与储蓄目标", "life.wish") { assistant.open("wish") }
                if (s.wishes.isEmpty()) Muted("还没有愿望")
                s.wishes.forEach { wish ->
                    val done = wish.done == 1
                    Row(Modifier.fillMaxWidth().testTag("done." + wish.id)
                        .toggleable(done, enabled = write, role = Role.Checkbox) { send(Intent.ToggleWish(wish.id, !done)) }
                        .padding(vertical = 4.dp), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
                        Checkbox(done, null)
                        Text(wish.title, Modifier.weight(1f), textDecoration = if (done) TextDecoration.LineThrough else null,
                            color = if (done) LocalFluentPalette.current.textSecondary else LocalFluentPalette.current.textPrimary)
                        if (write) LinkToChat("wish", wish.id)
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
        FluentSheet(
            selected.title, { panel = null }, Modifier.testTag("home.sheet"),
            sheetGesturesEnabled = selected != Panel.Map,
        ) {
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
                        HomeDateField(
                            label = "解锁日",
                            date = parseDateOrNull(d.date),
                            modifier = Modifier.testTag("unlock"),
                        ) { capsulePickerOpen = true }
                        if (capsulePickerOpen) {
                            val today = LocalDate.now()
                            HomeDatePicker(
                                minDate = today.plusDays(1),
                                initialDate = initialCapsuleDate(d.date, today),
                                tag = "unlock.picker",
                                onCancel = { capsulePickerOpen = false },
                                onConfirm = { date ->
                                    edit(d.copy(date = date.toString()))
                                    capsulePickerOpen = false
                                },
                            )
                        }
                        Action("封存", "seal", d.capsule.isNotBlank() && d.date.isNotBlank()) { save(Intent.Seal) }
                    }
                }
                Panel.Safety -> {
                    Text(fence)
                    Muted("在隐私权限中设置自己的安全区和共享范围。")
                    Action("隐私权限", "safety.settings") { panel = null; settings() }
                }
                Panel.Meeting -> if (write) {
                    val today = LocalDate.now()
                    HomeDateField(
                        label = "见面日期",
                        date = parseDateOrNull(d.meetingDate),
                        modifier = Modifier.testTag("meeting.date"),
                    ) { meetingPickerOpen = true }
                    if (meetingPickerOpen) {
                        HomeDatePicker(
                            minDate = today,
                            initialDate = initialMeetingDate(d.meetingDate, today),
                            tag = "meeting.picker",
                            onCancel = { meetingPickerOpen = false },
                            onConfirm = { date ->
                                edit(d.copy(meetingDate = date.toString()))
                                meetingPickerOpen = false
                            },
                        )
                    }
                    FluentInput("计划备注（如：虹桥接机）", d.meetingNote, Modifier.testTag("meeting.note")) { edit(d.copy(meetingNote = it)) }
                    FluentButton("保存约定", ButtonStyle.Primary, Modifier.fillMaxWidth().testTag("meeting.save"),
                        enabled = d.meetingDate.isNotBlank()) {
                        save(Intent.SaveMeeting(d.meetingDate, d.meetingNote))
                    }
                }
                Panel.Map -> {
                    // 矮窗口先保留标题、关闭按钮和足迹计数，剩余高度交给地图。
                    if (!LocalInspectionMode.current) CartoBasemap(
                        modifier = Modifier
                            .weight(1f, fill = false)
                            .fillMaxWidth()
                            .height(340.dp)
                            .clip(RoundedCornerShape(14.dp)),
                    ) { Footprints(s.places) }
                    Muted("共 ${s.places.size} 处打卡足迹")
                }
            }
        }
    }
}

/** 只读日期字段：点击后在当前毛玻璃抽屉内展开日历，不允许键盘手输。 */
@Composable
private fun HomeDateField(
    label: String,
    date: LocalDate?,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val p = LocalFluentPalette.current
    val shape = RoundedCornerShape(16.dp)
    Row(
        modifier.fillMaxWidth().clip(shape).background(p.cardSurface.copy(.78f))
            .border(1.dp, p.borderHighlight.copy(.45f), shape)
            .clickable(role = Role.Button, onClick = onClick)
            .padding(horizontal = 12.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        Text(label, color = p.textSecondary, fontSize = 12.sp)
        Text(
            date?.let(::displayDate) ?: "选择日期",
            Modifier.weight(1f),
            color = if (date != null) p.textPrimary else p.textSecondary,
            fontSize = 13.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis,
        )
        Icon(Icons.Rounded.CalendarMonth, "选择日期", tint = p.primary, modifier = Modifier.size(18.dp))
    }
}

/** 适配当前主题的 Material3 日历选择器，日期范围由 FromDateSelectableDates 约束。 */
@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun HomeDatePicker(
    minDate: LocalDate,
    initialDate: LocalDate,
    tag: String,
    onCancel: () -> Unit,
    onConfirm: (LocalDate) -> Unit,
) {
    val state = rememberDatePickerState(
        initialSelectedDateMillis = dateToPickerMillis(initialDate),
        selectableDates = remember(minDate) { FromDateSelectableDates(minDate) },
    )
    val bringIntoView = remember { BringIntoViewRequester() }
    LaunchedEffect(tag) {
        withFrameNanos {}
        bringIntoView.bringIntoView()
    }
    Column(
        Modifier.fillMaxWidth().bringIntoViewRequester(bringIntoView).testTag(tag),
        verticalArrangement = Arrangement.spacedBy(8.dp),
    ) {
        DatePicker(state = state, showModeToggle = false, modifier = Modifier.fillMaxWidth())
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp, Alignment.End)) {
            FluentButton("取消", ButtonStyle.Ghost, Modifier.testTag("$tag.cancel"), onClick = onCancel)
            FluentButton("确定", ButtonStyle.Primary, Modifier.testTag("$tag.confirm"),
                enabled = state.selectedDateMillis != null) {
                state.selectedDateMillis?.let { onConfirm(pickerMillisToDate(it)) }
            }
        }
    }
}

/** [write] 只控制发送操作，只读时仍可通过 [onOpenChat] 查看聊天记录。 */
@Composable
private fun Partner(s: State, write: Boolean, onOpenChat: () -> Unit, send: (Intent) -> Unit) {
    val p = s.partner
    val member = LocalMember.current
    val openSettings = LocalOpenSettings.current
    val pulse = remember { Animatable(1f) }
    val scope = rememberCoroutineScope()
    val moment = LocalMoment.current.takeIf { write }
    HeroGlassCard("partner") {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            Box(Modifier.size(48.dp).clip(CircleShape).patAvatar(moment, "home.pat")) {
                if (s.partnerAvatar != null) LoomiImage(s.partnerAvatar, member.partnerName, Modifier.fillMaxSize())
                else GradientAvatar(member.partnerName, 48.dp)
            }
            Column(Modifier.weight(1f)) {
                Heading("${member.partnerName} · ${cityLabel(p)}")
                Muted(weatherLabel(p))
                val openDesk = LocalOpenDesk.current
                if (write && openDesk != null) {
                    FluentButton("传情", ButtonStyle.Ghost, Modifier.testTag("home.desk"), onClick = openDesk)
                }
            }
            // 以较宽的按钮为准，系统字号变化时两枚胶囊保持对齐。
            Column(Modifier.width(IntrinsicSize.Max), verticalArrangement = Arrangement.spacedBy(8.dp)) {
                if (write) {
                    FluentButton(
                        "想你", ButtonStyle.Tonal, Modifier.fillMaxWidth().testTag("nudge")
                            .graphicsLayer { scaleX = pulse.value; scaleY = pulse.value },
                        icon = Icons.Rounded.Favorite,
                    ) {
                        send(Intent.Nudge)
                        scope.launch {
                            pulse.snapTo(1.08f)
                            pulse.animateTo(1f, spring(dampingRatio = .34f))
                        }
                    }
                }
                Box {
                    FluentButton(
                        "聊天", ButtonStyle.Tonal, Modifier.fillMaxWidth().testTag("home.chat"),
                        icon = Icons.Rounded.ChatBubble, onClick = onOpenChat,
                    )
                    val unread = LocalChatUnread.current
                    if (unread > 0) Badge(Modifier.align(Alignment.TopEnd).offset(5.dp, (-5).dp)
                        .testTag("home.chat.unread"), containerColor = LocalFluentPalette.current.danger) {
                        Text(if (unread > 99) "99+" else unread.toString(), maxLines = 1)
                    }
                }
            }
        }
        if (moment != null) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Muted(moment.summary.ifBlank { "点头像，给对方摸摸头" }, Modifier.weight(1f).testTag("home.moment.summary"))
                FluentButton("心情", ButtonStyle.Ghost, Modifier.testTag("home.moment"), onClick = moment.edit)
            }
        }
        val myCity = if (s.locationShared) cityLabel(s.myPresence) else "未共享"
        val myWeather = if (s.weatherShared) weatherLabel(s.myPresence) else "天气未共享"
        Muted("我 · $myCity · $myWeather", Modifier.testTag("home.me"))
        if (write && !s.locationShared) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Muted("可仅共享城市，双方共享精确位置后显示距离", Modifier.weight(1f))
                Action("去设置", "home.location.settings") { openSettings() }
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FlowRow(Modifier.weight(1f), horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
                PillBadge(s.distance.ifBlank { "距离未共享" },
                    if (s.myStale || s.partnerStale) Tone.Warning else Tone.Primary, icon = Icons.Rounded.Place)
                if (p != null) {
                    val lowBat = p.batteryPct in 1..20 && p.isCharging == 0
                    PillBadge(if (p.batteryPct > 0) "电量 ${p.batteryPct}%" else "电量未知",
                        if (lowBat) Tone.Danger else Tone.Success, icon = Icons.Rounded.BatteryFull)
                    if (p.isCharging == 1) PillBadge("充电中", Tone.Success, icon = Icons.Rounded.Bolt)
                    if (p.dndEnabled == 1) PillBadge("勿扰已开", Tone.Warning, icon = Icons.Rounded.NotificationsOff)
                    if (p.goodnightAt > 0) PillBadge(display(p.goodnightAt) + " 晚安", Tone.Love, icon = Icons.Rounded.Bedtime)
                }
            }
            if (write) FluentButton("晚安", ButtonStyle.Love, Modifier.testTag("night"), Icons.Rounded.Bedtime) {
                send(Intent.Night)
            }
        }
    }
}

@Preview @Composable
private fun HomePreview() {
    FluentGlassTheme { HomeScreen(State(), onOpenChat = {}) {} }
}
