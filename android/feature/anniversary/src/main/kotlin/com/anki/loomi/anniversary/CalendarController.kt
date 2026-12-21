package com.anki.loomi.anniversary

import androidx.compose.runtime.Immutable
import com.anki.loomi.model.*
import com.anki.loomi.network.Api
import com.anki.loomi.sync.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.flow.filter
import java.time.LocalDate
import java.time.ZoneId

/** 月周列表共用一个选中日期和同一份只读投影。 */
enum class CalendarMode(val title: String) { Month("月"), Week("周"), List("列表") }

/** 页面输入。私有保存与明确授权上传分离。 */
sealed interface CalendarIntent {
    data class Start(val session: String, val female: Boolean) : CalendarIntent
    data class Browse(val date: LocalDate, val mode: CalendarMode) : CalendarIntent
    /** 首次仅预览。后续每次只允许应用当前预览中的一个明确选择。 */
    data class Device(val date: LocalDate, val choice: DeviceChoice? = null) : CalendarIntent
    data object Refresh : CalendarIntent
    data class Save(val before: CalendarItem?, val plan: Plan, val minutes: Int, val id: String,
        val atStart: Boolean = false) : CalendarIntent
    data class Remote(val item: CalendarItem, val action: PlanAction) : CalendarIntent
    data class Remove(val item: CalendarItem) : CalendarIntent
}

/** 仅自建日程具有可编辑的来源，实际经期标记保存在独立状态中。 */
@Immutable
data class CalendarLine(val date: LocalDate, val title: String, val row: PersonalPlan? = null, val anchor: LocalDate? = null)

/** 待处理邀请不进入个人日程，受限数据仅在页面前台存在。 */
@Immutable
data class CalendarState(
    val ready: Boolean = false, val online: Boolean = false, val failed: Boolean = false,
    val busy: Boolean = false, val saved: Int = 0, val selected: LocalDate? = null,
    val mode: CalendarMode = CalendarMode.Month, val dates: List<CalendarLine> = emptyList(),
    val soon: List<AgendaDate> = emptyList(), val inbox: List<CalendarItem> = emptyList(),
    val ownDays: List<LocalDate> = emptyList(), val partnerDays: List<LocalDate> = emptyList(),
    val device: List<DeviceChange>? = null, val deviceIssue: String = "", val deviceUnsupported: Int = 0,
    val pendingEdits: Set<String> = emptySet(),
    val all: List<PersonalPlan> = emptyList(), val problem: String = "",
)

/** 本机行绝不因另一端的删除或重名被误覆盖，已同步的行则以本次完整响应为准。 */
internal fun reconcilePlans(uid: String, old: List<PersonalPlan>, items: List<CalendarItem>): List<PersonalPlan> {
    val owned = items.filter { it.owner == uid }.associateBy { it.id }
    val local = old.associateBy { it.item.id }
    val drafts = old.filter { it.item.revision == 0L && it.item.id !in owned }
    val collisions = old.filter {
        it.item.revision == 0L && it.item.id in owned && it.item.plan != owned[it.item.id]?.plan
    }.map { it.copy(item = it.item.copy(id = messageKey())) }
    return drafts + collisions + owned.values.map { next ->
        val prior = local[next.id]
        if (prior == null || (prior.item.revision == 0L && prior.item.plan != next.plan)) PersonalPlan(next)
        else prior.copy(item = next)
    }
}

/** 用实际瞬间裁剪区间。跨午夜在两天均可见，恰好午夜结束不会多占一天。 */
internal fun planLines(rows: List<PersonalPlan>, from: LocalDate, through: LocalDate, zone: ZoneId): List<CalendarLine> =
    rows.flatMap { row ->
        val plan = row.item.plan
        plan.occurrences(from, through, zone).flatMap { slot ->
            val start = slot.start.toLocalDate()
            val end = slot.end.toLocalDate()
            val days = maxOf(from, start).toEpochDay()..minOf(through, slot.end.minusNanos(1).toLocalDate()).toEpochDay()
            val period = "${slot.start.toLocalTime()}–" + (if (start == end) "" else "次日 ") + slot.end.toLocalTime()
            days.map { day ->
                val date = LocalDate.ofEpochDay(day)
                val prefix = if (date > start) "续 · " else ""
                CalendarLine(date, "$prefix$period  ${plan.title} · ${plan.kind.label}", row, slot.anchor)
            }
        }
    }.sortedWith(compareBy({ it.date }, { it.title }))

/** 复用生活页宿主作用域。所有任务随宿主暂停取消，刷新与写入串行，授权失效独立抢先清空。 */
internal class CalendarController(
    private val api: Api, private val sync: Sync, private val io: CoroutineDispatcher,
    private val today: () -> LocalDate, private val entries: () -> List<Entry>,
    private val state: () -> CalendarState, private val update: (CalendarState.() -> CalendarState) -> Unit,
    private val notice: (String) -> Unit, private val launchTask: (suspend CoroutineScope.() -> Unit) -> Job,
) {
    private val member = sync.member.value
    private var session = ""
    private var generation = 0L
    private var active: Job? = null
    private var loading: Job? = null
    private var rendering: Job? = null
    private var mutation: Job? = null
    private var periods: Job? = null
    private var online = false
    private var remoteWrite = false
    private var female = false
    private var reload = false

    /** 先撤销可见性，后续新登录必须重新取得授权。 */
    fun stop(): Unit {
        generation++
        remoteWrite = false
        session = ""
        listOf(active, loading, rendering, mutation, periods).forEach { it?.cancel() }
        online = false
        reload = false
        update { CalendarState(selected = selected, mode = mode, saved = saved) }
    }

    private fun valid(): Boolean = session.isNotEmpty() && sync.member.value.key == member.key && sync.member.value.writable

    fun dispatch(intent: CalendarIntent): Unit {
        when (intent) {
            is CalendarIntent.Start -> {
                stop()
                if (!member.writable || member.key != sync.member.value.key) return
                session = intent.session
                female = intent.female
                active = launchTask {
                    launch {
                        api.events.filter { it.couple_id.isBlank() || it.couple_id == member.pair.id }.collect {
                            if (it.type == "cycle.changed") readPeriods()
                            if (it.type == "calendar.changed") refresh()
                        }
                    }
                    launch {
                        api.cardOnline.collectLatest {
                            online = it
                            readPeriods()
                            if (it) refresh() else disconnect()
                        }
                    }
                    while (isActive) {
                        delay(30_000)
                        readPeriods()
                        render()
                    }
                }
                refresh()
            }
            is CalendarIntent.Browse -> {
                update { copy(selected = intent.date, mode = intent.mode, device = null, deviceIssue = "") }
                render()
                readPeriods()
            }
            CalendarIntent.Refresh -> refresh()
            is CalendarIntent.Device -> device(intent)
            is CalendarIntent.Remote, is CalendarIntent.Save, is CalendarIntent.Remove -> write(intent)
        }
    }

    /** 断线先清掉所有伴侣投影，再异步重算本人预览。只取消依赖在线回执的修改。 */
    private fun disconnect(): Unit {
        loading?.cancel()
        rendering?.cancel()
        if (remoteWrite) mutation?.cancel()
        val uid = member.uid
        update {
            copy(online = false, inbox = emptyList(), soon = emptyList(),
                dates = dates.filter { it.row == null || it.row.item.owner == uid },
                all = all.filter { it.item.owner == uid })
        }
        render()
        if (!state().ready) refresh()
    }

    /** 不留原始健康记录。暂停、失联、翻页和字段失效都先撤销前一份数据。 */
    private fun readPeriods(): Unit {
        periods?.cancel()
        update { copy(ownDays = emptyList(), partnerDays = emptyList()) }
        if (!online || !valid()) return
        val date = state().selected ?: today()
        val from = date.withDayOfMonth(1).minusWeeks(1)
        val through = from.plusDays(48)
        periods = launchTask {
            if (female) launch {
                try {
                    val book = api.cycle(session)
                    ensureActive()
                    val own = PartnerCycle(true, book.periods, fields = listOf(CycleField.Period),
                        visibleThrough = today().toString()).periodDays(from, through)
                    if (valid()) update { copy(ownDays = own) }
                } catch (e: CancellationException) { throw e }
                catch (_: Exception) { update { copy(ownDays = emptyList()) } }
            }
            try {
                val days = api.partnerCycle(session).periodDays(from, through)
                ensureActive()
                if (valid()) update { copy(partnerDays = days) }
            } catch (e: CancellationException) { throw e }
            catch (_: Exception) { update { copy(partnerDays = emptyList()) } }
        }
    }

    /** 限定当前月份和七天近期预览，避免 UI 展开无限循环。 */
    fun render(): Unit {
        if (!valid()) return
        rendering?.cancel()
        val s = state()
        val now = today()
        val date = s.selected ?: now
        val pair = sync.member.value.pair
        val source = entries()
        rendering = launchTask {
            val (visible, soon) = withContext(io) {
                val from = if (s.mode == CalendarMode.Week) date.minusDays(date.dayOfWeek.value - 1L) else date.withDayOfMonth(1)
                val through = if (s.mode == CalendarMode.Week) from.plusDays(6) else from.plusMonths(1).minusDays(1)
                val rows = agenda(from, pair, source).filter { it.date <= through }.map { CalendarLine(it.date, it.title) }
                val zone = ZoneId.systemDefault()
                val visible = rows + planLines(s.all, from, through, zone)
                val soon = planLines(s.all, now, now.plusDays(7), zone).map { AgendaDate(it.date, it.title) }
                visible.sortedBy { it.date } to soon
            }
            if (valid()) update { copy(dates = visible, soon = soon) }
        }
    }

    private fun refresh(): Unit {
        if (!valid()) return
        if (state().busy) { reload = true; return }
        loading?.cancel()
        loading = launchTask {
            try {
                val local = sync.editCalendar(member.key, session) { it }
                ensureActive()
                if (!valid()) return@launchTask
                update { copy(ready = true, all = local, failed = false, inbox = emptyList(), online = false) }
                render()
                if (online) consume(api.calendar(session))
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                update { copy(online = false, failed = e !is RequestFailure || e.status != 404) }
            }
        }
    }

    /** 对方日程和待处理邀请不会写入离线缓存。撤回后重读即消失。 */
    private suspend fun consume(book: CalendarBook): Unit {
        currentCoroutineContext().ensureActive()
        require(online && valid() && book.couple == member.pair.id && book.items.all {
            (it.owner == member.uid || it.owner == member.pair.partnerId) && it.plan.valid() && it.revision > 0
        })
        val local = sync.editCalendar(member.key, session) { reconcilePlans(member.uid, it, book.items) }
        currentCoroutineContext().ensureActive()
        if (!online || !valid()) return
        val shared = book.items.filter { it.owner != member.uid }
        update {
            copy(online = true, failed = false,
                all = local + shared.filter { it.status == PlanStatus.Accepted }.map { PersonalPlan(it) },
                inbox = shared.filter { it.status == PlanStatus.Pending })
        }
        render()
    }

    /** 设备同步仅在本人点击时进行。失败不重放写入，需重新预览。 */
    private fun device(intent: CalendarIntent.Device): Unit {
        if (!valid() || state().busy || !state().ready || intent.date != (state().selected ?: today())) return
        val choice = intent.choice
        if (choice != null && choice.change !in state().device.orEmpty()) return
        val expected = session
        val started = generation
        if (loading?.isActive == true) reload = true
        loading?.cancel()
        remoteWrite = choice?.direction == DeviceDirection.ToApp && (choice.change.before?.revision ?: 0) > 0
        update { copy(busy = true, deviceIssue = "") }
        mutation = launchTask {
            try {
                val result = sync.devicePreview(member.key, expected, intent.date, choice)
                ensureActive()
                if (!valid() || started != generation || expected != session) return@launchTask
                update { copy(device = result.changes, deviceUnsupported = result.unsupported) }
                if (choice != null) {
                    reload = true
                    if (choice.direction == DeviceDirection.ToApp) sync.armCalendar(expected)
                    notice("已处理这项日历差异")
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                val hint = if (e is SecurityException) "日历权限已关闭，仍可使用恋屿日历"
                    else "日历可能已变更或系统不支持。请检查权限后重新预览，已上传日程需联网。"
                if (started == generation && valid() && expected == session) update { copy(device = null, deviceIssue = hint) }
                if (choice != null) reload = true
            } finally {
                if (started == generation && valid() && expected == session) {
                    remoteWrite = false
                    update { copy(busy = false) }
                    if (reload) { reload = false; refresh() }
                }
            }
        }
    }

    private fun write(intent: CalendarIntent): Unit {
        if (!valid() || state().busy || !state().ready) return
        loading?.cancel()
        val started = generation
        // 普通编辑的本机提交不跟随网络瞬断取消，邀请等操作仍必须在线。
        remoteWrite = intent is CalendarIntent.Remote
        update { copy(busy = true, problem = "", device = null) }
        mutation = launchTask {
            try {
                when (intent) {
                    is CalendarIntent.Save -> {
                        require(intent.plan.valid() && intent.minutes in 0..10080 && (!intent.atStart || intent.minutes == 0))
                        val prior = intent.before
                        if (prior != null && prior.revision > 0 && prior.plan != intent.plan) {
                            require(prior.id == intent.id)
                            sync.edits.submit(member.key, session, LifeEdit(EventEdit(prior, intent.plan), intent.minutes, intent.atStart))
                            ensureActive()
                            if (valid()) {
                                update { copy(saved = saved + 1, failed = false) }
                                notice("已保存修改 · 待同步")
                            }
                            return@launchTask
                        }
                        editLocal(intent, null)
                    }
                    is CalendarIntent.Remove -> editLocal(null, intent.item)
                    is CalendarIntent.Remote -> {
                        val item = intent.item
                        require(state().online)
                        val request = CalendarChange(member.pair.id, item.id, item.revision, intent.action,
                            item.plan.takeIf { item.revision == 0L && intent.action in listOf(PlanAction.Invite, PlanAction.Save) })
                        consume(api.changeCalendar(request, session))
                    }
                    is CalendarIntent.Device, is CalendarIntent.Browse, CalendarIntent.Refresh, is CalendarIntent.Start -> return@launchTask
                }
                if (valid()) {
                    update { copy(saved = saved + 1, failed = false) }
                    try {
                        sync.armCalendar(session)
                        notice("日历已更新")
                    } catch (e: CancellationException) { throw e }
                    catch (_: Exception) { notice("日历已更新，提醒将在下次巡检时重试") }
                }
            } catch (e: CancellationException) { throw e }
            catch (e: Exception) {
                val issue = if (intent is CalendarIntent.Save && intent.id in state().pendingEdits)
                    "已有修改待同步，请先到生活页的待处理核对" else if (e is RequestFailure && e.status == 409)
                    "日程已变更，已保留输入。刷新后核对，可另存本机副本。" else "未能完成，请检查输入或联网重试"
                update { copy(problem = issue, failed = true) }
            } finally {
                if (started == generation) {
                    remoteWrite = false
                    update { copy(busy = false) }
                    if (reload) { reload = false; refresh() }
                }
            }
        }
    }

    /** 修改始终比对编辑器打开时的版本，防止另一个页面或闹钟覆盖当前输入。 */
    private suspend fun editLocal(save: CalendarIntent.Save?, remove: CalendarItem?): Unit {
        val local = sync.editCalendar(member.key, session) { rows ->
            val id = save?.id ?: requireNotNull(remove).id
            val prior = rows.find { it.item.id == id }
            val next = rows.filterNot { it.item.id == id }
            if (save == null) {
                require(remove?.revision == 0L && prior?.item == remove)
                next
            } else {
                val item = prior?.item ?: CalendarItem(id, member.uid, 0, PlanStatus.Private, save.plan)
                require(prior?.item == save.before || (prior != null && prior.item.plan == save.plan))
                require(item.revision == 0L || item.plan == save.plan)
                next + PersonalPlan(item.copy(plan = save.plan), save.minutes, prior?.delivered.orEmpty(), save.atStart)
            }
        }
        if (valid()) {
            update { copy(all = local + all.filter { it.item.owner != member.uid }) }
            render()
        }
    }
}
