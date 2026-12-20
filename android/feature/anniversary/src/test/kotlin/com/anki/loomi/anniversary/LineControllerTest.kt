package com.anki.loomi.anniversary

import com.anki.loomi.model.*
import com.anki.loomi.network.Api
import com.anki.loomi.network.Envelope
import com.anki.loomi.sync.Sync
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
