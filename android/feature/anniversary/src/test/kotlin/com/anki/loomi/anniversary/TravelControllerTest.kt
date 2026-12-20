package com.anki.loomi.anniversary

import com.anki.loomi.model.*
import com.anki.loomi.database.ArchiveDao
import com.anki.loomi.network.Api
import com.anki.loomi.network.DriveService
import com.anki.loomi.network.Envelope
import com.anki.loomi.sync.Sync
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test
import org.mockito.Mockito.*

/** 事件驱动预览失效、换号以及估时失败后的手动保存。 */
@OptIn(ExperimentalCoroutinesApi::class)
class TravelControllerTest {
    private val first = TravelStop("a", "车站", TravelKind.Transport, 3600, 7200, "UTC", TravelPoint(100.0,20.0))
    private val second = first.copy(id = "b", title = "公园", start = 7500, end = 9000, point = TravelPoint(120.0,30.0))
    private val me = Membership("me", Couple("pair", status = "active"))
    private val member = MutableStateFlow(me)
    private val online = MutableStateFlow(true)
    private val events = MutableSharedFlow<Envelope>()
    private val api = mock(Api::class.java)
    private val sync = mock(Sync::class.java)
    private var rows = listOf(first, second)
    private var state = TravelState()
    private var queue: CompletableDeferred<Unit>? = null
    private val notices = mutableListOf<String>()

    private suspend fun TestScope.start(): TravelController {
        `when`(sync.member).thenReturn(member)
        `when`(api.cardOnline).thenReturn(online)
        `when`(api.sessions).thenReturn(flowOf(Session(User("me"), "sid", "", "", 0)))
        `when`(api.events).thenReturn(events)
        `when`(sync.editTravel(eq(me.key) ?: "", eq("sid") ?: "", any<(List<TravelStop>) -> List<TravelStop>>() ?: { it }))
            .thenAnswer { call ->
                val edit = call.getArgument<(List<TravelStop>) -> List<TravelStop>>(2)
                rows = edit(rows)
                rows
            }
        val control = TravelController(api, sync, StandardTestDispatcher(testScheduler), { state }, { state = state.it() },
            { notices.add(it) }, { work -> backgroundScope.launch { queue?.await(); work() } })
        control.start("sid")
        runCurrent()
        assertTrue(state.ready)
        return control
    }

    @Test fun failureAllowsManualConflictAndNoReplay(): Unit = runTest {
        val a = requireNotNull(first.point)
        val b = requireNotNull(second.point)
        `when`(api.driveMinutes(a, b, DriveService.configured)).thenReturn(null)
        val control = start()
        control.dispatch(TravelIntent.Estimate(second, first))
        control.dispatch(TravelIntent.Estimate(first, second))
        control.dispatch(TravelIntent.Estimate(first, second))
        runCurrent()
        assertTrue(state.error.isNotBlank())
        control.dispatch(TravelIntent.Ride(first, second, 8))
        runCurrent()
        assertEquals(setOf("a","b"), state.clashes)
        assertEquals(1, notices.size)
        control.stop()
        control.start("sid")
        runCurrent()
        val calls = if (DriveService.configured == DriveService.Offline) 0 else 1
        verify(api, times(calls)).driveMinutes(a, b, DriveService.Osrm)
        verify(api, never()).driveMinutes(a, b, DriveService.Offline)
        control.stop()
    }

    @Test fun deletedAlbumRevokesPreviewAndDropsOnlyItsId(): Unit = runTest {
        val album = PlazaAlbum("photo", "pair", "私人相册名")
        `when`(api.travelAlbums("sid")).thenReturn(listOf(album), listOf(album), emptyList())
        val control = start()
        val browse = TravelIntent.Browse(first, TravelSource.Album, null)
        control.dispatch(browse)
        runCurrent()
        val stale = TravelIntent.Link(first, state.choices.single())
        events.emit(Envelope("plaza.event"))
        runCurrent()
        control.dispatch(stale)
        runCurrent()
        assertTrue(rows.first().links.isEmpty())
        assertTrue(state.choices.isEmpty())
        control.dispatch(browse)
        runCurrent()
        control.dispatch(TravelIntent.Link(first, state.choices.single()))
        runCurrent()
        assertEquals("photo", rows.first().links.single().id)
        assertFalse(codec.encodeToString(rows).contains("私人相册名"))
        control.dispatch(browse.copy(row = rows.first()))
        runCurrent()
        assertTrue(rows.first().links.isEmpty())
        control.stop()
    }

    @Test fun billsBelongToThisPairAndPreviewsEndWithConnection(): Unit = runTest {
        val account = Account("a", "pair", "other", "personal", "个人", currency = "CNY")
        val bill = Transaction("tx", "pair", "a", amountCents = 200, note = "不复制")
        `when`(api.travelAccounts("sid")).thenReturn(listOf(account))
        `when`(api.travelBills("sid")).thenReturn(listOf(bill.copy(coupleId = "new")), listOf(bill))
        val control = start()
        val browse = TravelIntent.Browse(first, TravelSource.Bill, null)
        control.dispatch(browse)
        runCurrent()
        assertTrue(state.choices.isEmpty())
        control.dispatch(browse)
        runCurrent()
        assertEquals("tx", state.choices.single().ref.id)
        assertFalse("不复制" in state.choices.single().label)
        online.value = false
        runCurrent()
        assertTrue(state.choices.isEmpty())
        member.value = me.copy(pair = me.pair.copy(id = "new"))
        runCurrent()
        assertTrue(state.rows.isEmpty())
        assertFalse(state.ready)
        control.dispatch(TravelIntent.Delete(first))
        runCurrent()
        assertEquals(2, rows.size)
    }

    /** 已确认但等待存储锁时，撤权或断线必须取消待写关联。 */
    @Test fun eventAndDisconnectCancelQueuedLink(): Unit = runTest {
        val album = PlazaAlbum("id", "pair", "名称")
        `when`(api.travelAlbums("sid")).thenReturn(listOf(album))
        val control = start()
        for (disconnect in listOf(false, true)) {
            control.dispatch(TravelIntent.Browse(first, TravelSource.Album, null))
            runCurrent()
            val lock = CompletableDeferred<Unit>()
            queue = lock
            control.dispatch(TravelIntent.Link(first, state.choices.single()))
            runCurrent()
            if (disconnect) online.value = false else events.emit(Envelope("plaza.event"))
            runCurrent()
            lock.complete(Unit)
            runCurrent()
            assertTrue(rows.first().links.isEmpty())
            assertTrue(state.choices.isEmpty())
            assertFalse(state.busy)
            assertTrue(notices.isEmpty())
        }
        control.stop()
    }

    /** 全配对来源更新清理其他站，预算预览仅作用于当前站的发薪期。 */
    @Test fun fullListsPruneAllStopsWithoutTouchingOtherPeriods(): Unit = runTest {
        val album = TravelRef(TravelSource.Album, "gone")
        val bill = TravelRef(TravelSource.Bill, "deleted")
        val budget = TravelRef(TravelSource.Budget, "other-month")
        rows = listOf(first, second.copy(links = setOf(album, bill, budget)))
        `when`(api.travelAlbums("sid")).thenReturn(emptyList())
        `when`(api.travelAccounts("sid")).thenReturn(emptyList())
        `when`(api.travelBills("sid")).thenReturn(emptyList())
        val archive = mock(ArchiveDao::class.java)
        `when`(sync.archive()).thenReturn(archive)
        val control = start()
        control.dispatch(TravelIntent.Browse(first, TravelSource.Budget) { _, _ -> emptyList() })
        runCurrent()
        assertTrue(state.error.isEmpty())
        assertEquals(setOf(album, bill, budget), rows.last().links)
        control.dispatch(TravelIntent.Browse(first, TravelSource.Album, null))
        runCurrent()
        assertEquals(setOf(bill, budget), rows.last().links)
        control.dispatch(TravelIntent.Browse(first, TravelSource.Bill, null))
        runCurrent()
        assertEquals(setOf(budget), rows.last().links)
        control.stop()
    }

    @Test fun editKeepsReferencesExceptExpiredPeriodAndDropsMovedRide(): Unit {
        val budget = TravelRef(TravelSource.Budget, "true/CNY/2026-01-01")
        val bill = TravelRef(TravelSource.Bill, "tx")
        val row = first.copy(links = setOf(budget, bill))
        val b = second.copy(ride = TravelRide(first.id, 5))
        val changed = travelChange(listOf(row, b), TravelIntent.Save(row, row.draft().copy(point = "90,10")))
        assertNull(changed.last().ride)
        val old = changed.first()
        val next = travelChange(changed, TravelIntent.Save(old, old.draft().copy(date = "2026-05-01")))
        assertEquals(setOf(bill), next.last().links)
        assertThrows(IllegalArgumentException::class.java) { travelChange(next, TravelIntent.Delete(old)) }
        val clear = travelChange(next, TravelIntent.Unlink(next.last(), bill))
        assertTrue(clear.last().links.isEmpty())
    }

    @Test fun lateTravelPreviewCannotExposeLockedLabels() {
        val open = LockSession(LockOptions(ledger = true, album = true)).grant(LockArea.Album, 0)
        for (source in TravelSource.entries) {
            val row = TravelChoice(TravelRef(source, "id"), "私人摘要")
            val state = TravelState(preview = "a", source = source, choices = listOf(row))
            assertEquals(source == TravelSource.Album, state.visibleFor(open).choices.isNotEmpty())
            assertTrue(state.visibleFor(open.invalidate()).choices.isEmpty())
        }
    }
}
