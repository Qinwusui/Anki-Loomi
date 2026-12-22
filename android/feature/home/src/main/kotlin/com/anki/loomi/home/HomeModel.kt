package com.anki.loomi.home

import com.anki.loomi.model.*
import com.anki.loomi.network.Api
import com.anki.loomi.sync.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.serialization.json.decodeFromJsonElement
import android.app.Application
import android.Manifest
import android.content.pm.PackageManager
import java.io.File
import java.time.*
import java.time.temporal.ChronoUnit

/** 同名心愿可由双方独立创建，只有同一记录才合并。 */
internal fun orderedWishes(rows: List<Entry>): List<Entry> =
    rows.sortedBy { it.createdAt }.distinctBy { it.id }

data class Question(val id: String, val title: String, val mine: Boolean, val answers: List<Entry>)
fun unlock(rows: List<Entry>, uid: String): List<Question> = rows.groupBy { it.id }.map { (id, entries) ->
    val mine = entries.any { it.authorId == uid }
    val both = mine && entries.any { it.authorId != null && it.authorId != uid && !it.locked }
    Question(id, entries.first().title, mine, if (both) entries else emptyList())
}.sortedByDescending { q -> rows.first { it.id == q.id }.createdAt }

data class Draft(val question: String = "", val answer: String = "", val capsule: String = "",
    val date: String = "", val place: String = "", val wish: String = "",
    val meetingDate: String = "", val meetingNote: String = "")
data class State(val partner: Presence? = null, val distance: String = "", val days: Long? = null,
    val meetingDays: Long? = null, val myCity: String = "", val partnerAvatar: File? = null,
    val myPresence: Presence? = null, val locationShared: Boolean = false, val weatherShared: Boolean = false,
    val questions: List<Question> = emptyList(), val capsules: List<Entry> = emptyList(),
    val places: List<Entry> = emptyList(), val wishes: List<Entry> = emptyList(), val draft: Draft = Draft(),
    /** 只保存当前授权版本，绝不把围栏中心带入 UI。 */
    val sharing: SharingMode = SharingMode.Off, val revision: Long = 0,
    val memberKey: String = "", val locationNotice: String = "",
    val withdrawal: WithdrawalPhase? = null,
    val meeting: MeetingState? = null, val myArrival: Arrival? = null, val peerArrival: Arrival? = null,
    val finePermission: Boolean = false, val meetingBusy: Boolean = false, val meetingError: String = "",
    val myStale: Boolean = false, val partnerStale: Boolean = false, val locating: Boolean = false,
    /** 下拉刷新仅跟踪首页数据请求，与位置采集状态独立。 */
    val refreshingHome: Boolean = false)
sealed interface Intent {
    /** 仅由首页的实际前台生命周期打开。 */
    data class MeetingVisible(val visible: Boolean) : Intent
    /** 空值仅刷新服务端状态，不采集新坐标。 */
    data class MeetingChange(val request: MeetingRequest? = null) : Intent
    data class Edit(val value: Draft) : Intent
    data class Answer(val id: String) : Intent
    data class Wish(val done: String? = null) : Intent
    data class ToggleWish(val id: String, val done: Boolean) : Intent
    data class RemoveWish(val id: String) : Intent
    data class RemovePin(val id: String) : Intent
    data class SaveMeeting(val date: String, val note: String) : Intent
    data object Nudge : Intent
    data object Night : Intent
    data object Ask : Intent
    data object Seal : Intent
    data object Pin : Intent
    data object Refresh : Intent
    /** 仅在地图实际可见且页面处于前台时为真。 */
    data class MapVisible(val visible: Boolean) : Intent
    /** 手动刷新位置，不重载问答等无关内容。 */
    data object RefreshLocation : Intent
}

/** Home 的单向状态入口。 */
class HomeViewModel(private val api: Api, private val sync: Sync, private val reporter: Reporter,
    private val io: CoroutineDispatcher, private val prefs: PreferencesStore, private val context: Application) : ScreenModel<State, Intent>(State()) {
    private var meetingJob: Job? = null
    private var meetingSession = ""
    private var meetingVisible = false
    private var meetingDirty = false
    private var loading: Job? = null
    private var positions: Job? = null
    private var refreshing: Job? = null
    // 位置推送先到时丢弃较早发出的 GET，尤其不能恢复已经撤回的共享。
    private var mySequence = 0L
    private var partnerSequence = 0L
    init {
        // 退出、同账号重新登录以及配对切换时，不让旧会话的回包重新填入位置卡。
        perform {
            api.sessions.map { it?.sessionId }.distinctUntilChanged().collect {
                clearMeeting()
                loadMeeting()
            }
        }
        // 撤回归登录会话所有。页面即使在执行期间销毁，重开后也能看到未核实状态。
        perform {
            combine(sync.member, api.sessions, reporter.withdrawal.status) { member, login, pending ->
                pending?.takeIf { it.matches(member, login) }?.phase
            }.distinctUntilChanged().collect { phase ->
                val previous = state.value.withdrawal
                reduce { copy(withdrawal = phase) }
                if (phase == WithdrawalPhase.Sending) clearMeeting()
                else if (previous == WithdrawalPhase.Sending) loadMeeting()
            }
        }
        // 离线期间也在每条样本的七日期限清掉内存中的距离。
        perform {
            state.map { it.meeting?.samples?.firstOrNull()?.at }.distinctUntilChanged().collectLatest { at ->
                if (at != null) {
                    delay(((at + 604800) * 1000 - System.currentTimeMillis()).coerceAtLeast(1))
                    reduce { projectMeeting(now()) }
                }
            }
        }
        perform {
            var lastWritable: Boolean? = null
            combine(sync.member, prefs.privacy) { member, privacy -> member to privacy.forMember(member) }
                .collect { (member, privacy) ->
                    val previous = state.value
                    val changed = previous.memberKey != member.key || lastWritable != member.writable
                    lastWritable = member.writable
                    val mode = if (privacy.pendingRevoke) SharingMode.Off else privacy.sharing
                    val consentChanged = previous.sharing != mode || previous.revision != privacy.sharingRevision
                    if (changed || consentChanged) refreshing?.cancel()
                    if (changed) clearMeeting()
                    reduce {
                        val current = if (memberKey != member.key) State(memberKey = member.key) else this
                        current.copy(sharing = mode, revision = privacy.sharingRevision,
                            locationShared = mode != SharingMode.Off, weatherShared = privacy.weather,
                            partner = if (changed) null else current.partner,
                            myPresence = if (consentChanged || changed) null else current.myPresence).visibleAt(now())
                    }
                    if (changed) reload() else if (consentChanged) loadPositions()
                    if (consentChanged && !changed) loadMeeting()
                }
        }
        // 断连期间可能错过撤回推送，重连后无需等下一次分钟轮询。
        perform { api.online.drop(1).filter { it }.collect { loadPositions(); loadMeeting() } }
        perform {
            api.events.collect { event ->
                val member = sync.member.value
                if (event.couple_id != member.pair.id || state.value.memberKey != member.key) return@collect
                when (event.type) {
                    "couple.meta" -> reload()
                    "meeting.changed" -> {
                        reduce { copy(meeting = null).projectMeeting(now()) }
                        loadMeeting()
                    }
                    "presence.location", "presence.status" -> if (member.writable) safely {
                        val mine = event.user_id == member.uid
                        if (!mine && event.user_id != member.pair.partnerId) return@safely
                        val p = codec.decodeFromJsonElement<Presence>(event.data)
                        if (p.userId != event.user_id || p.coupleId != member.pair.id) return@safely
                        val status = event.type == "presence.status"
                        if (!status) {
                            if (mine) mySequence++ else partnerSequence++
                            if (p.sampledAt == 0L) {
                                reduce { copy(meeting = null).projectMeeting(now()) }
                                loadMeeting()
                            }
                        }
                        reduce { receive(p, mine, status, now()) }
                    }
                }
            }
        }
        perform { reporter.locationNotice.collect { reduce { copy(locationNotice = it) } } }
        // 仅在陈旧和过期边界唤醒。断网时也必须移除坐标、距离和派生字段。
        perform {
            state.map { it.myPresence?.sampledAt to it.partner?.sampledAt }.distinctUntilChanged()
                .collectLatest { (mine, partner) ->
                    val deadlines = listOfNotNull(mine, partner).filter { it > 0 }
                        .flatMap { listOf(it + 120, it + 900) }.distinct().sorted()
                    for (at in deadlines) {
                        delay((at * 1000 - System.currentTimeMillis()).coerceAtLeast(0))
                        reduce { visibleAt(now()) }
                    }
                }
        }
        perform { while (isActive) { delay(60000); reload() } }
    }

    /** 活动前台页独占见面信息。切用户、退后台或解绑时取消网络并清除位置派生值。 */
    private fun clearMeeting() {
        meetingJob?.cancel()
        meetingJob = null
        meetingSession = ""
        meetingDirty = false
        reduce { copy(meeting = null, meetingBusy = false, meetingError = "", finePermission = false).projectMeeting(now()) }
    }

    /** 聚合在途通知。新读取不能取消撤回指令，写请求不自动重发。 */
    private fun loadMeeting(command: MeetingRequest? = null) {
        val member = sync.member.value
        if (!meetingVisible || !member.writable || member.key != state.value.memberKey) return
        if (state.value.withdrawal == WithdrawalPhase.Sending) return
        if (state.value.meetingBusy) {
            if (command == null) meetingDirty = true
            return
        }
        if (command != null) {
            val current = state.value.meeting ?: return
            if (command.action == MeetingAction.Disable) {
                if (!current.trendMine || command.round.isBlank() || command.round != current.round) return
                // 应用负责实际撤回，页面只等结果并重读。不把任务交给 clearMeeting 取消。
                val task = reporter.withdrawal.stop(meetingSession, command) ?: return
                clearMeeting()
                perform {
                    task.join()
                    if (sync.member.value.key == member.key && state.value.meeting == null) loadMeeting()
                }
                return
            }
            if (command.version != current.version) return
        }
        meetingJob?.cancel()
        val fine = context.checkSelfPermission(Manifest.permission.ACCESS_FINE_LOCATION) == PackageManager.PERMISSION_GRANTED
        reduce { copy(finePermission = fine, meetingBusy = command != null).projectMeeting(now()) }
        meetingJob = perform {
            try {
                val session = api.sessions.first()?.takeIf { it.user.id == member.uid } ?: throw RequestFailure(401, "会话已失效")
                val result = api.meeting(session.sessionId, member, command)
                val login = api.sessions.first()
                ensureActive()
                if (!meetingVisible || !sync.member.value.writable || sync.member.value.key != member.key ||
                    login?.sessionId != session.sessionId) return@perform
                if (!meetingDirty) {
                    meetingSession = session.sessionId
                    reporter.withdrawal.checked(meetingSession, result)
                }
                reduce { acceptMeeting(result, meetingDirty, now()) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                ensureActive()
                if (member.key != sync.member.value.key) return@perform
                val message = when ((e as? RequestFailure)?.status) {
                    404 -> "当前服务器尚未支持到达与趋势，可继续查看两人位置和见面倒计时。"
                    409 -> "约定或位置授权已变化，请刷新后重新确认。"
                    else -> if (command == null) "暂时无法同步，请重试。" else "操作未确认，请联网刷新后重试。"
                }
                reduce { copy(meeting = null, meetingBusy = false, meetingError = message).projectMeeting(now()) }
            } finally {
                if (isActive && meetingDirty) {
                    meetingDirty = false
                    meetingJob = null
                    loadMeeting()
                }
            }
        }
    }

    /** 位置请求独立于归档列表，并以当前配对及每一方的推送序号为准。 */
    private fun loadPositions() {
        positions?.cancel()
        val member = sync.member.value
        if (!member.writable || member.key != state.value.memberKey) return
        positions = perform {
            val partnerAtStart = partnerSequence
            val mineAtStart = mySequence
            suspend fun read(mine: Boolean) {
                val p = if (mine) api.myPresence() else api.partner()
                ensureActive()
                val current = sync.member.value
                if (!current.writable || member.key != current.key) return
                if (mine && mineAtStart != mySequence || !mine && partnerAtStart != partnerSequence) return
                val expected = if (mine) member.uid else member.pair.partnerId
                if (p != null && (p.coupleId != member.pair.id || p.userId != expected)) return
                reduce { receive(p, mine, statusOnly = false, at = now()) }
            }
            coroutineScope {
                if (state.value.locationShared) launch { safely { read(true) } }
                read(false)
            }
        }
    }

    /** 用户操作和分钟轮询保留原有归档路径。 */
    private fun reload(pulled: Boolean = false) {
        loadMeeting()
        loadPositions()
        val showRefresh = pulled || state.value.refreshingHome
        loading?.cancel()
        val request = perform {
            val member = sync.member.value
            val archive = sync.archive()
            val sealed = archive.capsules(member.key).orEmpty()
            val list = archive.wishes(member.key).orEmpty()
            val days = try { ChronoUnit.DAYS.between(LocalDate.parse(member.pair.loveStartDate), LocalDate.now()) + 1 }
                catch (_: DateTimeException) { null }
            val meetingDays = try {
                member.pair.nextMeetingDate.takeIf { it.isNotBlank() }?.let {
                    ChronoUnit.DAYS.between(LocalDate.now(), LocalDate.parse(it))
                }
            } catch (_: DateTimeException) { null }
            reduce { copy(days = days, meetingDays = meetingDays, capsules = sealed, wishes = list) }
            if (member.partnerAvatar.isNotBlank()) {
                safely {
                    val file = sync.cache.download(member, DownloadFolder.Avatar, member.partnerAvatar)
                    reduce { copy(partnerAvatar = file) }
                }
            }
            val questions = unlock(api.daily(), member.uid)
            val capsules = api.capsules().sortedBy { it.unlockAt }
            val places = api.footprints()
            val wishes = orderedWishes(api.wishes())
            if (!sync.saveHome(member.key, capsules, wishes)) return@perform
            reduce { copy(questions = questions, capsules = capsules, places = places, wishes = wishes) }
        }
        loading = request
        if (showRefresh) {
            reduce { copy(refreshingHome = true) }
            request.invokeOnCompletion {
                if (loading === request) reduce { copy(refreshingHome = false) }
            }
        }
    }
    override fun accept(intent: Intent): Unit {
        val d = state.value.draft
        when (intent) {
            is Intent.MeetingVisible -> {
                meetingVisible = intent.visible
                if (meetingVisible) loadMeeting() else clearMeeting()
            }
            is Intent.MeetingChange -> loadMeeting(intent.request)
            is Intent.Edit -> reduce { copy(draft = intent.value) }
            Intent.Refresh -> {
                reload(pulled = true)
                if (state.value.locationShared) accept(Intent.RefreshLocation)
            }
            is Intent.MapVisible -> {
                reduce { visibleAt(now()) }
                reporter.viewingMap(intent.visible && sync.member.value.writable)
            }
            Intent.RefreshLocation -> if (refreshing?.isActive != true && sync.member.value.writable) {
                refreshing = perform {
                    reduce { copy(locating = true) }
                    try {
                        if (state.value.locationShared) reporter.refreshLocation()
                        loadPositions()
                        positions?.join()
                    } finally {
                        reduce { copy(locating = false) }
                    }
                }
            }
            Intent.Nudge -> perform { api.nudge(); emit("想念已送出") }
            Intent.Night -> perform { reporter.report(true); emit("晚安，明天见") }
            else -> perform {
                when (intent) {
                    Intent.Ask -> api.daily(EntryInput(title = d.question))
                    is Intent.Answer -> api.daily(EntryInput(questionId = intent.id, content = d.answer))
                    is Intent.Wish -> api.wishes(EntryInput(title = intent.done ?: d.wish, done = intent.done != null))
                    is Intent.ToggleWish -> api.updateWish(intent.id, intent.done)
                    is Intent.RemoveWish -> api.deleteWish(intent.id)
                    is Intent.RemovePin -> api.deleteFootprint(intent.id)
                    is Intent.SaveMeeting -> {
                        val parsed = LocalDate.parse(intent.date.trim()).toString()
                        api.updateCoupleMeta(CoupleMetaInput(sync.member.value.pair.loveStartDate, parsed, intent.note.trim()))
                        sync.refresh()
                        emit("下次见面日已保存")
                    }
                    Intent.Seal -> {
                        val time = LocalDate.parse(d.date).atStartOfDay(ZoneId.systemDefault()).toEpochSecond()
                        require(time > now())
                        api.capsules(EntryInput(title = "给未来的你", content = d.capsule, unlockAt = time))
                    }
                    Intent.Pin -> {
                        val member = sync.member.value
                        val point = withContext(io) { reporter.location() }
                            ?: throw RequestFailure(400, "请授予定位权限并获取近期定位")
                        if (!member.writable || sync.member.value.key != member.key || !sync.member.value.writable) return@perform
                        api.footprints(EntryInput(title = d.place, latitude = point.latitude, longitude = point.longitude))
                    }
                    is Intent.Edit, Intent.Night, Intent.Nudge, Intent.Refresh,
                    is Intent.MapVisible, is Intent.MeetingChange, is Intent.MeetingVisible, Intent.RefreshLocation -> return@perform
                }
                reduce { copy(draft = Draft()) }
                reload()
            }
        }
    }
}
