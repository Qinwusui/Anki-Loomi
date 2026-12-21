package com.anki.loomi.chat

import androidx.compose.runtime.Immutable
import com.anki.loomi.model.*
import com.anki.loomi.sync.Sync
import java.io.IOException
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*

/** 展示在聊天上方的计数和操作弹层共享同一份引用，不复制原文。 */
@Immutable
data class MarkerView(
    val book: ChatMarkers = ChatMarkers(),
    val target: Marker? = null,
    val open: Boolean = false,
    val online: Boolean = false,
    val busy: Boolean = false,
    val error: String = "",
    val time: Long = now(),
)

/** 本机编辑与联网邀请分开，绝不自动重试共享操作。 */
sealed interface MarkerAction {
    data class Open(val row: Marker? = null) : MarkerAction
    data object Close : MarkerAction
    data object Refresh : MarkerAction
    data object Tick : MarkerAction
    data class Pin(val row: Marker, val remove: Boolean = false) : MarkerAction
    data class Later(val row: Marker, val remove: Boolean = false) : MarkerAction
    data class Settings(val value: MarkerSettings) : MarkerAction
    data class Send(val op: MarkerOp, val message: String = "", val at: Long = 0) : MarkerAction
}

/** 房间切换时同时释放正在进行的网络请求和 Room 观察。 */
internal class ChatMarkersController(
    private val member: Membership,
    private val sync: Sync,
    private val io: CoroutineDispatcher,
    private val state: () -> MarkerView,
    private val reduce: (MarkerView.() -> MarkerView) -> Unit,
    private val launch: (suspend CoroutineScope.() -> Unit) -> Job,
    private val emit: (String) -> Unit,
) {
    private var watch: Job? = null
    private var request: Job? = null

    /** 账号、配对或可写状态改变后从空视图重新绑定。 */
    fun bind(session: String?): Unit {
        watch?.cancel()
        request?.cancel()
        reduce { MarkerView() }
        if (session == null) return
        watch = launch {
            sync.timeline().observeMarkers(member.key).distinctUntilChanged().map {
                it?.let { json -> codec.decodeFromString<ChatMarkers>(json) } ?: ChatMarkers()
            }.flowOn(io).collect { next ->
                reduce { copy(book = next.prune(now()), time = now()) }
            }
        }
        refresh(session, verify = true)
    }

    /** 原件撤回后关闭对应目标，列表刷新也不能恢复它。 */
    fun recalled(id: String): Unit {
        if (state().target?.message == id) close()
        reduce { copy(book = book.without(id)) }
    }

    fun close(): Unit {
        request?.cancel()
        reduce { copy(target = null, open = false, busy = false, error = "") }
    }

    /** 手动刷新额外核对所有撤回。定时刷新只拉取共同列表。 */
    private fun refresh(session: String, verify: Boolean): Unit {
        if (request?.isActive == true) return
        request = launch {
            try {
                if (verify) sync.reconcileRecalls(member, session)
                sync.markers.remote(member, session)
                reduce { copy(online = true, error = if (verify) "" else error) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                reduce { copy(online = false) }
            }
        }
    }

    fun accept(action: MarkerAction, session: String): Unit {
        when (action) {
            MarkerAction.Close -> close()
            MarkerAction.Tick -> {
                reduce { copy(book = book.prune(now()), time = now()) }
                refresh(session, verify = false)
            }
            MarkerAction.Refresh -> refresh(session, verify = true)
            is MarkerAction.Open -> {
                reduce { copy(open = true, target = action.row, error = "", book = book.prune(now()), time = now()) }
                refresh(session, verify = true)
            }
            is MarkerAction.Pin, is MarkerAction.Later, is MarkerAction.Settings, is MarkerAction.Send -> {
                if (state().busy || !state().open) return
                request?.cancel()
                reduce { copy(busy = true, error = "") }
                request = launch {
                    try {
                        when (action) {
                            is MarkerAction.Pin -> sync.markers.local(member, session, action.row, true, action.remove)
                            is MarkerAction.Later -> sync.markers.local(member, session, action.row, false, action.remove)
                            is MarkerAction.Settings -> sync.markers.settings(member, session, action.value)
                            is MarkerAction.Send -> {
                                require(state().online)
                                sync.markers.remote(member, session, MarkerChange(member.pair.id, action.op, action.message, action.at))
                            }
                            MarkerAction.Close, MarkerAction.Tick, MarkerAction.Refresh, is MarkerAction.Open -> error("非编辑操作")
                        }
                        reduce { copy(busy = false, target = null, open = target == null, error = "") }
                        emit(if (action is MarkerAction.Send) "已同步" else "已保存 · 仅本机")
                    } catch (e: CancellationException) {
                        throw e
                    } catch (e: Exception) {
                        val status = (e as? RequestFailure)?.status
                        val offline = e is IOException || status == 404 || status == 401
                        val message = when (status) {
                            429 -> "今日已邀请 10 次，UTC+8 零点后可邀请其他消息"
                            403 -> "对方已关闭邀请，或配对状态已变化"
                            409 -> "每人每条消息只能邀请一次。置顶已满或记录已变更时，请刷新查看"
                            else -> "未能保存，请核对原消息或刷新重试"
                        }
                        reduce { copy(busy = false, online = online && !offline, error = message) }
                    }
                }
            }
        }
    }
}
