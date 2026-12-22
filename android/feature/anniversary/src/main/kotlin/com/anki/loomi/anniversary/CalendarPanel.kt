package com.anki.loomi.anniversary

import android.Manifest
import android.app.NotificationManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.NavigateBefore
import androidx.compose.material.icons.automirrored.rounded.NavigateNext
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.anki.loomi.designsystem.*
import com.anki.loomi.model.*
import java.time.LocalDate
import java.time.ZoneId

/** 仅在编辑面板打开期间保留输入，明确区分系列与单次修改。 */
private data class Editor(val row: PersonalPlan?, val anchor: LocalDate?, val day: LocalDate, val seed: CommandForm.Calendar? = null)

/** 月视图显示点选日，周与列表按时间顺序列出所选范围内的安排。 */
@Composable
internal fun CalendarPanel(s: CalendarState, today: LocalDate, exchange: () -> Unit,
    close: () -> Unit, initialId: String? = null, send: (CalendarIntent) -> Unit): Unit {
    val tag = if (initialId == null) "life.calendar" else "life.link"
    val member = LocalMember.current
    val date = s.selected ?: today
    val enabled = member.writable && s.ready && !s.busy
    var editor by remember(s.saved) { mutableStateOf<Editor?>(null) }
    // 不在详情导航状态持有已撤回的伴侣日程内容。
    var detail by remember(s.saved) { mutableStateOf<Pair<String, LocalDate?>?>(initialId?.let { it to null }) }
    var all by remember { mutableStateOf(false) }
    var device by remember(member.key) { mutableStateOf(false) }
    if (device) {
        DeviceCalendarPanel(s, date, close, send) { device = false }
        return
    }
    val edit = editor
    val selected = detail
    if (edit != null) {
        FluentSheet(if (edit.row == null) "新建安排" else "编辑日程", close, Modifier.testTag(tag),
            sheetGesturesEnabled = false, onBack = { editor = null }, backTag = "cal.back", backEnabled = !s.busy) {
            CalendarEditor(edit, s, send)
        }
        return
    }
    if (selected != null) {
        val row = s.all.find { it.item.id == selected.first }
        if (row != null) {
            CalendarDetails(row, selected.second, s, close, tag, { if (initialId != null) close() else detail = null }, {
                editor = Editor(row, it, date)
            }, send)
            return
        }
    }
    val marks = remember(s.dates, s.ownDays, s.partnerDays) {
        (s.dates + s.ownDays.map { CalendarLine(it, "我的经期 · 只读") } +
            s.partnerDays.map { CalendarLine(it, "伴侣经期 · 授权只读") }).sortedBy { it.date }
    }
    val lines = remember(marks, date, s.mode) {
        val first = date.minusDays(date.dayOfWeek.value - 1L)
        marks.filter {
            when (s.mode) {
                CalendarMode.Month -> it.date == date
                CalendarMode.List -> it.date.withDayOfMonth(1) == date.withDayOfMonth(1)
                CalendarMode.Week -> it.date >= first && it.date < first.plusWeeks(1)
            }
        }
    }
    FluentSheet(if (all) "管理全部日程" else "日历", close, Modifier.testTag(tag), sheetGesturesEnabled = false,
        onBack = if (all) ({ all = false }) else null, headerActions = {
            FluentMoreMenu(buildList {
                add(FluentMenuItem("今天", "cal.today") { send(CalendarIntent.Browse(today, s.mode)) })
                add(FluentMenuItem(if (all) "返回日期" else "管理全部", "cal.manage") { all = !all })
                add(FluentMenuItem("系统日历同步", "cal.device", enabled = enabled) { device = true })
                add(FluentMenuItem("加密交换", "cal.exchange", enabled = enabled, onClick = exchange))
                if (s.failed || !s.online) add(FluentMenuItem("刷新日历", "cal.retry") { send(CalendarIntent.Refresh) })
            }, tag = "cal.menu")
        }) {
        LazyColumn(Modifier.fillMaxWidth().testTag("cal.body"), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            item {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    CalendarMode.entries.forEach { mode ->
                        FluentChip(mode.title, selected = mode == s.mode, tag = "cal.$mode", onClick = {
                            send(CalendarIntent.Browse(date, mode))
                        })
                    }
                }
                FluentButton("新建安排", ButtonStyle.Primary, Modifier.testTag("cal.add"), enabled = enabled) {
                    editor = Editor(null, null, date)
                }
                Muted(if (s.online) "新增仅本机 · 同步或邀请前请核对内容" else "新增仅本机 · 已同步的个人日程可离线修改")
            }
            if (all) {
                items(s.all, key = { it.item.id }) { row ->
                    val item = row.item
                    FluentListRow(item.plan.title, subtitle = "${item.plan.date} · ${item.syncLabel(s)}", showChevron = true, tag = "cal.manage.${item.id}") {
                        detail = item.id to null
                    }
                }
            } else {
                item {
                    val weekly = s.mode == CalendarMode.Week
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        FluentIconButton(Icons.AutoMirrored.Rounded.NavigateBefore, if (weekly) "上周" else "上月", "cal.prev", enabled = date.year > 1900) {
                            send(CalendarIntent.Browse(if (weekly) date.minusWeeks(1) else date.minusMonths(1), s.mode))
                        }
                        FluentIconButton(Icons.AutoMirrored.Rounded.NavigateNext, if (weekly) "下周" else "下月", "cal.next", enabled = date.year < 9999) {
                            send(CalendarIntent.Browse(if (weekly) date.plusWeeks(1) else date.plusMonths(1), s.mode))
                        }
                    }
                    Heading("$date · ${ZoneId.systemDefault().id}")
                    if (s.mode != CalendarMode.List) {
                        val marked = remember(marks) { marks.mapTo(hashSetOf()) { it.date } }
                        DayGrid(date, weekly, marked) { send(CalendarIntent.Browse(it, s.mode)) }
                    }
                }
                if (lines.isEmpty()) item { Muted("暂无安排") }
                items(lines) { line ->
                    val row = line.row
                    if (row == null) FluentListRow(line.title, subtitle = line.date.toString())
                    else FluentListRow(line.title, subtitle = line.date.toString(), showChevron = true,
                        tag = "cal.line.${row.item.id}.${line.anchor}.${line.date}") { detail = row.item.id to line.anchor }
                }
            }
        }
    }
}

/** 星期一为一周起点。大字与窄屏下允许横向滚动，保留 48dp 点击区域。 */
@Composable
private fun DayGrid(date: LocalDate, weekly: Boolean, marked: Set<LocalDate>, pick: (LocalDate) -> Unit): Unit {
    val origin = if (weekly) date else date.withDayOfMonth(1)
    val first = origin.minusDays(origin.dayOfWeek.value - 1L)
    val palette = LocalFluentPalette.current
    val weeks = if (weekly) 1 else (origin.dayOfWeek.value - 1 + origin.lengthOfMonth() + 6) / 7
    Column(Modifier.horizontalScroll(rememberScrollState())) {
        Row {
            "一二三四五六日".forEach { Box(Modifier.width(48.dp), contentAlignment = Alignment.Center) { Muted(it.toString()) } }
        }
        repeat(weeks) { week ->
            Row {
                repeat(7) { column ->
                    val day = first.plusDays(week * 7L + column)
                    val label = if (day in marked) "有安排" else "无安排"
                    val active = day == date
                    val background = palette.primary.copy(if (active) .18f else 0f)
                    Box(Modifier.width(48.dp).heightIn(min = 48.dp).background(background)
                        .testTag("cal.day.$day").semantics { contentDescription = "$day $label" }
                        .clickable { pick(day) }, contentAlignment = Alignment.Center) {
                        if (!weekly && day.month != date.month) Muted(day.dayOfMonth.toString())
                        else Text(day.dayOfMonth.toString() + if (day in marked) "·" else "")
                    }
                }
            }
        }
    }
}

private fun CalendarItem.syncLabel(state: CalendarState): String = when {
    revision == 0L -> "仅本机"
    id in state.pendingEdits -> "有修改待同步 · 见生活待处理"
    else -> "已同步 · ${status.label}"
}

/** 邀请和迁移使用同一预览，含所有单次例外。提醒不属于预览协议。 */
@Composable
internal fun PlanPreview(plan: Plan): Unit {
    Heading("${plan.kind.label} · ${plan.title}")
    Text("${plan.date}  ${plan.start}–" + (if (plan.end <= plan.start) "次日 " else "") + "${plan.end}  ${plan.zone}")
    val rhythm = remember(plan) {
        if (plan.rhythm != Rhythm.Rotation) plan.rhythm.label
        else "从首日起每 ${plan.rotation.length} 天循环 · " +
            plan.rotation.map { if (it == '1') "班" else "休" }.joinToString(" ")
    }
    Muted(rhythm)
    plan.changes.forEach {
        Muted("${it.anchor}  " + if (it.date.isEmpty()) "取消" else "改为 ${it.date}  ${it.start}–${it.end}")
    }
}

/** 待处理只显示邀请预览，不会自动开启提醒或写入系统日历。 */
@Composable
internal fun CalendarInbox(s: CalendarState, send: (CalendarIntent) -> Unit): Unit {
    if (s.failed) FluentListRow("日历未能更新 · 重试", tag = "cal.retry") { send(CalendarIntent.Refresh) }
    if (s.problem.isNotEmpty()) Muted(s.problem)
    s.inbox.forEach { item ->
        PlanPreview(item.plan)
        Muted("接受后加入恋屿日历，不开启提醒")
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FluentButton("接受并加入", ButtonStyle.Primary, Modifier.testTag("cal.accept.${item.id}"), enabled = s.online && !s.busy) {
                send(CalendarIntent.Remote(item, PlanAction.Accept))
            }
            FluentButton("拒绝", ButtonStyle.Ghost, Modifier.testTag("cal.decline.${item.id}"), enabled = s.online && !s.busy) {
                send(CalendarIntent.Remote(item, PlanAction.Decline))
            }
        }
    }
}

@Composable
private fun CalendarDetails(row: PersonalPlan, anchor: LocalDate?, s: CalendarState, close: () -> Unit, tag: String, back: () -> Unit,
    edit: (LocalDate?) -> Unit, send: (CalendarIntent) -> Unit): Unit {
    val item = row.item
    val mine = item.owner == LocalMember.current.uid
    val local = item.revision == 0L
    val shared = item.status == PlanStatus.Accepted || item.status == PlanStatus.Pending
    var deleting by remember { mutableStateOf(false) }
    val enabled = !s.busy && s.ready && item.id !in s.pendingEdits
    FluentSheet("日程详情", close, Modifier.testTag(tag), onBack = back, backTag = "cal.back", backEnabled = !s.busy,
        headerActions = {
            val menu = buildList {
                if (mine && shared && (row.atStart || row.minutes > 0)) {
                    add(FluentMenuItem("关闭本机提醒", "cal.mute", enabled = enabled) {
                        send(CalendarIntent.Save(item, item.plan, 0, item.id))
                    })
                }
                if (mine && !shared) {
                    if (anchor != null && item.plan.rhythm != Rhythm.Once) {
                        add(FluentMenuItem("只改 $anchor 这次", "cal.single", enabled = enabled) { edit(anchor) })
                    }
                    add(FluentMenuItem("编辑日程", "cal.edit", enabled = enabled) { edit(null) })
                    if (local) add(FluentMenuItem("确认同步以上内容 · 仅自己", "cal.sync", enabled = enabled && s.online) {
                        send(CalendarIntent.Remote(item, PlanAction.Save))
                    })
                    if (!deleting) add(FluentMenuItem("删除日程", "cal.delete", destructive = true,
                        enabled = enabled && (local || s.online)) { deleting = true })
                }
            }
            if (menu.isNotEmpty()) FluentMoreMenu(menu, tag = "cal.detail.menu")
        }) {
        PlanPreview(item.plan)
        Text(item.syncLabel(s))
        if (row.atStart || row.minutes > 0) Muted(if (row.atStart) "本机开始时提醒" else "本机提前 ${row.minutes} 分钟提醒")
        if (s.problem.isNotEmpty()) Muted(s.problem)
        if (deleting && mine && !shared) {
            FluentButton("确认删除全部期次", ButtonStyle.Danger, Modifier.testTag("cal.delete"),
                enabled = enabled && (local || s.online)) {
                if (local) send(CalendarIntent.Remove(item))
                else send(CalendarIntent.Remote(item, PlanAction.Delete))
            }
        } else if (mine && !shared) {
            Muted("邀请将向伴侣展示以上安排及所有例外。对方接受后才加入，不同步提前提醒。")
            FluentButton("确认邀请伴侣", ButtonStyle.Primary, Modifier.testTag("cal.invite"), enabled = enabled && s.online) {
                send(CalendarIntent.Remote(item, PlanAction.Invite))
            }
        } else {
            Muted(if (mine) "修改内容前请先撤回，更新后需重新邀请。" else "这是伴侣的日程。退出后会从你的安排中移除。")
            FluentButton(if (mine) "撤回邀请并移除对方安排" else "退出日程", ButtonStyle.Danger,
                Modifier.testTag("cal.withdraw"), enabled = enabled && s.online) {
                send(CalendarIntent.Remote(item, if (mine) PlanAction.Withdraw else PlanAction.Decline))
            }
        }
    }
}

/** 单次编辑只替换原期次的时间或取消，其他重复规则和提醒保持不变。 */
@Composable
private fun CalendarEditor(edit: Editor, s: CalendarState, send: (CalendarIntent) -> Unit): Unit {
    val before = edit.row?.item
    val anchor = edit.anchor
    val original = remember(edit) { edit.seed?.plan ?: before?.plan ?: Plan("", edit.day.toString(), "09:00", "10:00", ZoneId.systemDefault().id) }
    val id = remember { before?.id ?: messageKey() }
    var advanced by remember { mutableStateOf(edit.seed?.reminder == true) }
    var plan by remember(edit) {
        val changed = original.changes.find { it.anchor == anchor?.toString() }
        mutableStateOf(when {
            anchor == null -> original
            changed == null -> original.copy(date = anchor.toString())
            else -> original.copy(date = changed.date, start = changed.start, end = changed.end)
        })
    }
    var atStart by remember(edit) { mutableStateOf(edit.row?.atStart == true || edit.seed?.reminder == true) }
    var minutes by remember(edit) { mutableStateOf((edit.row?.minutes ?: 0).toString()) }
    val context = LocalContext.current
    var allowed by remember { mutableStateOf(context.getSystemService(NotificationManager::class.java).areNotificationsEnabled()) }
    val launcher = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { allowed = it }
    val updated = remember(plan, anchor) {
        if (anchor == null) plan else original.replaceChange(DayChange(anchor.toString(), plan.date, plan.start, plan.end))
    }
    val valid = remember(updated, minutes) { updated.valid() && minutes.toIntOrNull() in 0..10080 }
    Column(Modifier.fillMaxWidth().imePadding().verticalScroll(rememberScrollState()),
        verticalArrangement = Arrangement.spacedBy(9.dp)) {
        if (anchor == null) {
            FluentInput("标题", plan.title, Modifier.testTag("cal.title")) { plan = plan.copy(title = it) }
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                PlanKind.entries.forEach { kind ->
                    FluentChip(kind.label, selected = kind == plan.kind, tag = "cal.$kind", onClick = {
                        plan = plan.copy(kind = kind)
                    })
                }
            }
        } else Heading("只修改 $anchor 这一次")
        FluentInput("日期 · 年-月-日", plan.date, Modifier.testTag("cal.date")) { plan = plan.copy(date = it) }
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FluentInput("开始 · 时:分", plan.start, Modifier.weight(1f).testTag("cal.start")) { plan = plan.copy(start = it) }
            FluentInput("结束 · 时:分", plan.end, Modifier.weight(1f).testTag("cal.end")) { plan = plan.copy(end = it) }
        }
        if (plan.end <= plan.start) Muted("结束在次日")
        if (anchor == null) {
            FluentChip("重复、时区和提前提醒", selected = advanced, tag = "cal.more", onClick = { advanced = !advanced })
            if (advanced) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    Rhythm.entries.forEach { rule ->
                        FluentChip(rule.label, selected = plan.rhythm == rule, tag = "cal.$rule", onClick = {
                            if (plan.rhythm != rule) plan = plan.copy(rhythm = rule, rotation = if (rule == Rhythm.Rotation) "1100" else "")
                        })
                    }
                }
                if (plan.rhythm == Rhythm.Rotation) {
                    RotationPicker(plan.rotation) { plan = plan.copy(rotation = it) }
                }
                FluentInput("时区 · 如 Asia/Shanghai", plan.zone, Modifier.testTag("cal.zone")) { plan = plan.copy(zone = it) }
                FluentChip(if (atStart) "关闭准点提醒" else "改为开始时提醒", selected = atStart, tag = "cal.atStart", onClick = {
                    atStart = !atStart
                    minutes = "0"
                })
                if (!atStart) FluentInput("提前分钟 · 0 关闭，最多 7 天", minutes, Modifier.testTag("cal.minutes")) { minutes = it }
                if ((atStart || (minutes.toIntOrNull() ?: 0) > 0) && !allowed) {
                    Muted("未获得通知权限，可关闭提醒后保存并在生活页查看。")
                    if (Build.VERSION.SDK_INT >= 33) FluentButton("允许通知", ButtonStyle.Ghost, Modifier.testTag("cal.permission")) {
                        launcher.launch(Manifest.permission.POST_NOTIFICATIONS)
                    }
                    FluentButton("关闭提醒", ButtonStyle.Ghost, Modifier.testTag("cal.noReminder")) { atStart = false; minutes = "0" }
                }
                plan.changes.forEach { change ->
                    FluentListRow("恢复 ${change.anchor} 原安排", tag = "cal.restore.${change.anchor}") {
                        plan = plan.copy(changes = plan.changes - change)
                    }
                }
            }
        }
        val remote = before != null && before.revision > 0
        Muted(if (remote) "保存后联网同步个人日程，提醒仅本机。" else "仅本机 · 仅自己可见")
        if (!valid && plan.title.isNotBlank()) Muted("请检查标题、日期、24 小时时间、时区、重复例外和提醒范围。")
        if (s.problem.isNotEmpty()) Muted(s.problem)
        if (atStart) Muted("仅本机 · 开始时提醒，系统调度可能延迟")
        val enabled = s.ready && !s.busy && valid && (allowed || !atStart && minutes.toIntOrNull() == 0)
        FluentButton("保存", ButtonStyle.Love, Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("cal.save"),
            enabled = enabled) {
            send(CalendarIntent.Save(before, updated, minutes.toInt(), id, atStart))
        }
        if (anchor != null) FluentButton("取消这一次", ButtonStyle.Danger, Modifier.testTag("cal.cancel"), enabled = !s.busy) {
            send(CalendarIntent.Save(before, original.replaceChange(DayChange(anchor.toString())), edit.row?.minutes ?: 0, id, edit.row?.atStart == true))
        }
        if (remote && (!s.online || s.problem.isNotEmpty())) {
            FluentButton("另存本机副本", ButtonStyle.Ghost, Modifier.testTag("cal.copy"), enabled = enabled) {
                send(CalendarIntent.Save(null, updated, minutes.toInt(), messageKey(), atStart))
            }
        }
    }
}

/** 用户按顺序点选上班和休息。编码仅用于持久化和协议。 */
@Composable
private fun RotationPicker(days: String, change: (String) -> Unit): Unit {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        FluentChip("上一休一", selected = days == "10", tag = "cal.rotation.1on1off", onClick = { change("10") })
        FluentChip("上二休二", selected = days == "1100", tag = "cal.rotation.2on2off", onClick = { change("1100") })
        FluentChip("上三休一", selected = days == "1110", tag = "cal.rotation.3on1off", onClick = { change("1110") })
        FluentChip("上五休二", selected = days == "1111100", tag = "cal.rotation.5on2off", onClick = { change("1111100") })
    }
    Muted("从首日起每 ${days.length} 天循环，点选各天切换上班与休息")
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(5.dp)) {
        days.forEachIndexed { index, value ->
            val work = value == '1'
            val label = "第 ${index + 1} 天 · " + if (work) "上班" else "休息"
            FluentChip(label, selected = work, tag = "cal.rotation.day.${index + 1}", onClick = {
                change(days.replaceRange(index, index + 1, if (work) "0" else "1"))
            })
        }
    }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        FluentButton("增加一天", ButtonStyle.Ghost, Modifier.testTag("cal.rotation.longer"), enabled = days.length < 90) { change(days + "1") }
        FluentButton("减少一天", ButtonStyle.Ghost, Modifier.testTag("cal.rotation.shorter"), enabled = days.length > 1) { change(days.dropLast(1)) }
    }
    if ('1' !in days) Muted("请至少选择一个上班日")
}

private fun Plan.replaceChange(change: DayChange): Plan =
    copy(changes = changes.filterNot { it.anchor == change.anchor } + change)

@Preview
@Composable
private fun CalendarPreview(): Unit {
    FluentGlassTheme { CalendarPanel(CalendarState(ready = true), LocalDate.of(2026, 12, 18), {}, {}) {} }
}

/** 指令创建新日程，沿用日历的权限申请、日期校验、提前提醒和本机保存。 */
@Composable
internal fun CommandCalendar(form: CommandForm.Calendar, state: CalendarState,
    send: (CalendarIntent) -> Unit): Unit {
    val edit = remember(form) { Editor(null, null, LocalDate.parse(form.plan.date), form) }
    CalendarEditor(edit, state, send)
}
