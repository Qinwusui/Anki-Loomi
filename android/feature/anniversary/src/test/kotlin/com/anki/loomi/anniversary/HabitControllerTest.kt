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

/** 断开和冲突不会重发投入或把个人计划发布出去。 */
@OptIn(ExperimentalCoroutinesApi::class)
class HabitControllerTest {
    /** 旧服务与错误配对均隐藏邀请及积分。投入失败不会重试。 */
    @Test fun legacyFallbackAndConflict(): Unit = runTest {
        val me = Membership("me", Couple("pair", status = "active", partnerId = "other"))
        val api = mock(Api::class.java)
        val sync = mock(Sync::class.java)
        val online = MutableStateFlow(true)
        val local = Habit("local", "me", HabitRule("晨读", "UTC"), "2026-12-25")
        val offer = local.copy(id = "inv", owner = "other", revision = 1, start = "")
        val book = HabitBook("pair", 1, listOf(offer), 8, 0, 8, 0)
        val cmd = HabitChange("pair", "op", 1, HabitAction.Give, amount = 5)
        `when`(sync.member).thenReturn(MutableStateFlow(me))
        `when`(sync.editHabits(eq(me.key) ?: "", eq("sid") ?: "", edit())).thenReturn(listOf(local))
        `when`(api.events).thenReturn(MutableSharedFlow<Envelope>())
        `when`(api.cardOnline).thenReturn(online)
        `when`(api.habits("sid")).thenAnswer { throw RequestFailure(404, "") }
            .thenReturn(book, book.copy(revision = 2, available = 4), book.copy(couple = "stale"))
        `when`(api.changeHabit(cmd, "sid")).thenAnswer { throw RequestFailure(409, "") }
        var state = HabitState()
        val controller = HabitController(api, sync, { state }, { state = state.it() }, { fail("false success") },
            { backgroundScope.launch(block = it) })
        controller.start("sid")
        runCurrent()
        assertNull(state.book)
        assertTrue(state.problem.isEmpty())
        assertEquals(listOf(local), state.local)
        val give = HabitIntent.Give("op", 1, 5)
        controller.dispatch(give)
        controller.dispatch(HabitIntent.Refresh)
        runCurrent()
        assertEquals(listOf(offer), state.inbox("me"))
        controller.dispatch(give)
        runCurrent()
        assertEquals(4L, state.book!!.available)
        assertTrue(state.problem.isNotEmpty())
        controller.dispatch(give)
        runCurrent()
        verify(api, times(1)).changeHabit(cmd, "sid")
        online.value = false
        runCurrent()
        assertNull(state.book)
        online.value = true
        runCurrent()
        assertNull(state.book)
        controller.stop()
        assertTrue(state.local.isEmpty())
    }

    private fun edit(): (List<Habit>) -> List<Habit> = any<(List<Habit>) -> List<Habit>>() ?: { it }
}
