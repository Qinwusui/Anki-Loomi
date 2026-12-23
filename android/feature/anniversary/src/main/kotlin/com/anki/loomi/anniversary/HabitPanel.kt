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

/** 只保存本人输入与重试标识，失败、断线或重读都不能自动发出请求。 */
@Stable
internal class HabitDrafts {
    var amount by mutableStateOf("")
    var operation by mutableStateOf(messageKey())
    val offers = mutableStateMapOf<String, String>()
    val ids = mutableStateMapOf<String, String>()

    /** 本人放弃这次邀请或已看到已发邀请后，才允许同一目标创建新操作。 */
    fun discard(id: String): Unit {
        offers.remove(id)
        ids.remove(id)
    }

    /** 等实际记录出现才清除输入，避免响应丢失导致重复投入。 */
    fun reconcile(book: HabitBook): Unit {
        if (book.gifts.any { it.id == operation }) {
            amount = ""
            operation = messageKey()
        }
        val sent = book.items.map { it.id }.toSet()
        ids.filterValues { it in sent }.keys.forEach(::discard)
    }
}

private enum class Frequency(val label: String) { Days("固定星期"), Dates("指定日期"), Week("每周次数") }
private const val DAYS = "一二三四五六日"

/** 邀请、预览和已参与目标展示相同条款。 */
private fun HabitRule.summary(): String {
    val schedule = when {
        weekly > 0 -> "每周 $weekly 次 · 周一开始"
        dates.isNotEmpty() -> dates.joinToString("、")
        weekdays.size == 7 -> "每天"
        else -> weekdays.joinToString("、") { "周" + DAYS[it - 1] }
    }
    val prize = if (reward.isEmpty()) "" else " · 达标奖励「$reward」"
    return "$schedule · $zone$prize"
}

/** 默认每天。自定奖励是达标后的约定，不进行真实支付。 */
@Composable
private fun NewHabit(enabled: Boolean, now: Instant, send: (HabitIntent) -> Unit): Unit {
    var title by remember { mutableStateOf("") }
    var reward by remember { mutableStateOf("") }
    var frequency by remember { mutableStateOf(Frequency.Days) }
    var options by remember { mutableStateOf(false) }
    var weekdays by remember { mutableStateOf((1..7).toList()) }
    var dates by remember { mutableStateOf("") }
    var times by remember { mutableStateOf("3") }
    val zone = remember { ZoneId.systemDefault() }
    FluentInput("要坚持什么", title, Modifier.testTag("habit.title")) { title = it }
    FluentInput("达标奖励（可选）", reward, Modifier.testTag("habit.reward")) { reward = it }
    FluentChip("频率 · " + if (frequency == Frequency.Days && weekdays.size == 7) "每天" else frequency.label, selected = options, tag = "habit.frequency", onClick = { options = !options })
    if (options) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Frequency.entries.forEach { value ->
                FluentChip(value.label, selected = value == frequency, tag = "habit.frequency.$value", onClick = { frequency = value })
            }
        }
        when (frequency) {
            Frequency.Days -> FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                (1..7).forEach { num ->
                    val chosen = num in weekdays
                    FluentChip("周" + DAYS[num - 1], selected = chosen, tag = "habit.day.$num", onClick = {
                        weekdays = if (chosen) weekdays - num else (weekdays + num).sorted()
                    })
                }
            }
            Frequency.Dates -> FluentInput("日期 · 年-月-日，多个用逗号隔开", dates,
                Modifier.testTag("habit.dates")) { dates = it }
            Frequency.Week -> FluentInput("每周目标天数 · 1 到 7", times,
                Modifier.testTag("habit.weekly")) { times = it }
        }
    }
    val rule = remember(title, zone, reward, frequency, dates, weekdays, times) {
        HabitRule(title.trim(), zone.id, reward.trim(),
            weekdays = if (frequency == Frequency.Days) weekdays else emptyList(),
            dates = if (frequency == Frequency.Dates) dates.split(',', '，').map(String::trim).sorted() else emptyList(),
            weekly = if (frequency == Frequency.Week) times.toIntOrNull() ?: -1 else 0)
    }
    val valid = rule.valid(now.atZone(zone).toLocalDate())
    if (!valid && title.isNotBlank()) Muted("名称最多 80 字，奖励最多 120 字。请选择有效频率，指定日期至少包含今天或将来一天，如 2027-01-02。")
    if (valid) Muted(rule.summary())
    Muted("仅本机 · 记录和奖励自己可见，不计积分。保存后可另邀伴侣。")
    FluentButton("保存到本机", ButtonStyle.Love, Modifier.heightIn(min = 48.dp).testTag("habit.save"),
        enabled = valid && enabled) { send(HabitIntent.Add(rule)) }
}

/** 只接收对方邀请，须展示完整频率与计分条件。 */
@Composable
internal fun HabitOffer(row: Habit, now: Instant, enabled: Boolean, send: (HabitIntent) -> Unit): Unit {
    val mine = row.owner == LocalMember.current.uid
    val today = row.day(now)
    val valid = today != null && row.rule.valid(today)
    val period = if (row.rule.weekly == 0) "每个计划日" else "每周首次达标"
    Heading("打卡 · ${row.rule.title}")
    Muted(row.rule.summary())
    Text("接受当天起，双方可见打卡和暂停记录。$period 各自可得 ${row.rule.points} 分。")
    if (!valid) Muted("日期已过或设备不支持此规则")
    if (mine) {
        FluentButton("待对方参加 · 撤回邀请", ButtonStyle.Ghost, Modifier.testTag("habit.cancel.${row.id}"), enabled = enabled) {
            send(HabitIntent.Change(row, HabitAction.Cancel))
        }
    } else FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        if (valid) FluentButton("参加", ButtonStyle.Primary, Modifier.semantics { contentDescription = "参加 · ${row.rule.title}" }.testTag("habit.join.${row.id}"), enabled = enabled) {
            send(HabitIntent.Change(row, HabitAction.Join))
        }
        FluentButton("不参加", ButtonStyle.Ghost, Modifier.semantics { contentDescription = "不参加 · ${row.rule.title}" }.testTag("habit.decline.${row.id}"), enabled = enabled) {
            send(HabitIntent.Change(row, HabitAction.Decline))
        }
    }
}

/** 投入前同时显示个人扣减、共同池增加及不可逆提示。 */
@Composable
internal fun Pool(book: HabitBook, enabled: Boolean, drafts: HabitDrafts, send: (HabitIntent) -> Unit): Unit {
    val uid = LocalMember.current.uid
    var open by remember { mutableStateOf(false) }
    FluentListRow("我的可用 ${book.available} 分 · 共同池 ${book.pool} 分", showChevron = true, tag = "habit.pool") { open = !open }
    if (!open) return
    val mine = remember(book, uid) { book.gifts.sumOf { if (it.actor == uid) it.amount else 0L } }
    Muted("家务 +${book.chorePoints}（明细见家务） · 打卡 +${book.habitPoints} · 已投入 $mine 分")
    FluentInput("从我的积分投入", drafts.amount, Modifier.testTag("habit.amount")) { drafts.amount = it }
    val amount = drafts.amount.toLongOrNull()?.takeIf { it in 1L..book.available }
    if (amount != null) {
        Text("扣减我的 $amount 分，剩余 ${book.available - amount} 分。共同池增加 $amount 分，合计 ${book.pool + amount} 分。")
    } else if (drafts.amount.isNotBlank()) Muted("请输入不超过可用余额的正整数")
    Muted("双方可查看投入记录。仅用于互动，投入后不能撤回，余额不足时不能撤销对应家务。")
    FluentButton("确认投入共同池", ButtonStyle.Primary, Modifier.testTag("habit.give"), enabled = enabled && amount != null) {
        if (amount != null) send(HabitIntent.Give(drafts.operation, book.revision, amount))
    }
    val lines = remember(book, uid) {
        val titles = book.coupons?.rules.orEmpty().associate { it.id to it.title }
        val purchases = book.coupons?.tickets.orEmpty().flatMap { ticket ->
            ticket.entries(uid).map { (at, delta) ->
                val action = if (delta > 0) "撤销返还 +" else "兑换 "
                at to "${titles[ticket.ruleId].orEmpty()} · $action$delta 分"
            }
        }
        purchases + book.cottage?.purchases.orEmpty().map { it.at to it.detail(uid) } + book.gifts.map { gift ->
            val who = if (gift.actor == uid) "我" else "伴侣"
            gift.at to "$who 投入 ${gift.amount} 分"
        } + book.items.flatMap { row ->
            row.marks.filter { it.actor == uid && it.delta > 0 }.map {
                it.at to "${row.rule.title} · ${it.date} · 我 +${it.delta} 分"
            }
        }
    }
    if (lines.isEmpty()) return
    Heading("我的积分和共同池明细")
    val sorted = remember(lines) { lines.asReversed().sortedByDescending { it.first } }
    var page by remember(lines) { mutableIntStateOf(0) }
    sorted.drop(page * 10).take(10).forEach { (at, label) ->
        val whenRecorded = Instant.ofEpochSecond(at).atZone(ZoneId.systemDefault()).toLocalDateTime().toString().replace('T', ' ')
        FluentListRow(label, subtitle = whenRecorded)
    }
    if (page > 0) FluentButton("上一页", ButtonStyle.Ghost, Modifier.testTag("habit.pool.prev")) { page-- }
    if ((page + 1) * 10 < lines.size) FluentButton("下一页", ButtonStyle.Ghost, Modifier.testTag("habit.pool.next")) { page++ }
}

/** 按任意历史周补签，只展示已参加的原计划日期。 */
@Composable
private fun HabitWeek(row: Habit, today: LocalDate, enabled: Boolean, send: (HabitIntent) -> Unit): Unit {
    var offset by remember(row.id) { mutableLongStateOf(0L) }
    val uid = LocalMember.current.uid
    val monday = today.minusDays(today.dayOfWeek.value - 1L).plusWeeks(offset)
    Text("$monday 至 ${monday.plusDays(6)}")
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FluentIconButton(Icons.AutoMirrored.Rounded.NavigateBefore, "上周", "habit.prev.${row.id}", enabled = monday.toString() > row.start) { offset-- }
        FluentChip("本周", selected = offset == 0L, tag = "habit.current.${row.id}", onClick = { offset = 0 })
        FluentIconButton(Icons.AutoMirrored.Rounded.NavigateNext, "下周", "habit.next.${row.id}", enabled = offset < 0) { offset++ }
    }
    for (n in 0L..6L) {
        val date = monday.plusDays(n)
        if (date > today || date.toString() < row.start || !row.rule.due(date)) continue
        val marks = row.marks.filter { it.date == date.toString() }
        val mine = marks.firstOrNull { it.actor == uid }
        // 已签后当天暂停的记录仍计入进度，同时显示两种事实。
        val paused = row.pauses.filter { date.toString() >= it.from && (it.until.isEmpty() || date.toString() < it.until) }
        val partner = buildString {
            if (mine != null && paused.any { it.actor == uid }) append(" · 我已暂停")
            if (marks.any { it.actor != uid }) append(" · 伴侣已签")
            if (paused.any { it.actor != uid }) append(" · 伴侣暂停")
        }
        if (mine != null) FluentListRow("$date · 我已签$partner" + if (mine.delta > 0) " · +${mine.delta} 分" else "")
        else if (row.canMark(uid, date, today)) {
            val action = if (date < today) "补签" else "打卡"
            FluentListRow("$date · $action$partner", tag = "habit.makeup.${row.id}.$date", enabled = enabled,
                modifier = Modifier.semantics { contentDescription = "$date · $action${row.rule.title}$partner" }) {
                send(HabitIntent.Change(row, HabitAction.Mark, date))
            }
        } else Muted("$date · 我已暂停$partner")
    }
}

/** 明确只复制规则，不上传本人既往记录。 */
@Composable
private fun InviteHabit(row: Habit, drafts: HabitDrafts, enabled: Boolean, send: (HabitIntent) -> Unit): Unit {
    val id = row.id
    val input = drafts.offers[id] ?: return
    val points = input.toIntOrNull()?.takeIf { it in 0..100 }
    val period = if (row.rule.weekly == 0) "每个计划日" else "每周首次达标"
    Muted("另建共享目标「${row.rule.title}」 · ${row.rule.summary()}。私人目标和历史留在本机。双方参加后，打卡和暂停记录双方可见。")
    FluentInput("$period 个人得分 · 0 到 100", input, Modifier.testTag("habit.points.$id")) { drafts.offers[id] = it }
    FluentButton("确认分享规则并邀请", ButtonStyle.Primary, Modifier.testTag("habit.send.$id"), enabled = enabled && points != null) {
        if (points != null) send(HabitIntent.Invite(drafts.ids.getOrPut(id) { messageKey() }, row, points))
    }
    if (id in drafts.ids) Muted("重试会沿用本次邀请。若对方已拒绝，请先放弃本次尝试，再重新邀请。")
    FluentButton(if (id in drafts.ids) "放弃本次尝试" else "取消", ButtonStyle.Ghost, Modifier.testTag("habit.dismiss.$id"), enabled = enabled) {
        drafts.discard(id)
    }
}

/** 每个目标默认只显示今天进度、打卡和记录入口。 */
@Composable
private fun HabitPlan(row: Habit, today: LocalDate, online: Boolean, enabled: Boolean,
    drafts: HabitDrafts, send: (HabitIntent) -> Unit): Unit {
    val uid = LocalMember.current.uid
    val progress = remember(row, today, uid) { row.progress(uid, today) }
    val paused = row.paused(uid)
    val id = row.id
    val weekly = row.rule.weekly
    val done = row.marks.any { it.actor == uid && it.date == today.toString() }
    var details by remember { mutableStateOf(false) }
    val unit = if (weekly > 0) "每周达标" else "每个计划日"
    val scope = if (row.local) "仅本机" else "已同步 · $unit ${row.rule.points} 分"
    val invite = row.local && online && row.rule.valid(today)
    val menu = buildList {
        if (paused) add(FluentMenuItem("恢复", "habit.resume.$id", enabled = enabled) {
            send(HabitIntent.Change(row, HabitAction.Resume))
        })
        if (details && !paused) add(FluentMenuItem("从今天暂停", "habit.pause.$id", enabled = enabled) {
            send(HabitIntent.Change(row, HabitAction.Pause))
        })
        if (invite && drafts.offers[id] == null) {
            add(FluentMenuItem("邀请一起打卡", "habit.invite.$id") { drafts.offers[id] = "1" })
        }
    }
    FluentListRow(row.rule.title, subtitle = "$scope · ${row.rule.summary()}", showChevron = true,
        tag = "habit.details.$id", trailing = if (menu.isEmpty()) null else ({
            FluentMoreMenu(menu, tag = "habit.item.menu.$id", label = "${row.rule.title}的更多操作")
        })) { details = !details }
    Text("我已签 ${progress.total} 天 · 连续 ${progress.streak} 天" +
        if (row.local) "" else " · 共同连续 ${progress.together} 天")
    if (weekly > 0) Text("本周 ${progress.weekCount} / $weekly 天 · 连续达标 ${progress.weeks} 周")
    if (row.rule.reward.isNotBlank() && (if (weekly > 0) progress.weekCount >= weekly else done)) {
        Text("已达标 · ${row.rule.reward}")
    }
    if (paused) Muted("已暂停")
    if (done) Muted("今天已签")
    if (row.canMark(uid, today, today)) {
        FluentButton("今天打卡", ButtonStyle.Primary, Modifier.testTag("habit.mark.$id"), enabled = enabled) {
            send(HabitIntent.Change(row, HabitAction.Mark, today))
        }
    }
    if (invite && drafts.offers[id] != null) InviteHabit(row, drafts, enabled, send)
    if (details) {
        Muted("仅计算计划日。暂停期间不打断连续，已签记录保留，补签算回原日期。共同连续只计同日双方已签。")
        HabitWeek(row, today, enabled, send)
    }
}

/** 生活首页的打卡面板。旧服务不显示共同池和共享操作。 */
@Composable
internal fun HabitPanel(s: HabitState, drafts: HabitDrafts, close: () -> Unit, send: (HabitIntent) -> Unit): Unit {
    val enabled = LocalMember.current.writable && s.ready && !s.busy
    val book = s.book
    var adding by remember(s.saved) { mutableStateOf(false) }
    LaunchedEffect(book) { if (book != null) drafts.reconcile(book) }
    FluentSheet(if (adding) "新建目标" else "打卡", close, Modifier.imePadding().testTag("life.habits"),
        onBack = if (adding) ({ adding = false }) else null, backTag = "habit.cancel.add", backEnabled = enabled,
        headerActions = {
            if (s.failure.isNotEmpty() || book == null) {
                FluentMoreMenu(listOf(FluentMenuItem("刷新", "habit.retry", enabled = !s.busy) {
                    send(HabitIntent.Refresh)
                }), tag = "habit.menu")
            }
        }) {
        if (book == null) Muted("仅本机 · 联网且服务支持后可邀请和查看积分")
        if (s.problem.isNotEmpty()) {
            Muted(s.problem)
            if (!s.cottageReview && s.failure.isEmpty() && book != null) FluentButton("已核对最新记录", ButtonStyle.Primary, Modifier.testTag("habit.reviewed"), enabled = enabled) {
                send(HabitIntent.Reviewed)
            }
        }
        if (s.failure.isNotEmpty()) Muted(s.failure)
        if (adding) {
            NewHabit(enabled, s.now, send)
            return@FluentSheet
        }
        FluentButton("新建目标", ButtonStyle.Love, Modifier.heightIn(min = 48.dp).testTag("habit.add"),
            enabled = enabled) { adding = true }
        if (book != null) Pool(book, enabled, drafts, send)
        (book?.items.orEmpty() + s.local).forEach { row ->
            key(row.id, row.local) {
                val today = row.day(s.now)
                when {
                    row.start.isEmpty() -> HabitOffer(row, s.now, enabled, send)
                    today == null -> Muted("${row.rule.title} · 设备不支持 ${row.rule.zone}，请更新系统后再操作")
                    else -> HabitPlan(row, today, book != null, enabled, drafts, send)
                }
            }
        }
    }
}

@Preview
@Composable
private fun HabitPreview(): Unit {
    FluentGlassTheme {
        val local = Habit("id", "me", HabitRule("早起", "UTC"), "2026-12-18")
        Column { HabitPanel(HabitState(ready = true, local = listOf(local)), remember { HabitDrafts() }, {}) {} }
    }
}
