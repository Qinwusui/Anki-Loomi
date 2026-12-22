package com.anki.loomi.anniversary

import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.NavigateBefore
import androidx.compose.material.icons.automirrored.rounded.NavigateNext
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
import java.time.LocalDate
import java.time.ZoneId

/** 计划的日期始终按创建时区显示，不能随设备跨区偏移。 */
private fun Chore.schedule(): String = (if (interval == 1) "每天" else "每周") + " · $zone"

/** 生活页和计划详情都展示完整条件，不能把接受邀请误作单独接班。 */
@Composable
internal fun ChoreProposalCard(row: Chore, today: LocalDate?, enabled: Boolean, send: (ChoreIntent) -> Unit): Unit {
    val offer = row.pending ?: return
    val mine = offer.actor == LocalMember.current.uid
    val expired = today != null && offer.action == ChoreAction.Swap && offer.date < today.toString()
    Heading("家务 · ${row.title}")
    Muted(row.schedule())
    if (today == null) Muted("设备不支持此时区，更新系统后再确认。仍可拒绝或撤回。")
    val terms = when (offer.action) {
        ChoreAction.Invite -> "接受当天起轮流负责，发起人先做。每次完成得 ${offer.points} 分，撤销扣回。"
        ChoreAction.Propose -> "每次 ${row.points} 分改为 ${offer.points} 分。接受后新完成生效，撤销后补做仍按原分值。"
        ChoreAction.Swap -> "互换 ${offer.date} 和 ${offer.next} 两次值班。" +
            if (expired) "已过期" else if (mine) "你改做后一次。" else "你改做前一次。"
        ChoreAction.Accept, ChoreAction.Decline, ChoreAction.Cancel, ChoreAction.Done,
        ChoreAction.Undo, ChoreAction.Skip, ChoreAction.End -> return
    }
    Text(terms)
    if (mine) {
        FluentButton(if (expired) "清除过期申请" else "待对方确认 · 撤回", ButtonStyle.Ghost, Modifier.testTag("chore.cancel.${row.id}"), enabled = enabled) {
            send(ChoreIntent.Change(row, ChoreAction.Cancel))
        }
    } else FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (!expired && today != null) FluentButton("接受", ButtonStyle.Primary, Modifier.semantics { contentDescription = "接受 · ${row.title}" }.testTag("chore.accept.${row.id}"), enabled = enabled) {
            send(ChoreIntent.Change(row, ChoreAction.Accept))
        }
        FluentButton(if (expired) "清除过期申请" else "拒绝", ButtonStyle.Ghost, Modifier.semantics { contentDescription = "${if (expired) "清除过期申请" else "拒绝"} · ${row.title}" }.testTag("chore.decline.${row.id}"), enabled = enabled) {
            send(ChoreIntent.Change(row, ChoreAction.Decline))
        }
    }
}

/** 单次家务记录的时间线，周统计只计算当前有效完成。 */
private fun ChoreEntry.line(zone: ZoneId?, uid: String): String {
    val who = if (uid == actor) "我" else "伴侣"
    val instant = Instant.ofEpochSecond(at)
    val time = zone?.let { instant.atZone(it).toLocalDateTime().withNano(0) }
    val actionLabel = when (action) {
        ChoreAction.Done -> if (time != null && time.toLocalDate().toString() > date) "补做" else "完成"
        ChoreAction.Skip -> "跳过"
        ChoreAction.Undo -> "撤销"
        ChoreAction.Invite, ChoreAction.Propose, ChoreAction.Swap,
        ChoreAction.Accept, ChoreAction.Decline, ChoreAction.Cancel, ChoreAction.End -> error("无效的家务记录")
    }
    val score = if (rule == 0L) "" else " · ${if (delta > 0) "+" else ""}$delta 分 · 规则 $rule（每次 $points 分）"
    val stamp = time?.toString()?.replace('T', ' ') ?: "$instant（UTC）"
    return "$who · $actionLabel$score · $stamp"
}

/** 今日和周记录复用同一操作区。仅可操作自己负责且未结束的期次。 */
@Composable
private fun Duty(row: Chore, date: LocalDate, today: LocalDate, enabled: Boolean, details: Boolean,
    send: (ChoreIntent) -> Unit): Unit {
    val uid = LocalMember.current.uid
    val mine = row.mine(date, uid)
    val last = row.last(date)
    val done = last?.action == ChoreAction.Done
    val skipped = last?.action == ChoreAction.Skip
    val key = "${row.id}.$date"
    val status = when {
        done -> "已完成"
        skipped -> "已跳过"
        date < today -> "待补做"
        date == today -> "今天"
        else -> "待办"
    }
    FluentListRow(date.toString(), subtitle = "${if (mine) "我" else "伴侣"} · $status" +
        if (date.toString() in row.swaps) " · 已换班" else "")
    if (details) row.entries.filter { it.date == date.toString() }.forEach { Muted(it.line(row.supportedZone(), uid)) }
    if (!mine || row.end.isNotEmpty()) return
    val pending = row.pending
    if (pending?.action == ChoreAction.Swap && pending.date >= today.toString() &&
        (date.toString() == pending.date || date.toString() == pending.next)) {
        Muted("先处理换班申请")
        return
    }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (date <= today) {
            if (done) FluentButton("撤销完成", ButtonStyle.Ghost, Modifier.semantics { contentDescription = "撤销完成 · ${row.title}" }.testTag("chore.undo.$key"), enabled = enabled) {
                send(ChoreIntent.Change(row, ChoreAction.Undo, date))
            } else {
                FluentButton(if (skipped || date < today) "补做" else "完成", ButtonStyle.Primary, Modifier.semantics { contentDescription = "${if (skipped || date < today) "补做" else "完成"} · ${row.title}" }.testTag("chore.done.$key"),
                    enabled = enabled) { send(ChoreIntent.Change(row, ChoreAction.Done, date)) }
                if (last == null) FluentButton("跳过", ButtonStyle.Ghost, Modifier.semantics { contentDescription = "跳过 · ${row.title}" }.testTag("chore.skip.$key"), enabled = enabled) {
                    send(ChoreIntent.Change(row, ChoreAction.Skip, date))
                }
            }
        }
        val next = date.plusDays(row.interval.toLong())
        if (!row.local && pending == null && date >= today && last == null && date.toString() !in row.swaps &&
            next.toString() !in row.swaps) {
            FluentButton("申请与 $next 换班", ButtonStyle.Ghost, Modifier.semantics { contentDescription = "申请与 $next 换班 · ${row.title}" }.testTag("chore.swap.$key"), enabled = enabled) {
                send(ChoreIntent.Change(row, ChoreAction.Swap, date))
            }
        }
    }
}

/** 每个计划独立周界，跨周换班只改变对应两期。 */
@Composable
private fun ChoreWeek(row: Chore, today: LocalDate, enabled: Boolean, send: (ChoreIntent) -> Unit): Unit {
    var offset by remember(row.id) { mutableLongStateOf(0L) }
    val base = if (row.end.isEmpty()) today else LocalDate.parse(row.end)
    val day = base.plusWeeks(offset)
    val monday = day.minusDays(day.dayOfWeek.value - 1L)
    val dates = remember(row, day) { row.week(day) }
    val complete = dates.count { row.last(it)?.action == ChoreAction.Done }
    val skipped = dates.count { row.last(it)?.action == ChoreAction.Skip }
    val points = row.entries.sumOf { entry -> if (dates.any { it.toString() == entry.date }) entry.delta else 0 }
    Text("$monday 至 ${monday.plusDays(6)}")
    Muted("完成 $complete / ${dates.size} 次 · 跳过 $skipped 次" + if (row.local) "" else " · 合计 $points 分")
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FluentIconButton(Icons.AutoMirrored.Rounded.NavigateBefore, "上周", "chore.prev.${row.id}", enabled = monday.toString() > row.start) { offset-- }
        FluentChip(if (row.end.isEmpty()) "本周" else "结束周", selected = offset == 0L, tag = "chore.current.${row.id}", onClick = { offset = 0 })
        FluentIconButton(Icons.AutoMirrored.Rounded.NavigateNext, "下周", "chore.next.${row.id}", enabled = offset < 0 || (row.end.isEmpty() && offset < 1)) { offset++ }
    }
    dates.forEach { date -> Duty(row, date, today, enabled, true, send) }
}

/** 按个人汇总全部共享家务（含已结束），逐笔查看日期、动作、分值及规则。 */
@Composable
private fun ChoreBalances(s: ChoreState): Unit {
    val uid = LocalMember.current.uid
    val entries = remember(s.rows) {
        s.rows.filterNot { it.local }.flatMap { row -> row.entries.map { row to it } }.sortedByDescending { it.second.at }
    }
    var person by remember { mutableStateOf<Boolean?>(null) }
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        listOf(true, false).forEach { mine ->
            val total = entries.sumOf { if ((it.second.actor == uid) == mine) it.second.delta.toLong() else 0L }
            FluentListRow("${if (mine) "我" else "伴侣"} · $total 分 · 明细", tag = "chore.points.$mine") {
                person = if (person == mine) null else mine
            }
        }
    }
    if (person != null) {
        var page by remember(person, entries) { mutableIntStateOf(0) }
        val visible = remember(entries, person) { entries.filter { (it.second.actor == uid) == person } }
        if (visible.isEmpty()) Muted("暂无积分记录")
        visible.drop(page * 10).take(10).forEach { (row, entry) ->
            FluentListRow("${row.title} · ${entry.date} · ${row.zone}", subtitle = entry.line(row.supportedZone(), uid),
                tag = "chore.entry.${row.id}.${entry.revision}")
        }
        if (page > 0) FluentButton("上一页", ButtonStyle.Ghost, Modifier.testTag("chore.points.prev")) { page-- }
        if (visible.size > (page + 1) * 10) FluentButton("下一页", ButtonStyle.Ghost, Modifier.testTag("chore.points.next")) { page++ }
    }
}

/** 只缓存本人输入、已核对版本和计划标识，不能携带对方信息或上次加载的分值。 */
@Immutable
internal data class ChoreDraft(val revision: Long, val input: String? = null)

/** 本机计划与共享计划可以有相同 ID，必须分别存放草稿。 */
@Stable
internal class ChoreDrafts(private val uid: String) {
    private val drafts = mutableStateMapOf<Pair<String, Boolean>, ChoreDraft>()

    /** 返回本人已经打开的编辑项。 */
    operator fun get(row: Chore): ChoreDraft? = drafts[row.id to row.local]

    /** 本人取消、确认后清空。重连不会主动发出任何请求。 */
    operator fun set(row: Chore, value: ChoreDraft?): Unit {
        val key = row.id to row.local
        if (value == null) drafts.remove(key) else drafts[key] = value
    }

    /** 服务器已收到邀请或调分、计划结束或撤回后，清除对应输入。 */
    fun reconcile(s: ChoreState): Unit {
        if (!s.online) return
        val active = s.rows.filter { it.end.isEmpty() }.map { it.id to it.local }.toSet()
        val sent = s.rows.mapNotNull { row ->
            val offer = row.pending ?: return@mapNotNull null
            if (offer.actor != uid) return@mapNotNull null
            when (offer.action) {
                ChoreAction.Invite -> row.id to true
                ChoreAction.Propose -> row.id to false
                ChoreAction.Swap, ChoreAction.Accept, ChoreAction.Decline, ChoreAction.Cancel,
                ChoreAction.Done, ChoreAction.Undo, ChoreAction.Skip, ChoreAction.End -> null
            }
        }.toSet()
        drafts.keys.toList().filter { it !in active || it in sent }.forEach { drafts.remove(it) }
    }
}

/** 重连后只显示已核对的服务端现值，旧版本草稿需再次确认。 */
@Composable
private fun ChoreRule(row: Chore, enabled: Boolean, draft: ChoreDraft, edit: (ChoreDraft) -> Unit,
    send: (ChoreIntent) -> Unit): Unit {
    val input = draft.input ?: if (row.local) "1" else row.points.toString()
    val points = input.toIntOrNull()?.takeIf { it in 0..100 }
    val reviewed = draft.revision == row.revision
    if (!reviewed) {
        Muted("计划已更新，当前每次 ${row.points} 分。请核对后再发送你的提议。")
        FluentButton("已核对最新计划", ButtonStyle.Ghost, Modifier.testTag("chore.review.${row.id}"), enabled = enabled) {
            edit(draft.copy(revision = row.revision))
        }
    }
    if (row.local) {
        Muted("邀请后双方可见名称、周期、时区和分值。接受当天你先做，以后轮流。本机计划随之结束，历史仅本机，不补发积分。")
    }
    Muted("双方确认后生效，撤销扣回原分值，补做只计一次。0 分表示不计分。")
    FluentInput("每次完成得分 · 0 到 100", input, Modifier.testTag("chore.rate.${row.id}")) { edit(draft.copy(input = it)) }
    val action = if (row.local) ChoreAction.Invite else ChoreAction.Propose
    FluentButton(if (row.local) "确认同步并邀请" else "发起改分", ButtonStyle.Primary, Modifier.testTag("chore.confirm.${row.id}"),
        enabled = enabled && reviewed && points != null && (row.local || row.points != points)) {
        if (points != null) send(ChoreIntent.Change(row, action, points = points))
    }
}

/** 默认只列今日，当周记录和低频操作按需展开。 */
@Composable
internal fun ChorePanel(s: ChoreState, drafts: ChoreDrafts, close: () -> Unit, send: (ChoreIntent) -> Unit): Unit {
    val enabled = LocalMember.current.writable && s.ready && !s.busy
    var adding by remember(s.saved) { mutableStateOf(false) }
    val hasArchive = s.rows.any { it.end.isNotEmpty() }
    var archive by remember(hasArchive) { mutableStateOf(false) }
    LaunchedEffect(s.online, s.rows) { drafts.reconcile(s) }
    FluentSheet(when { adding -> "添加家务"; archive -> "已结束的家务"; else -> "家务" }, close,
        Modifier.imePadding().testTag("life.chores"), onBack = when {
            adding -> ({ adding = false })
            archive -> ({ archive = false })
            else -> null
        }, backTag = "chore.back", backEnabled = !s.busy, headerActions = {
            val menu = buildList {
                if (!s.online || s.problem.isNotEmpty()) {
                    add(FluentMenuItem("刷新", "chore.retry", enabled = !s.busy) { send(ChoreIntent.Refresh) })
                }
                if (hasArchive && !adding) {
                    add(FluentMenuItem(if (archive) "查看进行中" else "已结束", "chore.archive") { archive = !archive })
                }
            }
            if (menu.isNotEmpty()) FluentMoreMenu(menu, tag = "chore.menu")
        }) {
        Muted(if (s.online) "共享计划已同步 · 积分仅用于互动" else "仅本机 · 联网且服务支持后可邀请轮值，未同步的记录不计分")
        if (s.problem.isNotEmpty()) Muted(s.problem)
        if (adding) {
            var title by remember { mutableStateOf("") }
            var interval by remember { mutableIntStateOf(1) }
            FluentInput("家务名称", title, Modifier.testTag("chore.title")) { title = it }
            FluentChip(if (interval == 1) "每天 · 改为每周" else "每周 · 改为每天", selected = interval == 7,
                tag = "chore.interval", onClick = { interval = if (interval == 1) 7 else 1 })
            Muted("从今天开始由你负责。保存后可邀请伴侣。")
            FluentButton("保存到本机", ButtonStyle.Love, Modifier.heightIn(min = 48.dp).testTag("chore.save"),
                enabled = enabled && Todo(title.trim()).valid()) { send(ChoreIntent.Add(title, interval)) }
            return@FluentSheet
        }
        FluentButton("添加家务", ButtonStyle.Love, Modifier.heightIn(min = 48.dp).testTag("chore.add"),
            enabled = enabled) { adding = true }
        if (s.online) {
            Muted("家务小计含已投入积分。可用余额见打卡的共同池。投入后余额不足时不能撤销来源。")
            ChoreBalances(s)
        }
        val invited = remember(s.rows) { s.rows.filter { !it.local }.map { it.id }.toSet() }
        s.rows.filter { it.end.isNotEmpty() == archive }.forEach { row ->
            key(row.id, row.local) {
                val today = row.dutyDay(s.now)
                if (row.pending != null) ChoreProposalCard(row, today, enabled, send)
                if (today == null && row.pending == null) {
                    FluentListRow(row.title)
                    Muted("${row.schedule()} · 设备不支持此时区，更新系统后再操作。原有积分仍可查看。")
                }
                if (row.start.isNotEmpty() && today != null) {
                    ChorePlan(row, drafts, enabled, s.online, today, archive, row.id in invited, send)
                }
            }
        }
    }
}

/** 已生效的计划可以查看历史，未接受的邀请只显示条款。 */
@Composable
private fun ChorePlan(row: Chore, drafts: ChoreDrafts, enabled: Boolean, online: Boolean, today: LocalDate, archive: Boolean,
    invited: Boolean, send: (ChoreIntent) -> Unit): Unit {
    val label = if (row.local) "仅本机" else "已同步 · 每次 ${row.points} 分"
    var week by remember { mutableStateOf(archive) }
    val draft = drafts[row]
    var ending by remember(row.revision) { mutableStateOf(false) }
    val configurable = !archive && row.pending == null && (!row.local || !invited)
    val menu = buildList {
        if (online && configurable) {
            val text = if (row.local) "邀请轮值" else "积分规则"
            add(FluentMenuItem(if (draft != null) "收起$text" else text, "chore.invite.${row.id}", enabled = enabled) {
                drafts[row] = if (draft == null) ChoreDraft(row.revision) else null
            })
        }
        if (configurable) {
            add(FluentMenuItem(if (ending) "取消结束" else "结束计划", "chore.end.${row.id}", enabled = enabled,
                destructive = !ending) { ending = !ending })
        }
    }
    FluentListRow(row.title, subtitle = "$label · ${row.schedule()} · ${row.start} 起",
        showChevron = true, tag = "chore.week.${row.id}",
        trailing = if (menu.isEmpty()) null else ({
            FluentMoreMenu(menu, tag = "chore.item.menu.${row.id}", label = "${row.title}的更多操作")
        })) { week = !week }
    if (week) ChoreWeek(row, today, enabled, send)
    else if (row.due(today)) Duty(row, today, today, enabled, false, send)
    if (online && draft != null && !archive && row.pending == null && (!row.local || !invited)) {
        ChoreRule(row, enabled, draft, { drafts[row] = it }, send)
    }
    if (ending) {
        Muted("结束后保留历史和已得积分，不能继续补做或撤销。")
        FluentButton("确认结束", ButtonStyle.Danger, Modifier.testTag("chore.end.confirm.${row.id}"), enabled = enabled) {
            send(ChoreIntent.Change(row, ChoreAction.End))
        }
    }
}

@Preview
@Composable
private fun ChorePreview(): Unit {
    FluentGlassTheme {
        Column { ChorePanel(ChoreState(ready = true, rows = listOf(Chore("1", "me", "洗碗", "UTC", 1, "2026-12-18"))), remember { ChoreDrafts("me") }, {}) {} }
    }
}
