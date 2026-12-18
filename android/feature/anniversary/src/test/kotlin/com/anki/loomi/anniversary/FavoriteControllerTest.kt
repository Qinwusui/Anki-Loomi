package com.anki.loomi.anniversary

import com.anki.loomi.model.*
import com.anki.loomi.sync.FavoriteChange
import com.anki.loomi.sync.Sync
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test
import org.mockito.Mockito.*

/** 受控调度器验证生命周期、重复点击和失败后可重试。 */
@OptIn(ExperimentalCoroutinesApi::class)
class FavoriteControllerTest {
    @Test fun confirmsOnlyOnceAndStopsAcrossLogins(): Unit = runTest {
        val me = Membership("a", Couple("pair", status = "active"))
        val member = MutableStateFlow(me)
        val sync = mock(Sync::class.java)
        val row = Favorite("sample", "湖边")
        val slot = TravelStop("spot", row.title, TravelKind.Sight, 100, 200, "UTC")
        val save = FavoriteChange.Trip(row, slot, false)
        val action = FavoriteIntent.Apply(save)
        var state = FavoriteState()
        var trips = 0
        val notices = mutableListOf<String>()
        `when`(sync.member).thenReturn(member)
        `when`(sync.editFavorites(me.key, "sid", FavoriteChange.Load)).thenReturn(listOf(row))
        `when`(sync.editFavorites(me.key, "sid", save)).thenThrow(IllegalArgumentException())
            .thenReturn(listOf(row.copy(trip = slot.id)))
        val control = FavoriteController(sync, StandardTestDispatcher(testScheduler), { state }, { state = it },
            { trips++ }, { fail() }, { notices.add(it) }, { work -> backgroundScope.launch { work() } })
        control.start("sid")
        runCurrent()
        assertTrue(state.ready)
        control.dispatch(action)
        control.dispatch(action)
        runCurrent()
        assertTrue(state.problem.isNotBlank())
        assertEquals(0, trips)
        control.dispatch(action)
        control.dispatch(action)
        runCurrent()
        assertEquals(1, trips)
        assertEquals(1, notices.size)
        assertEquals("spot", state.rows.single().trip)
        control.dispatch(action)
        control.stop()
        member.value = me.copy(uid = "b")
        control.start("sid")
        control.dispatch(action)
        runCurrent()
        assertTrue(state.rows.isEmpty())
        assertNull(state.photo)
        verify(sync, times(2)).editFavorites(me.key, "sid", save)
    }
}
