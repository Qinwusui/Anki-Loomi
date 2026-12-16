package com.anki.loomi.settings

import androidx.compose.runtime.*
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.anki.loomi.designsystem.LocalMember
import com.anki.loomi.designsystem.Notices
import com.anki.loomi.model.*
import com.anki.loomi.network.Api
import com.anki.loomi.sync.CycleAlerts
import com.anki.loomi.sync.Sync
import java.time.LocalDate
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import org.koin.compose.viewmodel.koinViewModel

/** 本人记录与伴侣只读日期分属不同的数据类型，不进入 SavedState。 */
@Immutable
data class MyState(
    val book: CycleBook? = null,
    val partner: PartnerCycle? = null,
    val loading: Boolean = true,
    val busy: Boolean = false,
    val sharingUnknown: Boolean = false,
    val preview: PartnerCycle? = null,
    val previewing: Boolean = false,
    val previewError: String = "",
    val preparingCard: Boolean = false,
    val cardOnline: Boolean = false,
    val cardError: String = "",
    val error: String = "",
    val reminderDays: Int = 0,
    val today: LocalDate = LocalDate.now(),
)

sealed interface MyIntent {
    data object Refresh : MyIntent
    data class Save(val book: CycleBook) : MyIntent
    data class Share(
        val enabled: Boolean,
        val scope: CycleScope? = null,
        val notesConfirmed: Boolean = false,
        val revision: Long? = null,
    ) : MyIntent
    data class Preview(val scope: CycleScope, val revision: Long? = null) : MyIntent
    data object ClearPreview : MyIntent
    data class PrepareCard(val selection: CycleCardSelection) : MyIntent
    data class Reminder(val days: Int) : MyIntent
}

/** 进入时联网校验。页面不可见后不再保留伴侣日历。 */
@Composable
fun MyRoute(session: Session, onSettings: () -> Unit, back: (() -> Unit)? = null,
    onCard: ((PendingCycleCard) -> Unit)? = null): Unit {
    val vm = koinViewModel<MyViewModel>()
    val member = LocalMember.current
    val state by vm.state.collectAsStateWithLifecycle()
    val scope = session.sessionId
    val active = member.writable
    val latestCard by rememberUpdatedState(onCard)
    LaunchedEffect(vm, scope, member.key, active) {
        if (active) vm.prepared.collect { card ->
            if (card.selection.coupleId == member.pair.id) latestCard?.invoke(card)
        }
    }
    var ready by remember(scope, member.key, active) { mutableStateOf(false) }
    DisposableEffect(vm, scope, member.key, active) {
        onDispose { vm.close() }
    }
    LifecycleResumeEffect(scope, member.key, active) {
        vm.open(session.user, scope, member)
        ready = true
        onPauseOrDispose { vm.pause() }
    }
    Notices(vm.effects)
    MyScreen(session.user, if (ready) state else MyState(), onSettings, back, vm::accept)
}

/** 以会话为边界。伴侣授权变化时先收回展示，再验证新的可见范围。 */
internal class MyViewModel(
    private val api: Api,
    private val sync: Sync,
    private val alerts: CycleAlerts,
) : ScreenModel<MyState, MyIntent>(MyState()) {
    private class Owner(val id: String, val sessionId: String, val female: Boolean, val pair: String)
    private var current: Owner? = null
    private var listeners: Job? = null
    private var loading: Job? = null
    private var writing: Job? = null
    private var partnerLoad: Job? = null
    private var previewJob: Job? = null
    private var cardJob: Job? = null
    private val cards = MutableSharedFlow<PendingCycleCard>()
    val prepared: SharedFlow<PendingCycleCard> = cards.asSharedFlow()

    /** 更换身份或返回页面后重新读取，未配对也允许访问个人数据。 */
    fun open(user: User, sessionId: String, member: Membership): Unit {
        val previous = current
        if (previous?.id != user.id || previous.sessionId != sessionId) close()
        if (!user.hasGender || member.uid != user.id) return
        val owner = current ?: Owner(user.id, sessionId, user.gender == "female",
            member.pair.id.takeIf { member.writable }.orEmpty())
        current = owner
        listeners = launch {
            if (owner.female) launch {
                alerts.days(owner.id).collect { days -> reduce { copy(reminderDays = days) } }
            }
            if (owner.pair.isNotEmpty()) {
                launch {
                    api.cardOnline.collect { online ->
                        if (!online) cardJob?.cancel()
                        reduce { copy(cardOnline = online, preparingCard = online && preparingCard) }
                    }
                }
                launch {
                    api.events.filter { it.couple_id == owner.pair }.collect { event ->
                        if (event.type == "cycle.changed") {
                            loadPartner(owner, clear = true)
                            if (owner.female && !state.value.busy) loadOwner(owner)
                        }
                    }
                }
                launch {
                    api.online.drop(1).collect { online ->
                        if (online) {
                            loadPartner(owner, clear = true)
                            if (owner.female && !state.value.busy) loadOwner(owner)
                        }
                        else {
                            partnerLoad?.cancel()
                            reduce { copy(partner = null) }
                        }
                    }
                }
            }
            while (isActive) {
                delay(30_000)
                reduce { copy(today = LocalDate.now()) }
                if (owner.pair.isNotEmpty()) loadPartner(owner)
                if (owner.female && state.value.sharingUnknown && !state.value.busy) loadOwner(owner)
            }
        }
        if (!state.value.busy) loadOwner(owner)
        loadPartner(owner, clear = true)
    }

    /** 系统弹窗与短暂切后台不销毁本人的编辑草稿，伴侣授权必须重新验证。 */
    fun pause(): Unit {
        clearPreview()
        cardJob?.cancel()
        listeners?.cancel()
        loading?.cancel()
        partnerLoad?.cancel()
        reduce { copy(partner = null, preparingCard = false, cardOnline = false, cardError = "") }
    }

    /** 离开页面清空身份，避免旧响应在新账号页面出现。 */
    fun close(): Unit {
        current = null
        pause()
        writing?.cancel()
        reduce { MyState() }
    }

    private fun loadOwner(owner: Owner) {
        if (!owner.female) {
            reduce { copy(loading = false, error = "") }
            return
        }
        loading?.cancel()
        loading = launch {
            try {
                val result = api.cycle(owner.sessionId)
                ensureActive()
                if (current === owner) reduce { copy(book = result, loading = false, sharingUnknown = false, error = "") }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (current === owner) reduce { copy(loading = false, sharingUnknown = true,
                    error = "个人日历读取失败，请联网重试") }
            }
        }
    }

    /** 只有服务器仍允许当前配对读取时才渲染，断网或失败立即隐藏。 */
    private fun loadPartner(owner: Owner, clear: Boolean = false) {
        if (current !== owner || owner.pair.isEmpty()) return
        if (!clear && partnerLoad?.isActive == true) return
        partnerLoad?.cancel()
        if (clear) reduce { copy(partner = null) }
        partnerLoad = launch {
            try {
                val partner = api.partnerCycle(owner.sessionId)
                ensureActive()
                val membership = sync.member.value
                if (current === owner && membership.writable && membership.pair.id == owner.pair &&
                    membership.uid == owner.id) reduce { copy(partner = partner.takeIf { it.authorized },
                        error = error.takeUnless { it == PARTNER_ERROR }.orEmpty()) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (current === owner) reduce { copy(partner = null, error = error.ifEmpty { PARTNER_ERROR }) }
            }
        }
    }

    /** 草稿变动、退出预览和切换账号时，旧请求即使迟到也不能恢复旧范围。 */
    private fun clearPreview() {
        previewJob?.cancel()
        previewJob = null
        reduce { copy(preview = null, previewing = false, previewError = "") }
    }

    private fun preview(owner: Owner, book: CycleBook, intent: MyIntent.Preview) {
        clearPreview()
        if (intent.revision != book.revision || owner.pair.isEmpty() || !sync.member.value.writable ||
            sync.member.value.pair.id != owner.pair) {
            reduce { copy(previewError = "记录或配对已更新，请重新打开共享范围") }
            return
        }
        reduce { copy(previewing = true) }
        previewJob = launch {
            try {
                val draft = ShareCycle(owner.id, owner.pair, book.revision, true, intent.scope)
                val view = api.previewCycle(draft, owner.sessionId)
                ensureActive()
                if (current !== owner) return@launch
                if (!view.authorized || state.value.book?.revision != book.revision ||
                    sync.member.value.pair.id != owner.pair || !sync.member.value.writable) {
                    reduce { copy(previewing = false, previewError = "共享范围已变化，请重新预览") }
                } else reduce { copy(preview = view, previewing = false) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (current === owner) reduce { copy(previewing = false, previewError = "预览失败，请联网重试") }
            }
        }
    }

    /** 本人可以单次分享；伴侣只能挑选已授权且仍然可见的项目。最终值由服务器重新生成。 */
    private fun prepareCard(owner: Owner, selection: CycleCardSelection) {
        val member = sync.member.value
        val mine = selection.ownerId == owner.id
        val partner = state.value.partner
        val allowed = if (mine) owner.female && state.value.book != null else
            member.pair.partnerId == selection.ownerId && partner?.authorized == true &&
                selection.fields.all { field -> partner.fields.any { it.wire == field } }
        if (!state.value.cardOnline || !allowed || !selection.allowed() || !member.writable || member.uid != owner.id ||
            member.pair.id != owner.pair || selection.coupleId != owner.pair) {
            reduce { copy(cardError = "当前无法分享这些内容，请重新选择") }
            return
        }
        reduce { copy(preparingCard = true, cardError = "") }
        cardJob = launch {
            try {
                val pending = api.previewCycleCard(selection, owner.sessionId)
                ensureActive()
                val active = sync.member.value
                if (current !== owner || !active.writable || active.key != member.key) return@launch
                if (!pending.matches(selection) || pending.card.snapshot != mine)
                    throw RequestFailure(409, "记录已变化")
                cards.emit(pending)
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (current !== owner) return@launch
                val hint = if (e is RequestFailure && e.status in listOf(400, 403, 404, 409))
                    "记录或共享权限已变化，请刷新后重新选择" else "暂时无法准备卡片，请联网后重新选择"
                reduce { copy(cardError = hint) }
                emit(hint)
            } finally {
                if (current === owner && isActive) reduce { copy(preparingCard = false) }
            }
        }
    }

    override fun accept(intent: MyIntent): Unit {
        if (intent == MyIntent.ClearPreview) return clearPreview()
        val owner = current ?: return
        if (state.value.busy || state.value.preparingCard) return
        if (intent is MyIntent.PrepareCard) return prepareCard(owner, intent.selection)
        if (intent == MyIntent.Refresh) {
            reduce { copy(loading = true, error = "", cardError = "", today = LocalDate.now()) }
            loadOwner(owner)
            loadPartner(owner, clear = true)
            return
        }
        if (!owner.female) return
        val before = state.value.book ?: return
        if (intent is MyIntent.Preview) return preview(owner, before, intent)
        if (intent is MyIntent.Share && intent.enabled) {
            if (intent.scope == null || intent.scope.fields.isEmpty() || intent.revision != before.revision) {
                emit("共享范围已过期，请重新核对")
                loadOwner(owner)
                return
            }
            if (!intent.notesConfirmed && intent.scope.needsNoteConfirmation(before.scope, state.value.today)) {
                emit("请单独确认私人备注的共享范围")
                return
            }
        }
        clearPreview()
        loading?.cancel()
        reduce { copy(busy = true, error = "") }
        writing = launch {
            try {
                val result = when (intent) {
                    is MyIntent.Save -> {
                        val next = intent.book
                        if (next.revision != before.revision) throw RequestFailure(409, "记录已有变化")
                        cycleError(next.periods, next.days, LocalDate.now())?.let { throw RequestFailure(400, it) }
                        api.saveCycle(CycleUpdate(owner.id, before.revision, next.periods, next.days, next.paused),
                            owner.sessionId)
                    }
                    is MyIntent.Share -> {
                        if (owner.pair.isEmpty() || !sync.member.value.writable ||
                            owner.pair != sync.member.value.pair.id) throw RequestFailure(403, "当前不可共享")
                        api.shareCycle(ShareCycle(owner.id, owner.pair, before.revision, intent.enabled,
                            intent.scope.takeIf { intent.enabled }, intent.notesConfirmed), owner.sessionId)
                    }
                    is MyIntent.Reminder -> {
                        alerts.set(owner.id, owner.sessionId, intent.days)
                        before
                    }
                    MyIntent.Refresh, MyIntent.ClearPreview, is MyIntent.Preview, is MyIntent.PrepareCard -> return@launch
                }
                ensureActive()
                if (current !== owner) return@launch
                reduce { copy(book = result, busy = false, loading = false,
                    sharingUnknown = sharingUnknown && intent is MyIntent.Reminder) }
                if (intent is MyIntent.Save) emit("已保存")
                launch { alerts.notifyIfDue(owner.sessionId, result) }
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                if (current !== owner) return@launch
                val message = when {
                    intent is MyIntent.Share -> "共享状态待确认，伴侣可能仍能查看。请联网核对"
                    e is RequestFailure && e.status == 409 -> "记录已在其他设备更新，请核对后重新操作"
                    e is RequestFailure -> e.reason
                    else -> "操作未确认，请联网刷新后重试"
                }
                reduce { copy(busy = false, loading = false, error = message,
                    sharingUnknown = sharingUnknown || intent is MyIntent.Share) }
                emit(message)
                if (intent is MyIntent.Share || e is RequestFailure && e.status == 409) loadOwner(owner)
            }
        }
    }

    private companion object {
        const val PARTNER_ERROR = "无法核对共享日历，请联网重试"
    }
}
