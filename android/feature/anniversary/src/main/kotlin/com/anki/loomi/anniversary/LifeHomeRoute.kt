package com.anki.loomi.anniversary

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Chat
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.disabled
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.anki.loomi.designsystem.*
import com.anki.loomi.model.CommandForm
import com.anki.loomi.model.FestivalId
import com.anki.loomi.sync.DeviceDifference
import com.anki.loomi.sync.ChatLifeTarget
import com.anki.loomi.sync.CreationKind
import com.anki.loomi.sync.FavoriteChange
import java.time.LocalDate
import java.time.ZoneId
import org.koin.compose.viewmodel.koinViewModel

/** 宿主提供系统选择器和本机合成，生活页只控制开关。 */
typealias MovieContent = @Composable (close: () -> Unit) -> Unit

/** 路由持有模型，导航由宿主完成，避免直接依赖聊天和账本模块。 */
@Composable
fun LifeHomeRoute(anniversary: () -> Unit, chat: () -> Unit, finance: () -> Unit,
    session: String = "", female: Boolean = false, checkout: CheckoutContent? = null,
    openTransaction: ((String) -> Unit)? = null, budgets: TravelBudgets? = null,
    linked: ChatLifeTarget? = null, movie: MovieContent? = null, closeLinked: () -> Unit = {}): Unit {
    val vm = koinViewModel<LifeHomeModel>()
    val state by vm.state.collectAsStateWithLifecycle()
    val member = LocalMember.current
    LifecycleResumeEffect(vm, session, member.writable) {
        vm.accept(LifeAction.Start)
        if (member.writable && session.isNotBlank()) vm.accept(LifeAction.Calendar(CalendarIntent.Start(session, female)))
        onPauseOrDispose { vm.accept(LifeAction.Stop) }
    }
    Notices(vm.effects)
    key(member.key, session, member.writable) {
        LifeHomeScreen(state, vm::accept, anniversary, chat, finance, checkout, openTransaction, budgets, linked, movie, closeLinked)
    }
}

private enum class Panel { Movie, Lines, Quiz, Cottage, Coupons, Collection, Travel, Habits, Chores, Shopping, Tasks, Exchange, Calendar, All, Pending, Device }

/** 为生活快捷入口提供各自的语义图标。 */
private val LifeShortcut.icon: ImageVector
    get() = when (this) {
        LifeShortcut.Calendar -> Icons.Rounded.CalendarMonth
        LifeShortcut.Chat -> Icons.AutoMirrored.Rounded.Chat
        LifeShortcut.Decision -> Icons.Rounded.HowToVote
        LifeShortcut.Finance -> Icons.Rounded.AccountBalanceWallet
        LifeShortcut.Todo -> Icons.Rounded.Checklist
        LifeShortcut.Shopping -> Icons.Rounded.ShoppingCart
        LifeShortcut.Chores -> Icons.Rounded.CleaningServices
        LifeShortcut.Habit -> Icons.Rounded.TaskAlt
        LifeShortcut.Travel -> Icons.Rounded.Luggage
        LifeShortcut.Collection -> Icons.Rounded.Bookmark
        LifeShortcut.Coupon -> Icons.Rounded.ConfirmationNumber
        LifeShortcut.Cottage -> Icons.Rounded.Cottage
        LifeShortcut.Quiz -> Icons.Rounded.Quiz
        LifeShortcut.Lines -> Icons.Rounded.GridOn
        LifeShortcut.Movie -> Icons.Rounded.Movie
    }

/** 首页保留常驻纪念和待处理，手机单栏、平板双栏复用同一内容。 */
@Composable
fun LifeHomeScreen(
    state: LifeHomeState,
    send: (LifeAction) -> Unit,
    anniversary: () -> Unit,
    chat: () -> Unit,
    finance: () -> Unit,
    checkout: CheckoutContent? = null, openTransaction: ((String) -> Unit)? = null, budgets: TravelBudgets? = null,
    linked: ChatLifeTarget? = null, movie: MovieContent? = null, closeLinked: () -> Unit = {},
): Unit {
    val member = LocalMember.current
    val decisions = LocalDecisions.current
    val prefs = state.preferences
    val enabled = member.writable && !state.saving
    val decision = decisions?.openDecision
    val next = decisions?.pendingAction
    val quick = remember(prefs, decision != null) { prefs?.quick(decision != null).orEmpty() }
    val calendar = state.calendar
    val chores = state.chores
    val lines = remember(member, state.lines) {
        state.lines.takeIf { member.writable && (it.owner == null || it.owner == member.key) &&
            it.book?.validFor(member) != false } ?: LineState()
    }
    val quiz = state.quiz.takeIf { member.writable && it.book?.validFor(member) != false } ?: QuizState()
    val habits = state.habits
    val couponDrafts = remember(member.key) { CouponDrafts() }
    val coupons = habits.book?.takeIf { it.couple == member.pair.id && member.writable }?.coupons
        ?.takeIf { it.viewer == member.uid }
    val couponPending = remember(coupons) { coupons?.pending ?: 0 }
    LaunchedEffect(coupons) { if (coupons != null) couponDrafts.reconcile(coupons) }
    val habitDrafts = remember(member.key) { HabitDrafts() }
    // 路由以配对、登录会话和可写状态为键。断网或关闭弹层只保留本人输入。
    val choreDrafts = remember(member.key) { ChoreDrafts(member.uid) }
    val tasks = state.todos
    val uid = member.uid
    val upcoming = remember(tasks.rows, state.today, uid) {
        state.today?.let { tasks.upcoming(uid, it, ZoneId.systemDefault()) }.orEmpty()
    }
    val dates = remember(state.dates, calendar.soon, upcoming) {
        (state.dates + calendar.soon + upcoming).sortedBy { it.date }
    }
    val devicePending = calendar.device.orEmpty().count {
        it.difference == DeviceDifference.Conflict || it.difference == DeviceDifference.Delete
    } + (if (calendar.deviceIssue.isNotEmpty()) 1 else 0)
    val choreInbox = chores.inbox(uid)
    val habitInbox = habits.inbox(uid)
    val habitDue = remember(habits, uid) { habits.due(uid) }
    val favorites = state.favorites
    val travel = state.travel
    val travelPending = travel.clashes.isNotEmpty() || travel.problem.isNotEmpty()
    val tripDay = remember(travel.rows, state.nowSeconds) {
        travel.rows.firstOrNull { it.end > state.nowSeconds }
    }
    val edits = if (member.writable && state.editsOwner == member.key) state.edits else emptyList()
    val pending = edits.size + (if (state.editReadFailed) 1 else 0) + (if (lines.pending) 1 else 0) + (if (quiz.pending) 1 else 0) + (if (favorites.problem.isNotEmpty()) 1 else 0) + (if (travelPending) 1 else 0) + couponPending + habitInbox.size + (if (habits.issue.isNotEmpty()) 1 else 0) +
        choreInbox.size + (if (chores.problem.isNotEmpty()) 1 else 0) + tasks.inbox(uid).size + (if (tasks.problem.isNotEmpty()) 1 else 0) + devicePending + calendar.inbox.size + (if (calendar.failed) 1 else 0) + state.failedMessages + (if (next != null) 1 else 0) +
        (if (state.datesFailed || state.localFailed) 1 else 0)
    var panel by rememberSaveable(member.key) { mutableStateOf<Panel?>(null) }
    var ordering by rememberSaveable(member.key, panel) { mutableStateOf(false) }
    var source by remember(member.key) { mutableStateOf<String?>(null) }
    fun close() {
        if (panel == Panel.Collection && favorites.writing) return
        if (panel == Panel.Collection) send(LifeAction.Favorites(FavoriteIntent.ClearPhoto))
        if (panel == Panel.Travel) send(LifeAction.Travel(TravelIntent.Close))
        if (panel == Panel.Shopping) send(LifeAction.Tasks(TodoIntent.Refresh))
        if (panel == Panel.Exchange) send(LifeAction.Tasks(TodoIntent.Dismiss))
        panel = null
    }
    fun viewSource(id: String) {
        close()
        source = id
        panel = Panel.Collection
        send(LifeAction.Favorites(FavoriteIntent.Apply(FavoriteChange.Load)))
    }
    fun open(item: LifeShortcut) {
        close()
        when (item) {
            LifeShortcut.Calendar -> panel = Panel.Calendar
            LifeShortcut.Chat -> chat()
            LifeShortcut.Decision -> decision?.invoke()
            LifeShortcut.Finance -> finance()
            LifeShortcut.Todo -> panel = Panel.Tasks
            LifeShortcut.Shopping -> panel = Panel.Shopping
            LifeShortcut.Chores -> panel = Panel.Chores
            LifeShortcut.Movie -> panel = Panel.Movie
            LifeShortcut.Lines -> panel = Panel.Lines
            LifeShortcut.Quiz -> panel = Panel.Quiz
            LifeShortcut.Cottage -> panel = Panel.Cottage
            LifeShortcut.Coupon -> panel = Panel.Coupons
            LifeShortcut.Habit -> panel = Panel.Habits
            LifeShortcut.Travel -> panel = Panel.Travel
            LifeShortcut.Collection -> {
                source = null
                panel = Panel.Collection
                send(LifeAction.Favorites(FavoriteIntent.Apply(FavoriteChange.Load)))
            }
        }
    }
    FluentPage("life", top = {
        FluentTopBar("生活", state.today?.let { "${it.monthValue}月${it.dayOfMonth}日" }.orEmpty()) {
            val christmas = LocalFestival.current?.id == FestivalId.Christmas
            FluentButton("纪念", ButtonStyle.Tonal, Modifier.testTag("nav.Anniversary"),
                icon = if (christmas) ChristmasIcons.HollyHeart else Icons.Rounded.Favorite, onClick = anniversary)
        }
    }, master = {
        item {
            HeroGlassCard("life.today") {
                val today = state.today
                val current = remember(dates, today) { dates.takeWhile { it.date == today } }
                val soon = remember(dates, today) { dates.drop(current.size) }
                Heading("今天")
                if (current.isEmpty()) Muted(if (today == null) "正在读取安排…" else "暂无安排")
                current.take(2).forEach { Text(it.title) }
                if (soon.isNotEmpty()) {
                    Heading("近期")
                    soon.take(2).forEach { DateLine(it) }
                }
                if (tripDay != null) FluentListRow("旅行", subtitle = "${tripDay.localStart.toLocalDate()} · ${tripDay.title}",
                    leadingIcon = LifeShortcut.Travel.icon, showChevron = true, tag = "life.travel.next") { panel = Panel.Travel }
                if (habitDue > 0) FluentListRow("今日打卡", subtitle = "$habitDue 项可打卡", leadingIcon = LifeShortcut.Habit.icon,
                    showChevron = true, tag = "life.habit.due") { panel = Panel.Habits }
                if (upcoming.isNotEmpty()) FluentListRow("查看待办", subtitle = "${upcoming.size} 项即将到期",
                    leadingIcon = LifeShortcut.Todo.icon, showChevron = true, tag = "life.due") { panel = Panel.Tasks }
                if (state.datesFailed) Muted("纪念日未能刷新，当前仅显示本机记录")
                if (current.size > 2 || soon.size > 2) {
                    FluentListRow("查看全部日期", leadingIcon = LifeShortcut.Calendar.icon, showChevron = true, tag = "life.more") { panel = Panel.Calendar }
                }
            }
        }
        item {
            GlassCard("", "life.pending.card") {
                FluentListRow("待处理", subtitle = "暂无事项".takeIf { pending == 0 },
                    leadingIcon = Icons.Rounded.Inbox,
                    iconTint = LocalFluentPalette.current.textSecondary.takeIf { pending == 0 },
                    badgeText = pending.toString().takeIf { pending > 0 }, badgeTone = Tone.Warning,
                    showChevron = true, tag = "life.pending") { panel = Panel.Pending }
            }
        }
    }, detail = {
        item {
            GlassCard("", "life.shortcuts") {
                Row(verticalAlignment = Alignment.CenterVertically) {
                    Heading("常用", Modifier.weight(1f))
                    FluentButton("全部 ›", ButtonStyle.Ghost, Modifier.testTag("life.all")) { panel = Panel.All }
                }
                Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    quick.forEach { item ->
                        Column(Modifier.weight(1f).testTag("life.quick.$item")
                            .clickable(role = Role.Button) { open(item) }.heightIn(min = 56.dp).padding(vertical = 6.dp),
                            horizontalAlignment = Alignment.CenterHorizontally,
                            verticalArrangement = Arrangement.spacedBy(4.dp)) {
                            Icon(item.icon, null, Modifier.size(22.dp), tint = LocalFluentPalette.current.primary)
                            Muted(item.label)
                        }
                    }
                    repeat(3 - quick.size) { Spacer(Modifier.weight(1f)) }
                }
                if (state.localFailed) {
                    FluentButton("重新读取本机记录", ButtonStyle.Ghost, Modifier.testTag("life.local.retry")) { send(LifeAction.Refresh) }
                }
            }
        }
        if (prefs?.seen == false && member.writable) item {
            GlassCard("试一试", "life.example") {
                Muted("在「全部」里把聊天置顶，下次打开生活就能直接进入聊天。排序仅存本机。")
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FluentButton("置顶聊天", ButtonStyle.Ghost, Modifier.testTag("life.try"), enabled = enabled) { send(LifeAction.Pin(LifeShortcut.Chat)) }
                    FluentButton("跳过", ButtonStyle.Ghost, Modifier.testTag("life.skip"), enabled = enabled) { send(LifeAction.Skip) }
                }
            }
        }
    })
    if (linked != null) {
        key(linked, member.key) {
            LinkedLifeSheet(linked, state, checkout, openTransaction, closeLinked, send)
        }
        return
    }
    when (panel) {
        Panel.Collection -> FavoritePanel(favorites, source, travel, tasks, state.today ?: LocalDate.now(), ::close,
            { open(LifeShortcut.Travel) }, { open(LifeShortcut.Shopping) }) { send(LifeAction.Favorites(it)) }
        Panel.Travel -> TravelPanel(travel, budgets,
            { id -> close(); openTransaction?.invoke(id) ?: finance() },
            { stop -> FavoriteSources(favorites, stop, true, ::viewSource) }, ::close) { send(LifeAction.Travel(it)) }
        Panel.Movie -> movie?.invoke(::close)
        Panel.Lines -> key(member.key, member.writable) {
            LineDialog(lines, ::close) { send(LifeAction.Lines(it)) }
        }
        Panel.Quiz -> key(member.key, member.writable) {
            QuizDialog(quiz, ::close) { send(LifeAction.Quiz(it)) }
        }
        Panel.Cottage -> CottagePanel(habits, coupons?.viewer, habitDrafts, ::close) { send(LifeAction.CheckIn(it)) }
        Panel.Coupons -> CouponPanel(habits, coupons, couponDrafts, habitDrafts, ::close) { send(LifeAction.CheckIn(it)) }
        Panel.Habits -> HabitPanel(habits, habitDrafts, ::close) { send(LifeAction.CheckIn(it)) }
        Panel.Chores -> ChorePanel(chores, choreDrafts, ::close) { send(LifeAction.Housework(it)) }
        Panel.Shopping -> if (checkout == null) FluentSheet("购物", ::close, Modifier.testTag("life.shopping")) {
            Muted("当前版本不支持购后记账")
        } else ShoppingPanel(tasks, { panel = Panel.Exchange }, checkout,
            { id -> close(); openTransaction?.invoke(id) ?: finance() },
            { product -> FavoriteSources(favorites, product, false, ::viewSource) }, ::close) { send(LifeAction.Tasks(it)) }
        Panel.Tasks -> TodoPanel(tasks.copy(rows = tasks.rows.filter { it.task.shopping == null }),
            { panel = Panel.Exchange }, ::close) { send(LifeAction.Tasks(it)) }
        Panel.Exchange -> ExchangePanel(tasks, calendar, ::close) { send(LifeAction.Tasks(it)) }
        Panel.Calendar -> CalendarPanel(calendar, state.today ?: LocalDate.now(), { panel = Panel.Exchange }, ::close) {
            send(LifeAction.Calendar(it))
        }
        Panel.Device -> DeviceCalendarPanel(calendar, calendar.selected ?: state.today ?: LocalDate.now(), ::close,
            { send(LifeAction.Calendar(it)) }) { panel = Panel.Calendar }
        Panel.Pending -> FluentSheet("待处理", ::close, Modifier.testTag("life.inbox")) {
            if (state.editReadFailed) FluentListRow("同步记录读取失败 · 重试", showChevron = true, tag = "edit.reload") { send(LifeAction.Refresh) }
            edits.forEach { row ->
                key(row.token) { EditReview(row, calendar, tasks, row.token !in state.resolving && member.writable, send) }
            }
            if (lines.pending) {
                FluentListRow("双人下棋 · ${lines.pendingLabel()}", showChevron = true, tag = "lines.pending") { open(LifeShortcut.Lines) }
            }
            if (quiz.pending) {
                FluentListRow(if (quiz.review) "双人答题 · 待核对" else "双人答题 · 轮到你了", showChevron = true, tag = "quiz.pending") {
                    open(LifeShortcut.Quiz)
                }
            }
            if (favorites.problem.isNotEmpty()) {
                FluentListRow("收藏 · ${favorites.problem}", showChevron = true, tag = "life.favorite.issue") { open(LifeShortcut.Collection) }
            }
            if (travelPending) {
                val issue = travel.problem.ifBlank { "${travel.clashes.size} 项时间冲突" }
                FluentListRow("旅行 · $issue", showChevron = true, tag = "life.travel.issue") { panel = Panel.Travel }
            }
            if (devicePending > 0) {
                FluentListRow("系统日历 · ${devicePending} 项待核对", showChevron = true, tag = "life.device") { panel = Panel.Device }
            }
            if (tasks.problem.isNotEmpty()) {
                FluentListRow("待办 · ${tasks.problem}", showChevron = true, tag = "life.todo.issue") { panel = Panel.Tasks }
            }
            if (chores.problem.isNotEmpty()) {
                FluentListRow("家务 · ${chores.problem}", showChevron = true, tag = "life.chore.issue") { panel = Panel.Chores }
            }
            if (habits.issue.isNotEmpty()) {
                val label = if (habits.cottageReview) "小屋" else "打卡与积分"
                FluentListRow("$label · ${habits.issue}", showChevron = true, tag = "life.habit.issue") {
                    panel = if (habits.cottageReview) Panel.Cottage else Panel.Habits
                }
            }
            if (couponPending > 0) {
                FluentListRow("兑换券 · $couponPending 项待确认", showChevron = true, tag = "life.coupon.pending") { panel = Panel.Coupons }
            }
            habitInbox.forEach { row ->
                HabitOffer(row, habits.now, !habits.busy) { send(LifeAction.CheckIn(it)) }
            }
            choreInbox.forEach { row ->
                ChoreProposalCard(row, row.dutyDay(chores.now), chores.online && !chores.busy) { send(LifeAction.Housework(it)) }
            }
            TodoInbox(tasks) { send(LifeAction.Tasks(it)) }
            CalendarInbox(calendar) { send(LifeAction.Calendar(it)) }
            if (pending == 0) Muted("暂时没有需要你处理的事项")
            if (next != null && decision != null) {
                FluentListRow("一起决定 · $next", showChevron = true, tag = "life.invite") { close(); decision() }
            }
            if (state.failedMessages > 0) {
                FluentListRow("聊天 · ${state.failedMessages} 条发送失败，去重试", showChevron = true, tag = "life.failed") { close(); chat() }
            }
            if (state.datesFailed || state.localFailed) {
                val label = if (state.localFailed) "本机记录读取失败" else "纪念日刷新失败"
                FluentListRow("$label · 重试", showChevron = true, tag = "life.retry") { close(); send(LifeAction.Refresh) }
            }
        }
        Panel.All -> FluentSheet("全部", ::close, Modifier.testTag("life.order"), headerActions = {
            if (member.writable && prefs != null) {
                FluentButton(if (ordering) "完成" else "编辑排序", ButtonStyle.Ghost, Modifier.testTag("life.order.edit")) {
                    ordering = !ordering
                }
            }
        }) {
            if (ordering) Muted("可用功能的前三项显示在首页。顺序仅存本机。")
            val sorted = remember(prefs) { (prefs ?: LifePreferences()).sorted }
            sorted.forEachIndexed { index, item ->
                key(item) {
                    val available = item.available && (item != LifeShortcut.Decision || decision != null)
                    val actions: (@Composable RowScope.() -> Unit)? =
                        if (ordering && member.writable && prefs != null) {
                            {
                                if (available && item !in quick) {
                                    FluentIconButton(Icons.Rounded.PushPin, "置顶${item.label}", "life.pin.$item", enabled = enabled) {
                                        send(LifeAction.Pin(item))
                                    }
                                }
                                FluentIconButton(Icons.Rounded.ArrowUpward, "上移${item.label}", "life.up.$item",
                                    enabled = enabled && index > 0) { send(LifeAction.Move(item, -1)) }
                                FluentIconButton(Icons.Rounded.ArrowDownward, "下移${item.label}", "life.down.$item",
                                    enabled = enabled && index < sorted.lastIndex) { send(LifeAction.Move(item, 1)) }
                            }
                        } else null
                    FluentListRow(item.label, leadingIcon = item.icon, subtitle = when {
                        !item.available -> "尚未开放"
                        !available -> "暂不可用"
                        item in quick && ordering -> "已固定"
                        else -> null
                    }, showChevron = available && !ordering, enabled = available, tag = "life.open.$item",
                        trailing = actions, onClick = if (available && !ordering) ({ open(item) }) else null)
                }
            }
        }
        null -> Unit
    }
}

/** 写入中展示不可编辑的快照，防止用户的后续输入被成功回执悄悄丢弃。 */
@Composable
internal fun LifeEditorInput(enabled: Boolean, label: String, value: String, modifier: Modifier, lines: Int = 1,
    edit: (String) -> Unit): Unit {
    if (enabled) FluentInput(label, value, modifier, lines = lines, onChange = edit)
    else Text("$label · $value", modifier.semantics { disabled() })
}

/** 跨年时保留完整年份，避免闰日显示成下一年。 */
@Composable
private fun DateLine(row: AgendaDate): Unit {
    Text("${row.date}  ${row.title}")
}

@Preview
@Composable
private fun LifePreview(): Unit {
    FluentGlassTheme {
        LifeHomeScreen(LifeHomeState(LifePreferences(), LocalDate.of(2026, 12, 18),
            listOf(AgendaDate(LocalDate.of(2026, 12, 20), "下次见面"))), {}, {}, {}, {})
    }
}

/** 只从生活页刚读到的当前记录打开原生详情。相同标题、其他配对和已发布草稿均不能替代目标。 */
@Composable
private fun LinkedLifeSheet(target: ChatLifeTarget, state: LifeHomeState, checkout: CheckoutContent?,
    transaction: ((String) -> Unit)?, close: () -> Unit, send: (LifeAction) -> Unit): Unit {
    val member = LocalMember.current
    val event = target.kind == CreationKind.Event
    val calendar = state.calendar
    val tasks = state.todos
    val active = member.writable && target.owner == member.key && target.id.isNotBlank()
    val ready = if (event) calendar.ready else tasks.ready
    val item = if (!active || !ready) null else tasks.rows.singleOrNull {
        it.id == target.id && it.owner == member.uid && it.revision == 0L && it.id !in tasks.publishing &&
            (it.task.shopping != null) == (target.kind == CreationKind.Shop)
    }
    val plan = if (!active || !ready) null else calendar.all.singleOrNull {
        it.item.id == target.id && it.item.owner == member.uid
    }
    if (active && !ready) {
        FluentSheet("${target.kind.label}详情", close, Modifier.testTag("life.link")) {
            val error = if (event) calendar.problem else tasks.problem
            Muted(error.ifBlank { "正在读取…" })
            if (error.isNotEmpty()) FluentButton("刷新", ButtonStyle.Ghost, Modifier.testTag("life.link.retry")) {
                send(if (event) LifeAction.Calendar(CalendarIntent.Refresh) else LifeAction.Tasks(TodoIntent.Refresh))
            }
        }
        return
    }
    if (target.kind == CreationKind.Bill || (if (event) plan == null else item == null)) {
        FluentSheet("${target.kind.label}详情", close, Modifier.testTag("life.link")) {
            Muted("原事项已删除、已发布或不可访问", Modifier.testTag("life.link.missing"))
        }
        return
    }
    when (target.kind) {
        CreationKind.Event -> CalendarPanel(calendar, state.today ?: LocalDate.now(), close, close, target.id) {
            send(LifeAction.Calendar(it))
        }
        CreationKind.Task -> TodoPanel(tasks.copy(rows = listOfNotNull(item)), close, close, target.id) {
            send(LifeAction.Tasks(it))
        }
        CreationKind.Shop -> if (checkout == null) FluentSheet("购物详情", close, Modifier.testTag("life.link")) {
            Muted("当前版本不支持购后记账")
        } else ShoppingPanel(tasks.copy(rows = listOfNotNull(item)), close, checkout,
            { id -> close(); transaction?.invoke(id) }, {}, close, single = true) { send(LifeAction.Tasks(it)) }
        CreationKind.Bill -> Unit
    }
}

/** 只预填本人表单。保存成功前保留聊天原文，退出表单时取消本次业务订阅。 */
@Composable
fun LifeCommandRoute(form: CommandForm, session: String, finish: (Boolean) -> Unit): Unit {
    val vm = koinViewModel<LifeHomeModel>()
    val state by vm.state.collectAsStateWithLifecycle()
    val member = LocalMember.current
    val shopping = form is CommandForm.Product
    LifecycleResumeEffect(vm, session, member.key, form) {
        if (member.writable) vm.accept(LifeAction.Command(session, shopping))
        onPauseOrDispose { vm.accept(LifeAction.Stop) }
    }
    Notices(vm.effects)
    LifeCommandSheet(form, state, finish, vm::accept)
}

/** 核对期间只显示单一任务。确认调用原业务保存，成功时再清空匹配的指令。 */
@Composable
fun LifeCommandSheet(form: CommandForm, state: LifeHomeState, finish: (Boolean) -> Unit,
    send: (LifeAction) -> Unit): Unit {
    val shopping = form is CommandForm.Product
    val member = LocalMember.current
    val tasks = state.todos
    val calendar = state.calendar
    val busy = if (shopping) tasks.busy else calendar.busy
    val saved = if (shopping) tasks.saved else calendar.saved
    val before = remember(form) { saved }
    LaunchedEffect(saved, busy) { if (before != saved && !busy) finish(true) }
    val close = { if (!busy) finish(false) }
    FluentSheet(if (shopping) "购物 · 仅本机" else "日程 · 仅本机", close,
        Modifier.testTag("bot.life"), sheetGesturesEnabled = shopping, onBack = close,
        backTag = if (shopping) "shop.cancel" else "cal.back", backEnabled = !busy) {
        when (form) {
            is CommandForm.Calendar -> {
                if (form.reminder) Muted("默认在开始时间提醒本人，可关闭或改为提前提醒。")
                Muted("保存后可在生活日历单独发邀请。不会自动写入系统日历或提醒对方。")
                CommandCalendar(form, calendar) { send(LifeAction.Calendar(it)) }
            }
            is CommandForm.Product -> {
                var edit by remember(form) { mutableStateOf(ProductForm(title = form.title,
                    quantity = form.quantity, unit = form.unit)) }
                Muted("保存后可在生活页的购物清单中单独同步或指派。")
                if (tasks.problem.isNotBlank()) Muted(tasks.problem)
                ProductEditor(edit, member.writable && tasks.ready && !tasks.checking && !busy,
                    { edit = it }) { send(LifeAction.Tasks(TodoIntent.Save(null, it, 0))) }
            }
            is CommandForm.Budget -> error("预算由账本路由处理")
        }
    }
}

@Preview
@Composable
private fun CommandShopPreview(): Unit {
    FluentGlassTheme {
        LifeCommandSheet(CommandForm.Product("牛奶"), LifeHomeState(todos = TodoState(ready = true)), {}, {})
    }
}
