package com.anki.loomi.anniversary

import androidx.compose.runtime.Immutable
import com.anki.loomi.model.*
import com.anki.loomi.network.Api
import com.anki.loomi.sync.Sync
import com.anki.loomi.sync.EditChoice
import com.anki.loomi.sync.EditState
import com.anki.loomi.sync.LifeEdits
import com.anki.loomi.sync.EventEdit
import com.anki.loomi.sync.LifeEdit
import com.anki.loomi.sync.TaskEdit
import com.anki.loomi.sync.anniversaryDays
import com.anki.loomi.sync.loveDate
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.serialization.Serializable
import kotlinx.serialization.SerializationException
import java.time.DateTimeException
import java.time.LocalDate
import java.time.Instant

/** 持久化稳定名称，待开放项可以排序，但不占用首页位置。 */
enum class LifeShortcut(val label: String, val available: Boolean = true) {
    Calendar("日历"), Chat("聊天"), Decision("一起决定"), Finance("账本"),
    Todo("待办"), Shopping("购物"), Chores("家务"),
    Habit("打卡"), Travel("旅行"), Collection("收藏"), Coupon("兑换券"), Cottage("小屋"), Quiz("双人答题"), Lines("五子棋与井字棋"), Movie("年度视频")
}

/** 生活首页的宿主事件、刷新及偏好操作。 */
sealed interface LifeAction {
    data class Resolve(val row: LifeEdit, val choice: EditChoice) : LifeAction
    data class Favorites(val intent: FavoriteIntent) : LifeAction
    data class Travel(val intent: TravelIntent) : LifeAction
    data class Lines(val intent: LineIntent) : LifeAction
    data class Quiz(val intent: QuizIntent) : LifeAction
    data class CheckIn(val intent: HabitIntent) : LifeAction
    data class Housework(val intent: ChoreIntent) : LifeAction
    data class Tasks(val intent: TodoIntent) : LifeAction
    data class Calendar(val intent: CalendarIntent) : LifeAction
    data object Start : LifeAction
    /** 指令预览只绑定当前表单需要的业务，不启动其他生活工具。 */
    data class Command(val session: String, val shopping: Boolean) : LifeAction
    data object Stop : LifeAction
    data object Refresh : LifeAction
    data object Skip : LifeAction
    data class Pin(val item: LifeShortcut) : LifeAction
    data class Move(val item: LifeShortcut, val delta: Int) : LifeAction
}

/** 只存本机顺序与示例状态。新版本追加功能时保留原有相对顺序。 */
@Immutable
@Serializable
data class LifePreferences(
    val order: List<String> = LifeShortcut.entries.map { it.name },
    val seen: Boolean = false,
) {
    val sorted: List<LifeShortcut> get() = LifeShortcut.entries.sortedBy {
        order.indexOf(it.name).takeIf { index -> index >= 0 } ?: Int.MAX_VALUE
    }

    /** 过滤暂不可用的服务后再取前三项。 */
    fun quick(decision: Boolean): List<LifeShortcut> =
        sorted.filter { it.available && (decision || it != LifeShortcut.Decision) }.take(3)

    /** 移动到首位即可固定，越界输入不改变顺序。 */
    fun applyAction(action: LifeAction): LifePreferences = when (action) {
        LifeAction.Skip -> copy(seen = true)
        is LifeAction.Pin -> move(action.item, 0)
        is LifeAction.Move -> move(action.item, sorted.indexOf(action.item) + action.delta)
        is LifeAction.Resolve, LifeAction.Refresh, LifeAction.Start, LifeAction.Stop, is LifeAction.Command, is LifeAction.Favorites, is LifeAction.Tasks, is LifeAction.Travel, is LifeAction.Quiz, is LifeAction.Lines, is LifeAction.CheckIn, is LifeAction.Housework, is LifeAction.Calendar -> this
    }

    private fun move(item: LifeShortcut, position: Int): LifePreferences {
        val items = sorted.toMutableList()
        if (position !in items.indices) return this
        items.remove(item)
        items.add(position, item)
        return copy(order = items.map { it.name }, seen = true)
    }
}

/** 仅展示日期与标题，见面备注留在原页面。 */
@Immutable
data class AgendaDate(val date: LocalDate, val title: String)

/** 见面日是单次约定，不能当作每年重复的纪念日。 */
internal fun agenda(today: LocalDate, pair: Couple, entries: List<Entry>): List<AgendaDate> {
    val dates = (listOfNotNull(loveDate(pair)) + entries).mapNotNull { entry ->
        try {
            anniversaryDays(entry, today)?.let { AgendaDate(today.plusDays(it), entry.title) }
        } catch (_: DateTimeException) { null }
        catch (_: IllegalArgumentException) { null }
    }
    val meeting = try {
        LocalDate.parse(pair.nextMeetingDate).takeUnless { it < today }?.let { AgendaDate(it, "下次见面") }
    } catch (_: DateTimeException) { null }
    return (dates + listOfNotNull(meeting)).sortedBy { it.date }
}

/** 未读取偏好之前不显示示例，防止在每次进页时闪现。 */
@Immutable
data class LifeHomeState(
    val preferences: LifePreferences? = null,
    val today: LocalDate? = null,
    val dates: List<AgendaDate> = emptyList(),
    val failedMessages: Int = 0,
    val edits: List<LifeEdit> = emptyList(), val editsOwner: String = "",
    val resolving: Set<String> = emptySet(),
    val editReadFailed: Boolean = false,
    val datesFailed: Boolean = false,
    val localFailed: Boolean = false,
    val saving: Boolean = false,
    val travel: TravelState = TravelState(),
    val lines: LineState = LineState(),
    val quiz: QuizState = QuizState(),
    val habits: HabitState = HabitState(),
    val chores: ChoreState = ChoreState(),
    val todos: TodoState = TodoState(),
    val calendar: CalendarState = CalendarState(),
    val favorites: FavoriteState = FavoriteState(),
    val nowSeconds: Long = Instant.now().epochSecond,
)

/** 页面只读取当前配对数据。离开时取消请求和订阅，回来后重读纪念页修改。 */
internal class LifeHomeModel(
    private val api: Api,
    private val sync: Sync,
    private val io: CoroutineDispatcher,
    private val day: () -> LocalDate = { LocalDate.now() },
) : ScreenModel<LifeHomeState, LifeAction>(LifeHomeState()) {
    private val owner = sync.member.value.key
    private var active: Job? = null
    private var session = ""
    private var watching: Job? = null
    private val resolutions = mutableMapOf<String, Job>()
    private var refresh: Job? = null
    private var rows = emptyList<Entry>()

    private val calendar = CalendarController(api, sync, io, day, { rows }, { state.value.calendar },
        { change -> reduce { copy(calendar = calendar.change()) } }, ::emit, ::perform)

    private val travel = TravelController(api, sync, io, { state.value.travel },
        { change -> reduce { copy(travel = travel.change()) } }, ::emit, ::perform)

    private val lines = LineController(api, sync, { state.value.lines },
        { next -> reduce { copy(lines = next) } }, ::perform)

    private val quizzes = QuizController(api, sync, { state.value.quiz },
        { next -> reduce { copy(quiz = next) } }, ::perform)

    private val habits = HabitController(api, sync, { state.value.habits },
        { change -> reduce { copy(habits = habits.change()) } }, ::emit, ::perform)

    private val chores = ChoreController(api, sync, { state.value.chores },
        { change -> reduce { copy(chores = chores.change()) } }, ::emit, ::perform)

    private val todos = TodoController(api, sync, io, { state.value.todos },
        { change -> reduce { copy(todos = todos.change()) } }, ::emit, { calendar.dispatch(CalendarIntent.Refresh) }, ::perform)

    private val favorites = FavoriteController(sync, io, { state.value.favorites },
        { next -> reduce { copy(favorites = next) } }, { travel.dispatch(TravelIntent.Reload) },
        { todos.dispatch(TodoIntent.Refresh) }, ::emit, ::perform)

    override fun accept(intent: LifeAction): Unit {
        when (intent) {
            is LifeAction.Resolve -> resolve(intent)
            is LifeAction.Command -> if (intent.shopping) todos.start(intent.session)
                else calendar.dispatch(CalendarIntent.Start(intent.session, female = false))
            is LifeAction.Favorites -> favorites.dispatch(intent.intent)
            is LifeAction.Travel -> travel.dispatch(intent.intent)
            is LifeAction.Lines -> lines.dispatch(intent.intent)
            is LifeAction.Quiz -> quizzes.dispatch(intent.intent)
            is LifeAction.CheckIn -> habits.dispatch(intent.intent)
            is LifeAction.Housework -> chores.dispatch(intent.intent)
            is LifeAction.Tasks -> todos.dispatch(intent.intent)
            is LifeAction.Calendar -> {
                calendar.dispatch(intent.intent)
                if (intent.intent is CalendarIntent.Start) {
                    todos.start(intent.intent.session)
                    session = intent.intent.session
                    watchEdits()
                    travel.start(intent.intent.session)
                    favorites.start(intent.intent.session)
                    habits.start(intent.intent.session)
                    lines.start(intent.intent.session)
                    quizzes.start(intent.intent.session)
                    chores.start(intent.intent.session)
                }
            }
            LifeAction.Stop -> {
                watching?.cancel()
                resolutions.values.toList().forEach { it.cancel() }
                resolutions.clear()
                session = ""
                reduce { copy(edits = emptyList(), resolving = emptySet()) }
                calendar.stop()
                todos.stop()
                travel.stop()
                favorites.stop()
                habits.stop()
                lines.stop()
                quizzes.stop()
                chores.stop()
                active?.cancel()
                refresh?.cancel()
            }
            LifeAction.Start, LifeAction.Refresh -> {
                if (sync.member.value.key != owner) return
                if (active?.isActive != true) observe()
                if (intent == LifeAction.Refresh) {
                    watchEdits()
                    calendar.dispatch(CalendarIntent.Refresh)
                    lines.dispatch(LineIntent.Refresh)
                    quizzes.dispatch(QuizIntent.Refresh)
                }
                load()
            }
            LifeAction.Skip, is LifeAction.Pin, is LifeAction.Move -> save(intent)
        }
    }

    /** 页面仅观察当前会话的待处理记录。补传回执到达时刷新所属列表。 */
    private fun watchEdits(): Unit {
        watching?.cancel()
        val sid = session.takeIf { it.isNotBlank() } ?: return
        watching = perform {
            var observed = false
            sync.edits.changes.collect {
                val edits = try { sync.edits.rows(owner, sid) }
                catch (e: CancellationException) { throw e }
                catch (_: Exception) {
                    if (isActive && sid == session) reduce { copy(editReadFailed = true) }
                    return@collect
                }
                if (!isActive || sid != session || owner != sync.member.value.key) return@collect
                val eventIds = edits.mapNotNull { (it.body as? EventEdit)?.id }.toSet()
                val taskIds = edits.mapNotNull { (it.body as? TaskEdit)?.id }.toSet()
                reduce { copy(edits = edits, editsOwner = owner, editReadFailed = false, calendar = calendar.copy(pendingEdits = eventIds),
                    todos = todos.copy(pendingEdits = taskIds)) }
                if (observed) {
                    calendar.dispatch(CalendarIntent.Refresh)
                    todos.dispatch(TodoIntent.Refresh)
                }
                observed = true
            }
        }
    }

    /** 本人处理按提交编号独立占用，其他表单不退出组合，退出页面时一起停止。 */
    private fun resolve(intent: LifeAction.Resolve): Unit {
        val token = intent.row.token
        if (token in state.value.resolving || intent.row !in state.value.edits || session.isBlank()) return
        val sid = session
        reduce { copy(resolving = resolving + token) }
        val operation = perform {
            try {
                val notice = sync.edits.resolveWithNotice(owner, sid, intent)
                if (isActive && sid == session && notice != null) emit(notice)
            } finally {
                if (isActive && sid == session) {
                    resolutions.remove(token)
                    reduce { copy(resolving = resolving - token) }
                }
            }
        }
        if (operation.isActive) resolutions[token] = operation
    }

    /** 日期跨日或双方约定改变时仅重算本地日期，聊天只观察发送失败数。 */
    private fun observe(): Unit {
        active = perform {
            val timeline = sync.timeline()
            this.launch {
                timeline.failedCount(owner).collect { count -> reduce { copy(failedMessages = count) } }
            }
            var last = sync.member.value.pair
            while (isActive) {
                // 同日也可能结束一站，复用前台时钟按实际时刻更新旅行入口。
                val now = Instant.now().epochSecond
                reduce { copy(nowSeconds = now) }
                val pair = sync.member.value.pair
                if (last != pair || day() != state.value.today) render()
                last = pair
                delay(60_000)
            }
        }
    }

    /** 读失败时保持未加载状态，拒绝写入。仅已读到但无法解析的内容可回退默认顺序。 */
    private suspend fun restorePreferences(): Boolean {
        if (state.value.preferences != null) return true
        val saved = try {
            sync.archive().read(owner, "life-home")
        } catch (e: CancellationException) { throw e }
        catch (e: Exception) {
            LoomiLogger.warn(e)
            return false
        }
        val restored = try {
            saved?.let { codec.decodeFromString<LifePreferences>(it) } ?: LifePreferences()
        } catch (_: SerializationException) {
            emit("本机排序无法解析，已显示默认顺序。调整后可重新保存。")
            LifePreferences()
        }
        reduce { copy(preferences = restored) }
        return true
    }

    /** 先展示本机档案。断网时保留日期并在待处理中给出明确重试入口。 */
    private fun load(): Unit {
        if (refresh?.isActive == true) return
        refresh = perform {
            render()
            val preferencesReady = restorePreferences()
            try {
                // 两份档案独立读取，偏好暂不可用也要继续加载离线纪念日。
                rows = sync.archive().anniversaries(owner).orEmpty()
                render()
                reduce { copy(localFailed = !preferencesReady) }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                LoomiLogger.warn(e)
                reduce { copy(localFailed = true) }
            }
            try {
                val fresh = api.anniversaries()
                sync.saveDates(owner, fresh)
                rows = fresh
                render()
                reduce { copy(datesFailed = false) }
            } catch (e: CancellationException) { throw e }
            catch (_: RequestFailure) { reduce { copy(datesFailed = true) } }
            catch (e: Exception) {
                LoomiLogger.warn(e)
                reduce { copy(datesFailed = true) }
            }
        }
    }

    /** 农历换算离开主线程，过期快照不得覆盖新数据。 */
    private suspend fun render(): Unit {
        val pair = sync.member.value.pair
        val today = day()
        val entries = rows
        val list = withContext(io) { agenda(today, pair, entries) }
        if (entries === rows && sync.member.value.key == owner) {
            reduce { copy(today = today, dates = list) }
            calendar.render()
        }
    }

    /** 保持排序与落盘一致，失败时原位置仍可重试。 */
    private fun save(intent: LifeAction): Unit {
        val prefs = state.value.preferences ?: return
        if (state.value.saving || !sync.member.value.writable || sync.member.value.key != owner) return
        val next = prefs.applyAction(intent)
        if (prefs == next) return
        reduce { copy(saving = true) }
        perform {
            try {
                sync.saveLifeHome(owner, codec.encodeToString(next))
                reduce { copy(preferences = next) }
            } finally { reduce { copy(saving = false) } }
        }
    }
}

/** 失败状态未变化时也反馈本次手动重试，成功或转入其他状态由列表自身展示。 */
internal suspend fun LifeEdits.resolveWithNotice(owner: String, session: String, intent: LifeAction.Resolve): String? {
    resolve(owner, session, intent.row, intent.choice)
    return when (intent.choice) {
        EditChoice.Copy -> "已另存本机日程"
        EditChoice.Discard -> null
        EditChoice.Retry -> if (rows(owner, session).any {
            it.token == intent.row.token && it.state == EditState.Failed
        }) "本次同步仍未成功，已保留修改，请联网后重试" else null
    }
}
