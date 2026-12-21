package com.anki.loomi

import android.app.Application
import androidx.room.Room
import com.anki.loomi.database.LoomiDatabase
import com.anki.loomi.database.Storage
import com.anki.loomi.model.*
import com.anki.loomi.network.Api
import com.anki.loomi.sync.Sync
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.mockito.Mockito.verify
import org.mockito.Mockito.never
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Real Room + controller. A lost connection clears projections and late taps cannot send across sessions. */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class DeskDeliveryTest {
    /** Use the real refresh stream, session checks and database with an in-memory launcher. */
    @Test fun widgetRedactsBeforeReloadAndOnLogout(): Unit = runTest {
        val app: Application = RuntimeEnvironment.getApplication()
        val db = Room.inMemoryDatabaseBuilder(app, LoomiDatabase::class.java).build()
        try {
            val api = mock(Api::class.java)
            val storage = mock(Storage::class.java)
            val login = MutableStateFlow<Session?>(Session(User("me", gender = "female"), "s", "", "", 0))
            val online = MutableStateFlow(true)
            val pair = Couple("pair", status = "active", partnerId = "other")
            val rotate = DeskRequest("pair", DeskOp.Rotate)
            val row = DeskNote("received", 4, "other", true, 42, "private")
            `when`(api.sessions).thenReturn(login)
            `when`(api.cardOnline).thenReturn(online)
            `when`(storage.open()).thenReturn(db)
            `when`(api.couple()).thenReturn(pair)
            `when`(api.desk("s", rotate)).thenReturn(DeskPage("pair", listOf(row), false))
            val sync = Sync(api, storage, app, StandardTestDispatcher(testScheduler))
            val member = sync.refresh()
            val frames = mutableListOf<DeskFrame>()
            val widgets = DeskWidgets(sync, api, { true }) { frames.add(it) }
            val observation = backgroundScope.launch { widgets.run() }
            widgets.frame.first { it.label.contains("隐藏") }
            assertTrue(frames.all { it.note == null })
            sync.deskLocal(member, "s") { it.copy(settings = DeskSettings(reveal = true)) }
            widgets.frame.first { it.note == row }
            DeviceLock.install(app, backgroundScope)
            DeviceLock.configure(LockOptions(app = true))
            DeviceLock.leave()
            widgets.frame.first { it.note == null && it.target.isEmpty() }
            sync.deskChanged()
            testScheduler.runCurrent()
            assertNull(widgets.frame.value.note)
            DeviceLock.grant(LockArea.App, DeviceLock.state.value.epoch)
            widgets.frame.first { it.note == row }
            val previous = frames.size
            sync.deskChanged()
            widgets.frame.first { it.note == null }
            widgets.frame.first { it.note == row }
            assertNull(frames[previous].note)
            online.value = false
            widgets.frame.first { it.label.contains("离线") }
            assertNull(widgets.frame.value.note)
            online.value = true
            widgets.frame.first { it.note == row }
            sync.deskLocal(member, "s") {
                it.copy(settings = DeskSettings(reveal = true, hours = MarkerSettings(enabled = false)))
            }
            widgets.frame.first { it.label.contains("关闭") }
            assertTrue(widgets.frame.value.target.isEmpty())
            sync.deskLocal(member, "s") { it.copy(settings = DeskSettings(reveal = true)) }
            widgets.frame.first { it.note == row }
            login.value = null
            widgets.frame.first { it.target.isEmpty() }
            assertNull(widgets.frame.value.note)
            observation.cancelAndJoin()
        } finally { db.close() }
    }

    @Test fun offlineSaveRecoveryAndStaleNudge(): Unit = runTest {
        val app: Application = RuntimeEnvironment.getApplication()
        val db = Room.inMemoryDatabaseBuilder(app, LoomiDatabase::class.java).build()
        try {
            val api = mock(Api::class.java)
            val storage = mock(Storage::class.java)
            val login = MutableStateFlow(Session(User("me", gender = "female"), "s", "", "", 0))
            val online = MutableStateFlow(false)
            val pair = Couple("pair", status = "active", partnerId = "other")
            val history = DeskRequest("pair", DeskOp.List)
            val empty = DeskPage("pair", emptyList(), false)
            val row = DeskNote("received", 4, "other", true, 42, "private")
            `when`(api.sessions).thenReturn(login)
            `when`(api.cardOnline).thenReturn(online)
            `when`(storage.open()).thenReturn(db)
            `when`(api.couple()).thenReturn(pair)
            `when`(api.desk("s", history)).thenReturn(empty.copy(rows = listOf(row)), empty)
            val sync = Sync(api, storage, app, StandardTestDispatcher(testScheduler))
            val member = sync.refresh()
            val target = deskTarget(member, "s")
            val intent = deskIntent(app, target, DeskMode.Nudge)
            assertEquals(DeskLaunch(target, DeskMode.Nudge), intent.deskLaunch())
            assertEquals(setOf(DESK_TARGET), intent.extras?.keySet())
            val desk = DeskController(backgroundScope, sync, api, member, "s", null) { "pin" }
            val observation = backgroundScope.launch { desk.observe() }
            desk.state.first { it.ready }
            desk.accept(DeskAction.Edit(DeskDraft(text = "draft")))
            desk.accept(DeskAction.Save)
            desk.state.first { !it.busy }
            val draft = sync.deskLocal(member, "s").draft
            assertEquals("draft", draft.text)
            val send = DeskRequest("pair", DeskOp.Send, draft.id, text = draft.text)
            desk.accept(DeskAction.Send)
            desk.state.first { !it.busy }
            verify(api, never()).desk("s", send)
            assertEquals(draft, desk.state.value.draft)
            online.value = true
            desk.state.first { it.rows.isNotEmpty() }
            sync.deskChanged()
            desk.state.first { it.rows.isEmpty() }
            `when`(api.desk("s", send)).thenAnswer { throw RequestFailure(404, "old") }.thenReturn(empty)
            desk.accept(DeskAction.Send)
            desk.state.first { !it.busy }
            assertEquals(draft, desk.state.value.draft)
            desk.accept(DeskAction.Send)
            desk.state.first { !it.busy }
            assertEquals(DeskDraft(), sync.deskLocal(member, "s").draft)
            desk.accept(DeskAction.Mode(DeskMode.Nudge))
            login.value = login.value.copy(sessionId = "other")
            desk.accept(DeskAction.Send)
            desk.state.first { !it.busy }
            verify(api, never()).desk("s", DeskRequest("pair", DeskOp.Nudge))
            observation.cancelAndJoin()
        } finally { db.close() }
    }
}
