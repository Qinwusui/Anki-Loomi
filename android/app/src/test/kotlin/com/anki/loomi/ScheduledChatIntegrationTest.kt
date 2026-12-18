package com.anki.loomi

import android.app.Application
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.room.Room
import com.anki.loomi.chat.ChatScreen
import com.anki.loomi.chat.Intent
import com.anki.loomi.chat.State
import com.anki.loomi.database.LoomiDatabase
import com.anki.loomi.database.Storage
import com.anki.loomi.designsystem.*
import com.anki.loomi.model.*
import com.anki.loomi.network.Api
import com.anki.loomi.sync.ScheduleAction
import com.anki.loomi.sync.ScheduleView
import com.anki.loomi.sync.Sync
import java.io.File
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.SQLiteMode

/** 只在内存 Room 与模拟身份中验证，不连接真实账号。 */
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w390dp-h844dp")
class ScheduledChatIntegrationTest {
    @get:Rule val ui = createComposeRule()
    private val pair = Couple("pair", status = "active", partnerId = "other")
    private val owner = "me/pair"

    @Test fun independentComposerAndExplicitHandoff(): Unit {
        val events = mutableListOf<Intent>()
        val row = ScheduledChat("key", now() + 3600, "text", "planned")
        ui.setContent {
            FluentGlassTheme {
                CompositionLocalProvider(LocalMember provides Membership("me", pair)) {
                    ChatScreen(State(schedules = ScheduleView(listOf(row), true)), draft = "private") { events.add(it) }
                }
            }
        }
        ui.onNodeWithTag("chat.scheduled").performClick()
        ui.onNodeWithTag("scheduled.save").assertIsNotEnabled()
        ui.onNodeWithTag("scheduled.preview.key").performScrollTo().performClick()
        ui.runOnIdle {
            assertEquals(listOf(Intent.Schedule(ScheduleAction.Refresh)), events.filterIsInstance<Intent.Schedule>())
        }
        ui.onNodeWithTag("scheduled.confirm.key").performScrollTo().performClick()
        ui.runOnIdle { assertTrue(events.contains(Intent.Schedule(ScheduleAction.Delegate(row)))) }
        ui.onNodeWithTag("scheduled.move.key").performScrollTo().performClick()
        ui.onNodeWithTag("scheduled.save").performScrollTo().performClick()
        ui.runOnIdle {
            val move = events.filterIsInstance<Intent.Schedule>().last().action as ScheduleAction.Move
            assertEquals(row.id, move.row.id)
        }
        ui.onNodeWithTag("scheduled.back").performScrollTo().performClick()
        ui.onNodeWithTag("scheduled.cancel.key").performScrollTo().performClick()
        ui.runOnIdle { assertTrue(events.contains(Intent.Schedule(ScheduleAction.Cancel(row)))) }
        ui.onNodeWithTag("scheduled.text").performScrollTo().performTextInput("hello")
        ui.onNodeWithTag("scheduled.save").performScrollTo().performClick()
        ui.runOnIdle {
            val action = events.filterIsInstance<Intent.Schedule>().last().action as ScheduleAction.Create
            assertEquals("hello", action.text)
            assertTrue(action.remote)
            assertTrue(events.none { it is Intent.Send })
        }
    }

    @Test fun restartLostReceiptAndUnpair(): Unit = runTest {
        val app = RuntimeEnvironment.getApplication()
        val db = Room.inMemoryDatabaseBuilder(app, LoomiDatabase::class.java).build()
        val file = File.createTempFile("scheduled", ".bin", app.cacheDir)
        try {
            val api = mock(Api::class.java)
            val storage = mock(Storage::class.java)
            `when`(storage.open()).thenReturn(db)
            `when`(api.sessions).thenReturn(flowOf(Session(User("me", gender = "female"), "sid", "", "", 0)))
            `when`(api.couple()).thenReturn(pair)
            val sync = Sync(api, storage, app, StandardTestDispatcher(testScheduler))
            val dao = db.archive()
            file.writeBytes(ByteArray(400_000) { 42 })
            val part = PreparedMedia("", name = "a", mime = "audio/mp4", kind = "file", sizeBytes = file.length())
            val voice = ScheduledChat(messageKey(), now() + 600, "voice", "clip", prepared = part)
            val handoff = ScheduledChat(messageKey(), now() - 10, "text", "secret", delegating = true)
            val late = ScheduledChat(messageKey(), now() - 1801, "text", "late")
            val due = ScheduledChat(messageKey(), now() - 1, "text", "send")
            dao.saveScheduled(owner, voice, file)
            dao.saveScheduled(owner, handoff, null)
            dao.saveScheduled(owner, late, null)
            dao.saveScheduled(owner, due, null)
            dao.saveScheduled("other/pair", voice, file)
            val reply = Message("msg", "pair", "me", due.id, 1, "text", due.body)
            `when`(api.scheduledSend("sid", "pair", Outgoing(due.id, due.kind, due.body))).thenReturn(reply)
            sync.scheduled.deliverDue()
            sync.scheduled.deliverDue()
            assertEquals(3, dao.scheduledRows(owner).size)
            assertEquals(1, db.timeline().findByToken(owner, due.id).size)
            val refresh = ScheduleAction.Refresh
            try { sync.scheduled.update(owner, "wrong", refresh); fail() } catch (_: IllegalStateException) {}
            `when`(api.schedules("sid")).thenAnswer { throw RequestFailure(404, "旧服务") }
                .thenReturn(ScheduledBook("pair", listOf(handoff.copy(revision = 1, delegating = false))))
            val legacy = sync.scheduled.update(owner, "sid", refresh)
            assertFalse(legacy.supported)
            assertEquals(3, legacy.rows.size)
            assertTrue(legacy.rows.single { it.id == handoff.id }.delegating)
            val view = sync.scheduled.update(owner, "sid", refresh)
            assertEquals(1L, view.rows.single { it.id == handoff.id }.revision)
            assertEquals(2, dao.scheduledRows(owner).size)
            val key = "scheduled-part/${voice.id}/2"
            assertNotNull(dao.read(owner, key))
            try {
                sync.scheduled.update(owner, "sid", ScheduleAction.Cancel(voice.copy(due = voice.due + 1)))
                fail("stale cancellation")
            } catch (_: IllegalStateException) {}
            assertNotNull(dao.read(owner, key))
            sync.scheduled.update(owner, "sid", ScheduleAction.Cancel(voice))
            assertNull(dao.read(owner, key))
            dao.saveScheduled(owner, voice, file)
            `when`(api.couple()).thenReturn(pair.copy(id = "new"))
            sync.refresh()
            assertNull(dao.read(owner, key))
            assertTrue(dao.scheduledRows(owner).isEmpty())
            assertNotNull(dao.read("other/pair", key))
        } finally {
            file.delete()
            db.close()
        }
    }
}
