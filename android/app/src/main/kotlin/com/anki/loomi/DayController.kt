package com.anki.loomi

import com.anki.loomi.model.*
import com.anki.loomi.sync.safely
import java.time.LocalDate
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/** 生命周期由当前登录与配对的弹层托管。未确认素材、照片及令牌不落盘。 */
internal class DayController(
    private val scope: CoroutineScope,
    private val member: Membership,
    private val today: LocalDate,
    private val local: suspend (LocalDate) -> List<LifeSource>,
    private val mask: suspend (String) -> String,
    private val access: suspend (Boolean?) -> Boolean,
    private val call: suspend (LifeRequest) -> LifeState,
) {
    private val view = MutableStateFlow(DayView(today))
    val state: StateFlow<DayView> = view.asStateFlow()
    private var rows = emptyList<LifeSource>()
    private var online: Boolean? = null
    private var denied = false
    private var pendingTesting = false
    private var job: Job? = null

    /** 断线、重连或撤回立即清理摘要与待发素材。只保留查询回执所需的编号。 */
    fun connect(connected: Boolean): Unit {
        online = connected
        invalidate()
    }

    fun stop(): Unit {
        online = null
        clear()
    }

    private fun clear(): Unit {
        job?.cancel()
        rows = emptyList()
        val old = view.value
        view.value = DayView(old.day, old.filter, pending = old.pending)
    }

    fun invalidate(): Unit {
        clear()
        if (online == null || !member.writable) return
        val s = view.value
        val request = LifeRequest(if (s.pending.isEmpty()) "on_day" else "status", "memoir",
            onDay = LifeDay(s.day.toString(), member.pair.id), requestId = s.pending)
        perform {
            if (online == true) fetch(request)
            else fallback("当前离线")
        }
    }

    /** 只有用户对当前预览主动确认后才允许传出 confirm。 */
    fun send(intent: DayIntent): Unit {
        val s = view.value
        if (s.busy || online == null) return
        val panel = s.preview
        when (intent) {
            DayIntent.Refresh -> invalidate()
            DayIntent.Cancel -> if (s.pending.isNotEmpty()) {
                if (online != true) view.value = s.copy(notice = "请联网后再取消或查询原请求")
                else perform {
                    fetch(LifeRequest("cancel", "memoir", requestId = s.pending,
                        onDay = LifeDay(s.day.toString(), member.pair.id, pendingTesting)))
                }
            }
            DayIntent.Edit -> view.value = s.copy(preview = null, photo = "")
            is DayIntent.Date -> if (intent.date.year in 1..today.year && s.pending.isEmpty()) {
                view.value = s.copy(day = intent.date)
                invalidate()
            }
            is DayIntent.Filter -> view.value = s.copy(filter = intent.kind, chosen = emptyList(), preview = null).project(rows)
            is DayIntent.Toggle -> {
                if (!s.available || panel != null || s.groups.values.none { group -> group.any { it.id == intent.id } }) return
                val next = if (intent.id in s.chosen) s.chosen - intent.id else s.chosen + intent.id
                if (next.size > 12 || rows.count { it.kind == "photo" && it.id in next } > 4) {
                    view.value = s.copy(notice = "最多 12 条素材，其中照片最多 4 张")
                } else view.value = s.copy(chosen = next)
            }
            is DayIntent.Photo -> if (s.groups.values.any { group -> group.any { it.id == intent.id && it.kind == "photo" } }) {
                perform {
                    val image = mask(intent.id)
                    currentCoroutineContext().ensureActive()
                    view.value = s.copy(photo = image)
                }
            }
            DayIntent.Preview -> if (s.available && panel == null && s.chosen.isNotEmpty()) perform {
                val images = s.chosen.filter { id -> rows.any { it.kind == "photo" && it.id == id } }.map { mask(it) }
                currentCoroutineContext().ensureActive()
                fetch(LifeRequest("preview", "memoir", ids = s.chosen, albumImages = images,
                    onDay = LifeDay(s.day.toString(), member.pair.id)))
            }
            is DayIntent.Decoded -> if (panel != null && panel.remote.token == intent.token && intent.index in 0 until panel.imageCount) {
                val decoded = if (intent.ready) panel.decoded + intent.index else panel.decoded - intent.index
                view.value = s.copy(preview = panel.copy(decoded = decoded))
            }
            DayIntent.Confirm -> if (panel?.canConfirm == true && s.available) {
                pendingTesting = panel.remote.testing
                view.value = s.copy(preview = null, pending = panel.remote.requestId, available = false, chosen = emptyList())
                perform { fetch(panel.form.copy(action = "confirm", token = panel.remote.token)) }
            }
        }
    }

    /** 错误时保留日期和筛选。禁止在授权拒绝后回退到旧摘要。 */
    private fun perform(block: suspend () -> Unit): Unit {
        view.value = view.value.copy(busy = true)
        job = scope.launch {
            try {
                block()
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                val s = view.value
                if (e is RequestFailure && e.status in listOf(401, 403)) {
                    rows = emptyList()
                    denied = true
                    if (isActive) view.value = DayView(s.day, s.filter, busy = true, pending = s.pending,
                        notice = "访问权限已变化，请刷新")
                    // 仅令本机拒绝标记的落库不受关页取消影响，身份锁仍会拒绝跨登录写入。
                    withContext(NonCancellable) { safely { access(true) } }
                } else {
                    ensureActive()
                    val reason = when {
                        s.pending.isNotEmpty() -> "结果待核对，请刷新查询，勿重复生成"
                        e is RequestFailure -> e.reason
                        else -> "暂时无法加载，请检查网络后刷新"
                    }
                    view.value = s.copy(preview = null, photo = "", notice = reason)
                }
            } finally {
                ensureActive()
                view.value = view.value.copy(busy = false)
            }
        }
    }

    private suspend fun fallback(reason: String): Unit {
        val s = view.value
        if (denied || access(null)) {
            view.value = s.copy(notice = "请联网重新核对访问权限")
            return
        }
        val found = local(s.day)
        currentCoroutineContext().ensureActive()
        rows = found
        view.value = s.copy(notice = "$reason · 仅本机已同步的普通聊天，暂不能生成回忆录").project(rows)
    }

    /** 只接受同一日期和配对的响应；丢失回执后刷新只查原请求，不重发确认。 */
    private suspend fun fetch(q: LifeRequest): Unit {
        val result = try {
            call(q)
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            if (q.action != "on_day" || e is RequestFailure && e.status in listOf(401, 403)) throw e
            currentCoroutineContext().ensureActive()
            return fallback(if (e is RequestFailure && e.status in listOf(400, 404, 405)) "服务端需升级" else "连接失败，请刷新")
        }
        currentCoroutineContext().ensureActive()
        if (result.onDay == null && q.action == "on_day") return fallback("服务端需升级")
        if (result.onDay != q.onDay) throw RequestFailure(403, "访问范围已变化")
        if (q.action == "on_day" || q.action == "status") {
            access(false)
            currentCoroutineContext().ensureActive()
            denied = false
        }
        val s = view.value
        val ready = result.enabled && result.autoChat && result.features.any { it.feature == "memoir" && it.enabled }
        val receipt = result.tasks.firstOrNull { it.requestId == s.pending && it.feature == "memoir" }
        // 明确回滚的确认没有任务；其余缺失回执必须查询原编号，不能重发。
        val fenced = q.action == "cancel" && result.rejected && result.requestId == s.pending &&
            result.testing == pendingTesting
        val rejected = q.action == "confirm" && result.rejected || fenced
        val pending = s.pending.takeUnless { rejected || receipt != null && !receipt.pending }.orEmpty()
        val message = when {
            fenced -> "未完成的请求已取消，可以重新选择素材"
            result.message.isNotBlank() -> result.message
            receipt?.succeeded == true && result.testing -> "隔离测试已完成，未发到聊天"
            receipt?.succeeded == true -> "回忆录已自动发送至双人聊天"
            receipt != null -> receipt.summary
            pending.isNotEmpty() -> "结果待核对，请刷新查询，勿重复生成"
            !ready -> "回忆录暂未开放，仍可浏览"
            else -> ""
        }
        val panel = if (q.action == "preview" && result.token.isNotBlank() && result.preview.isNotBlank() &&
            result.requestId.isNotBlank() && ready) LifePanel(form = q, remote = result) else null
        rows = result.sources
        view.value = s.copy(available = ready && pending.isEmpty(), preview = panel, pending = pending,
            notice = message).project(rows)
    }
}
