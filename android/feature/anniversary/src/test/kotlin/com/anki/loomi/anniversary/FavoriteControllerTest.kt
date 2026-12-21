package com.anki.loomi.anniversary

import com.anki.loomi.model.*
import com.anki.loomi.sync.FavoriteChange
import com.anki.loomi.sync.favoritePhotoId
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
    /** 离开失败条目须清除其错误，不能污染列表、待处理或下一张图。 */
    @Test fun departingFailedPhotoClearsOnlyItsError(): Unit = runTest {
        val me = Membership("a", Couple("pair", status = "active"))
        val sync = mock(Sync::class.java)
        val first = Favorite("a", "湖边", photo = "A")
        val second = Favorite("b", "山谷", photo = favoritePhotoId("AA=="))
        var state = FavoriteState()
        `when`(sync.member).thenReturn(MutableStateFlow(me))
        `when`(sync.editFavorites(me.key, "sid", FavoriteChange.Load)).thenReturn(listOf(first, second))
        `when`(sync.favoritePhoto(me.key, "sid", first)).thenThrow(IllegalArgumentException())
        `when`(sync.favoritePhoto(me.key, "sid", second)).thenReturn("AA==")
        val control = FavoriteController(sync, StandardTestDispatcher(testScheduler), { state }, { state = it },
            { fail() }, { fail() }, {}, { work -> backgroundScope.launch { work() } })
        control.start("sid")
        runCurrent()
        control.dispatch(FavoriteIntent.Read(first))
        runCurrent()
        assertTrue(state.problem.isNotEmpty())
        assertEquals(first.id, state.failedPhotoFor)
        control.dispatch(FavoriteIntent.ClearPhoto)
        assertNull(state.failedPhotoFor)
        assertEquals("", state.problem)
        control.dispatch(FavoriteIntent.Read(second))
        runCurrent()
        assertEquals(second.photo, state.photo?.id)
        verify(sync, times(1)).favoritePhoto(me.key, "sid", first)
        control.stop()
    }

    /** 解绑成功后仍可直接显示同一张缩略图，删除来源后必须清空。 */
    @Test fun detachKeepsMatchingThumbnailOnly(): Unit = runTest {
        val me = Membership("a", Couple("pair", status = "active"))
        val sync = mock(Sync::class.java)
        val encoded = "AA=="
        val row = Favorite("one", "湖边", photo = favoritePhotoId(encoded), trip = "stop")
        val retained = row.copy(trip = null)
        val detach = FavoriteChange.Detach(row, true)
        val delete = FavoriteChange.Delete(retained)
        var state = FavoriteState()
        `when`(sync.member).thenReturn(MutableStateFlow(me))
        `when`(sync.editFavorites(me.key, "sid", FavoriteChange.Load)).thenReturn(listOf(row))
        `when`(sync.editFavorites(me.key, "sid", detach)).thenReturn(listOf(retained))
        `when`(sync.editFavorites(me.key, "sid", delete)).thenReturn(emptyList())
        `when`(sync.favoritePhoto(me.key, "sid", row)).thenReturn(encoded)
        val control = FavoriteController(sync, StandardTestDispatcher(testScheduler), { state }, { state = it },
            { fail() }, { fail() }, {}, { work -> backgroundScope.launch { work() } })
        control.start("sid")
        runCurrent()
        control.dispatch(FavoriteIntent.Read(row))
        runCurrent()
        val before = requireNotNull(state.photo)
        control.dispatch(FavoriteIntent.Apply(detach))
        assertTrue(state.writing)
        runCurrent()
        assertFalse(state.writing)
        assertSame(before, state.photo)
        control.dispatch(FavoriteIntent.Apply(delete))
        runCurrent()
        assertNull(state.photo)
        control.stop()
    }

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
        control.dispatch(FavoriteIntent.ClearPhoto)
        assertTrue(state.problem.isNotBlank())
        assertFalse(state.writing)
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
