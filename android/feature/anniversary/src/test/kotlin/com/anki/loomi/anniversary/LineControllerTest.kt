package com.anki.loomi.anniversary

import com.anki.loomi.model.*
import com.anki.loomi.network.Api
import com.anki.loomi.network.Envelope
import com.anki.loomi.sync.Sync
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.startCoroutineUninterceptedOrReturn
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test
import org.mockito.Mockito.*
import java.io.IOException

/** 真实状态机配合可控网络，断线时只允许读回核对。 */
@OptIn(ExperimentalCoroutinesApi::class)
class LineControllerTest {
    private val member = Membership("me", Couple("pair", status = "active", partnerId = "you"))
    private val api = mock(Api::class.java)
    private val sync = mock(Sync::class.java)
    private val online = MutableStateFlow(true)
    private val members = MutableStateFlow(member)
    private val events = MutableSharedFlow<Envelope>()
    private val read = LineRequest("pair", LineAction.Read)
    private val round = LineRound("g", LineKind.Three, LineMode.Live, LinePhase.Playing, true, listOf(0,3))
    private val playing = LineBook("pair", "me", 4, round)
    private val waiting = playing.copy(revision = 5, round = round.copy(undo = false))
    private var state = LineState()

    /** 控制器随生活页停止。 */
    private fun TestScope.controller(): LineController {
        `when`(sync.member).thenReturn(members)
        `when`(api.cardOnline).thenReturn(online)
        `when`(api.events).thenReturn(events)
        return LineController(api, sync, { state }, { state = it }, { backgroundScope.launch(block = it) })
    }

    /** 离线探测和空档案不产生虚假待办，已知对局断线需提示，换会话清除。 */
    @Test fun offlineDiscoveryStaysQuiet(): Unit = runTest {
        val empty = LineBook("pair", "me", 0)
        `when`(api.lines("s", member, read)).thenAnswer { throw IOException() }.thenReturn(empty)
            .thenAnswer { throw IOException() }.thenReturn(playing).thenAnswer { throw IOException() }
        `when`(api.lines("new", member, read)).thenAnswer { throw IOException() }
        online.value = false
        val controller = controller()
        controller.start("s")
        runCurrent()
        assertFalse(state.pending)
        assertFalse(state.failed)
        controller.dispatch(LineIntent.Refresh)
        runCurrent()
        assertEquals(empty, state.book)
        controller.dispatch(LineIntent.Refresh)
        runCurrent()
        assertFalse(state.pending)
        controller.dispatch(LineIntent.Refresh)
        runCurrent()
        assertEquals(playing, state.book)
        controller.stop()
        controller.start("s")
        runCurrent()
        assertTrue(state.pending)
        assertTrue(state.failed)
        controller.start("new")
        runCurrent()
        assertFalse(state.pending)
        controller.stop()
    }

    /** 真实前台补读未完成前锁定提交，原版本返回后只提交一次。 */
    @Test fun confirmAfterSlowPoll(): Unit = runTest {
        val result = CompletableDeferred<LineBook>()
        val delayed: suspend () -> LineBook = { result.await() }
        val move = LineRequest("pair", LineAction.Play, 4, "g", cell = 1)
        val next = playing.copy(revision = 5, round = round.copy(moves = listOf(0, 3, 1)))
        `when`(api.lines("s", member, read)).thenReturn(playing).thenAnswer { call ->
            @Suppress("UNCHECKED_CAST")
            delayed.startCoroutineUninterceptedOrReturn(call.rawArguments.last() as Continuation<LineBook>)
        }
        `when`(api.lines("s", member, move)).thenReturn(next)
        val controller = controller()
        controller.start("s")
        runCurrent()
        advanceTimeBy(10_001)
        assertTrue(state.busy)
        controller.dispatch(LineIntent.Send(playing, move))
        runCurrent()
        assertEquals(playing, state.book)
        result.complete(playing.copy())
        runCurrent()
        assertFalse(state.busy)
        controller.dispatch(LineIntent.Send(playing, move))
        runCurrent()
        assertEquals(next, state.book)
        verify(api, times(1)).lines("s", member, move)
        controller.stop()
    }

    /** 重复落子、丢回执、迟到操作、本人换号都不能改变对方申请。 */
    @Test fun lostReceiptThenRejoin(): Unit = runTest {
        val move = LineRequest("pair", LineAction.Play, 4, "g", cell = 1)
        `when`(api.lines("s", member, read)).thenReturn(playing).thenAnswer { throw IOException() }
            .thenReturn(waiting, playing, waiting)
        `when`(api.lines("s", member, move)).thenAnswer { throw IOException() }
        val controller = controller()
        controller.start("s")
        runCurrent()
        assertEquals(playing, state.book)
        repeat(2) { controller.dispatch(LineIntent.Send(playing, move)) }
        runCurrent()
        assertNull(state.book)
        assertTrue(state.review)
        online.value = false
        runCurrent()
        online.value = true
        runCurrent()
        assertEquals(waiting, state.book)
        assertTrue(state.pending)
        assertFalse(state.review)
        controller.dispatch(LineIntent.Send(playing, move))
        controller.dispatch(LineIntent.Send(waiting, move.copy(revision = 5)))
        events.emit(Envelope("lines.changed", couple_id = "pair"))
        runCurrent()
        assertNull(state.book)
        controller.dispatch(LineIntent.Refresh)
        runCurrent()
        assertEquals(waiting, state.book)
        verify(api, times(1)).lines("s", member, move)
        members.value = member.copy(uid = "other")
        runCurrent()
        assertEquals(LineState(), state)
    }

    /** 短暂 HTTP 故障没有伴随断线事件时，实时局在前台仍可恢复。 */
    @Test fun liveRecoveryAfterTransientRead(): Unit = runTest {
        `when`(api.lines("s", member, read)).thenReturn(playing).thenAnswer { throw IOException() }.thenReturn(waiting)
        val controller = controller()
        controller.start("s")
        runCurrent()
        advanceTimeBy(10001)
        assertNull(state.book)
        assertTrue(state.failed)
        advanceTimeBy(10001)
        assertEquals(waiting, state.book)
        assertTrue(state.pending)
        controller.stop()
        advanceTimeBy(10001)
        verify(api, times(3)).lines("s", member, read)
    }

    /** 未收到事件时，前台实时对局也能补读并恢复申请；旧服禁用联机。 */
    @Test fun liveCatchupAndOldServer(): Unit = runTest {
        `when`(api.lines("s", member, read)).thenReturn(playing, waiting)
        `when`(api.lines("old", member, read)).thenAnswer { throw RequestFailure(404, "旧服") }
        val controller = controller()
        controller.start("s")
        runCurrent()
        advanceTimeBy(10001)
        assertEquals(waiting, state.book)
        controller.stop()
        assertEquals(LineState(), state)
        controller.start("old")
        runCurrent()
        assertNull(state.book)
        assertFalse(state.pending)
        controller.stop()
    }
}
