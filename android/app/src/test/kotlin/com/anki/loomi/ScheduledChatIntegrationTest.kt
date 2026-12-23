package com.anki.loomi

import android.app.Application
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.room.Room
import androidx.work.Configuration
import androidx.work.WorkManager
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
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Answers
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
        ui.onNodeWithTag("chat.scheduled").assertDoesNotExist()
        ui.onNodeWithTag("chat.more").performClick()
        ui.onNodeWithTag("chat.scheduled").performClick()
        ui.onNodeWithTag("scheduled.save").assertIsNotEnabled()
        ui.onNodeWithTag("scheduled.preview.key").performScrollTo().performClick()
        ui.runOnIdle {
            assertEquals(listOf(Intent.Schedule(ScheduleAction.Refresh)), events.filterIsInstance<Intent.Schedule>())
        }
        ui.onNodeWithTag("scheduled.confirm.key").performScrollTo().performClick()
        ui.runOnIdle { assertTrue(events.contains(Intent.Schedule(ScheduleAction.Delegate(row)))) }
        ui.onNodeWithTag("scheduled.menu.key").performScrollTo().performClick()
        ui.onNodeWithTag("scheduled.move.key").performClick()
        ui.onNodeWithTag("scheduled.save").performScrollTo().performClick()
        ui.runOnIdle {
            val move = events.filterIsInstance<Intent.Schedule>().last().action as ScheduleAction.Move
            assertEquals(row.id, move.row.id)
        }
        ui.onNodeWithTag("sheet.back").performScrollTo().performClick()
        ui.onNodeWithTag("scheduled.menu.key").performScrollTo().performClick()
        ui.onNodeWithTag("scheduled.cancel.key").performClick()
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

    /** 同名录音需能在移交前区分，未经成功读取不得确认上传。 */
    @Test fun voicePreviewBoundToSelectedRow(): Unit {
        val events = mutableListOf<Intent>()
        val part = PreparedMedia("", name = "clip.m4a", mime = "audio/mp4", kind = "file", sizeBytes = 400)
        val row = ScheduledChat("record", now()+600, "voice", "同名.m4a", prepared = part)
        val other = row.copy(id = "other")
        ui.setContent {
            FluentGlassTheme {
                CompositionLocalProvider(LocalMember provides Membership("me", pair)) {
                    ChatScreen(State(schedules = ScheduleView(listOf(row, other), true))) { events.add(it) }
                }
            }
        }
        ui.onNodeWithTag("chat.scheduled").assertDoesNotExist()
        ui.onNodeWithTag("chat.more").performClick()
        ui.onNodeWithTag("chat.scheduled").performClick()
        ui.onNodeWithTag("scheduled.preview.other").performScrollTo().performClick()
        ui.onNodeWithTag("scheduled.info.other").assertTextContains("400 字节", substring = true)
        ui.onNodeWithTag("scheduled.confirm.other").assertIsNotEnabled()
        ui.runOnIdle { assertEquals(Intent.SchedulePreview(other), events.filterIsInstance<Intent.SchedulePreview>().last()) }
        ui.onNodeWithTag("sheet.back").performScrollTo().performClick()
        ui.runOnIdle { assertEquals(Intent.SchedulePreview(null), events.filterIsInstance<Intent.SchedulePreview>().last()) }
    }

    /** 私密语音分片上传后掉线，取消必须同时清理服务端，不能留下普通共享媒体。 */
    @Test fun offlineAfterVoiceUploadCanCancelPrivatePart(): Unit = runTest {
        val app = RuntimeEnvironment.getApplication()
        val db = Room.inMemoryDatabaseBuilder(app, LoomiDatabase::class.java).build()
        val file = File.createTempFile("clip", ".m4a", app.cacheDir)
        try {
            file.writeBytes(ByteArray(300) { 42 })
            val dao = db.archive()
            val part = PreparedMedia("", name = "clip.m4a", mime = "audio/mp4", kind = "file", sizeBytes = file.length())
            val row = ScheduledChat(messageKey(), now()-10, "voice", part.name, prepared = part)
            dao.saveScheduled(owner, row, file)
            var checks = 0
            var uploaded = false
            var cancelled = false
            val api = mock(Api::class.java) { invocation ->
                when (invocation.method.name) {
                    "getSessions" -> flowOf(Session(User("me", gender = "female"), "sid", "", "", 0))
                    "couple" -> {
                        if (++checks == 2) throw RequestFailure(503, "offline")
                        pair
                    }
                    "uploadAttachment" -> {
                        val upload = invocation.arguments[0] as PreparedMedia
                        assertEquals("file", upload.kind)
                        assertEquals("audio/mp4", upload.mime)
                        assertEquals(row.id, invocation.arguments[2])
                        uploaded = true
                        ChatAttachment("mid", kind = "file", mime = upload.mime, name = upload.name, sizeBytes = upload.sizeBytes)
                    }
                    "cancelAttachments" -> {
                        assertEquals(row.id, invocation.arguments[1])
                        cancelled = true
                        Unit
                    }
                    "scheduledHistory" -> emptyList<Message>()
                    "upload", "sendAttachments", "scheduledSend" -> fail("early publication")
                    else -> Answers.RETURNS_DEFAULTS.answer(invocation)
                }
            }
            val storage = mock(Storage::class.java)
            `when`(storage.open()).thenReturn(db)
            val sync = Sync(api, storage, app, StandardTestDispatcher(testScheduler))
            try { sync.scheduled.deliverDue(); fail() } catch (_: IllegalStateException) {}
            val saved = codec.decodeFromString<ScheduledChat>(dao.scheduledRows(owner).single())
            assertTrue(uploaded)
            assertFalse(saved.awaitingReceipt)
            sync.scheduled.update(owner, "sid", ScheduleAction.Cancel(saved))
            assertTrue(cancelled)
            assertNull(dao.read(owner, "scheduled-part/${row.id}/0"))
        } finally {
            file.delete()
            db.close()
        }
    }

    /** 进程在最终请求前中断。只有服务器封闭旧分片后，才允许换键保留内容重排。 */
    @Test fun interruptedAttachmentClosesOldKeyBeforeMove(): Unit = runTest {
        val app = RuntimeEnvironment.getApplication()
        // Robolectric 的空 Application 未加载 AndroidX Startup；只注册本轮未来任务。
        WorkManager.initialize(app, Configuration.Builder().build())
        val db = Room.inMemoryDatabaseBuilder(app, LoomiDatabase::class.java).build()
        val file = File.createTempFile("clip", ".m4a", app.cacheDir)
        try {
            val api = mock(Api::class.java)
            val storage = mock(Storage::class.java)
            `when`(storage.open()).thenReturn(db)
            `when`(api.sessions).thenReturn(flowOf(Session(User("me", gender = "female"), "sid", "", "", 0)))
            `when`(api.couple()).thenReturn(pair)
            `when`(api.scheduledHistory("sid", 0)).thenReturn(emptyList())
            `when`(api.schedules("sid")).thenAnswer { throw RequestFailure(404, "旧服务") }
            val sync = Sync(api, storage, app, StandardTestDispatcher(testScheduler))
            sync.refresh()
            val dao = db.archive()
            file.writeBytes(ByteArray(410000) { 12 })
            val meta = PreparedMedia("", name = "clip.m4a", kind = "file", mime = "audio/mp4", sizeBytes = file.length())
            val row = ScheduledChat(messageKey(), now()-1, "voice", "clip", media = "mid", attempted = true, prepared = meta)
            dao.saveScheduled(owner, row, file)
            `when`(api.cancelAttachments("pair", row.id, "sid"))
                .thenAnswer { throw RequestFailure(409, "已提交") }.thenReturn(Unit)
            val move = ScheduleAction.Move(row, now()+3600)
            val conflict = sync.scheduled.update(owner, "sid", move)
            assertEquals(row, conflict.rows.single())
            val chunk = dao.read(owner, "scheduled-part/${row.id}/2")
            assertNotNull(chunk)
            val moved = sync.scheduled.update(owner, "sid", move).rows.single()
            assertNotEquals(row.id, moved.id)
            assertEquals(row.body, moved.body)
            assertEquals(meta, moved.prepared)
            assertEquals(move.due, moved.due)
            assertEquals("", moved.media)
            assertFalse(moved.attempted || moved.awaitingReceipt)
            assertNull(dao.read(owner, "scheduled-part/${row.id}/2"))
            assertEquals(chunk, dao.read(owner, "scheduled-part/${moved.id}/2"))
            val pending = moved.copy(attempted = true, awaitingReceipt = true)
            dao.saveScheduled(owner, pending, null)
            assertTrue(sync.scheduled.update(owner, "sid", ScheduleAction.Cancel(pending)).rows.isEmpty())
            assertNull(dao.read(owner, "scheduled-part/${moved.id}/2"))
        } finally {
            file.delete()
            db.close()
        }
    }

    /** 旧服务无法封闭文字编号，需明确提示风险并由本人选择。 */
    @Test fun pendingTextRequiresAnExplicitChoice(): Unit {
        val events = mutableListOf<Intent>()
        val row = ScheduledChat("txt", now()-5, "text", "消息", attempted = true)
        ui.setContent {
            FluentGlassTheme {
                CompositionLocalProvider(LocalMember provides Membership("me", pair)) {
                    ChatScreen(State(schedules = ScheduleView(listOf(row), false))) { events.add(it) }
                }
            }
        }
        ui.onNodeWithTag("chat.scheduled").assertDoesNotExist()
        ui.onNodeWithTag("chat.more").performClick()
        ui.onNodeWithTag("chat.scheduled").performClick()
        ui.onNodeWithTag("scheduled.resolve.txt").performScrollTo().performClick()
        ui.onNodeWithTag("scheduled.cancel.txt").assertDoesNotExist()
        ui.runOnIdle {
            assertEquals(listOf(Intent.Schedule(ScheduleAction.Refresh)), events.filterIsInstance<Intent.Schedule>())
        }
        ui.onNodeWithTag("scheduled.retry.txt").performScrollTo().performClick()
        ui.runOnIdle {
            assertEquals(Intent.Schedule(ScheduleAction.RetryText(row)), events.filterIsInstance<Intent.Schedule>().last())
        }
        ui.onNodeWithTag("scheduled.resolve.menu.txt").performScrollTo().performClick()
        ui.onNodeWithTag("scheduled.discard.txt").performClick()
        ui.runOnIdle {
            assertEquals(Intent.Schedule(ScheduleAction.DiscardText(row)), events.filterIsInstance<Intent.Schedule>().last())
        }
    }

    /** 放弃记录不外发。手工重试沿用原编号。支持服务端取消时先确认封闭。 */
    @Test fun pendingTextUsesSameKeyOrDiscardsOnlyLocalRecord(): Unit = runTest {
        val app = RuntimeEnvironment.getApplication()
        val db = Room.inMemoryDatabaseBuilder(app, LoomiDatabase::class.java).build()
        try {
            val api = mock(Api::class.java)
            val storage = mock(Storage::class.java)
            `when`(storage.open()).thenReturn(db)
            `when`(api.sessions).thenReturn(flowOf(Session(User("me", gender = "female"), "sid", "", "", 0)))
            `when`(api.couple()).thenReturn(pair)
            `when`(api.scheduledHistory("sid", 0)).thenReturn(emptyList())
            val book = ScheduledBook("pair", emptyList())
            `when`(api.schedules("sid")).thenReturn(book)
            val sync = Sync(api, storage, app, StandardTestDispatcher(testScheduler))
            sync.refresh()
            val dao = db.archive()
            val original = ScheduledChat(messageKey(), now()-5, "text", "x", attempted = true)
            dao.saveScheduled(owner, original, null)
            val reply = Message("msg", "pair", "me", original.id, 1, "text", original.body)
            `when`(api.scheduledSend("sid", "pair", Outgoing(original.id, "text", "x"))).thenReturn(reply)
            sync.scheduled.update(owner, "sid", ScheduleAction.RetryText(original))
            assertTrue(dao.scheduledRows(owner).isEmpty())
            assertEquals(1, db.timeline().findByToken(owner, original.id).size)
            val discarded = original.copy(id = messageKey())
            dao.saveScheduled(owner, discarded, null)
            sync.scheduled.update(owner, "sid", ScheduleAction.DiscardText(discarded))
            assertTrue(dao.scheduledRows(owner).isEmpty())
            assertTrue(db.timeline().findByToken(owner, discarded.id).isEmpty())
            val cancelled = original.copy(id = messageKey())
            dao.saveScheduled(owner, cancelled, null)
            `when`(api.schedules("sid", ScheduleChange("pair", cancelled.id, "cancel"))).thenReturn(book)
            sync.scheduled.update(owner, "sid", ScheduleAction.Cancel(cancelled))
            assertTrue(dao.scheduledRows(owner).isEmpty())
        } finally {
            db.close()
        }
    }

    /** 外发回包遗失后既不静默重发，也不允许离线修改或伪报取消。 */
    @Test fun lostReceiptRequiresServerCheck(): Unit = runTest {
        val app = RuntimeEnvironment.getApplication()
        val db = Room.inMemoryDatabaseBuilder(app, LoomiDatabase::class.java).build()
        try {
            val api = mock(Api::class.java)
            val storage = mock(Storage::class.java)
            `when`(storage.open()).thenReturn(db)
            `when`(api.sessions).thenReturn(flowOf(Session(User("me", gender = "female"), "sid", "", "", 0)))
            `when`(api.couple()).thenReturn(pair)
            val sync = Sync(api, storage, app, StandardTestDispatcher(testScheduler))
            sync.refresh()
            val dao = db.archive()
            val sent = ScheduledChat(messageKey(), now() - 5, "text", "x", attempted = true)
            val reply = Message("msg", "pair", "me", sent.id, 1, "text", sent.body)
            `when`(api.schedules("sid", ScheduleChange("pair", sent.id, "cancel")))
                .thenAnswer { throw RequestFailure(404, "旧服务") }
            dao.saveScheduled(owner, sent, null)
            `when`(api.scheduledHistory("sid", 0)).thenAnswer { throw RequestFailure(503, "离线") }
                .thenReturn(emptyList(), listOf(reply))
            try {
                sync.scheduled.update(owner, "sid", ScheduleAction.Cancel(sent))
                fail("false offline cancel")
            } catch (_: RequestFailure) {}
            assertEquals(1, dao.scheduledRows(owner).size)
            val uncertain = sync.scheduled.update(owner, "sid", ScheduleAction.Cancel(sent))
            assertEquals(sent, uncertain.rows.single())
            assertTrue(uncertain.warning.contains("未知"))
            sync.scheduled.deliverDue()
            val view = sync.scheduled.update(owner, "sid", ScheduleAction.Move(sent, now()+600))
            assertTrue(view.warning.contains("已送达"))
            assertTrue(dao.scheduledRows(owner).isEmpty())
            assertEquals(1, db.timeline().findByToken(owner, sent.id).size)
        } finally {
            db.close()
        }
    }

    /** 移交未发出，跨过原定时间后允许同一编号改期，附件在本人预览结束后销毁副本。 */
    @Test fun recoverUnconfirmedHandoffAndDiscardPreview(): Unit = runTest {
        val app = RuntimeEnvironment.getApplication()
        val db = Room.inMemoryDatabaseBuilder(app, LoomiDatabase::class.java).build()
        val file = File.createTempFile("clip", ".m4a", app.cacheDir)
        try {
            val api = mock(Api::class.java)
            val storage = mock(Storage::class.java)
            `when`(storage.open()).thenReturn(db)
            `when`(api.sessions).thenReturn(flowOf(Session(User("me", gender = "female"), "sid", "", "", 0)))
            `when`(api.couple()).thenReturn(pair)
            val sync = Sync(api, storage, app, StandardTestDispatcher(testScheduler))
            sync.refresh()
            val dao = db.archive()
            val stale = ScheduledChat(messageKey(), now() - 2000, "text", "x", delegating = true)
            dao.saveScheduled(owner, stale, null)
            val due = now()+3600
            val change = ScheduleChange("pair", stale.id, "create", due = due, kind = "text", body = "x")
            val book = ScheduledBook("pair", listOf(stale.copy(revision = 1, due = due, delegating = false)))
            `when`(api.scheduledHistory("sid", 0)).thenReturn(emptyList())
            `when`(api.schedules("sid")).thenReturn(ScheduledBook("pair", emptyList()), book)
            `when`(api.schedules("sid", change)).thenReturn(book)
            val view = sync.scheduled.update(owner, "sid", ScheduleAction.Move(stale, due))
            assertEquals(book.items, view.rows)
            assertTrue(dao.scheduledRows(owner).isEmpty())
            // 旧请求在在线核对之后才生效。新移交必须保留原时间并提示冲突。
            dao.saveScheduled(owner, stale, null)
            val later = due + 3600
            `when`(api.schedules("sid")).thenReturn(ScheduledBook("pair", emptyList()), book)
            `when`(api.schedules("sid", change.copy(due = later))).thenAnswer { throw RequestFailure(409, "conflict") }
            val conflict = sync.scheduled.update(owner, "sid", ScheduleAction.Move(stale, later))
            assertEquals(due, conflict.rows.single().due)
            assertTrue(conflict.warning.contains("未确认"))
            assertTrue(dao.scheduledRows(owner).isEmpty())
            file.writeBytes(ByteArray(300_000) { 41 })
            val part = PreparedMedia("", name = "clip.m4a", mime = "audio/mp4", kind = "file", sizeBytes = file.length())
            val voice = ScheduledChat(messageKey(), due, "voice", part.name, prepared = part)
            for (row in listOf(voice, voice.copy(id = messageKey(), kind = "image"))) {
                dao.saveScheduled(owner, row, file)
                val ready = CompletableDeferred<File>()
                val job = async { sync.scheduled.preview(owner, "sid", row) { ready.complete(it) } }
                val preview = ready.await()
                assertArrayEquals(file.readBytes(), preview.readBytes())
                job.cancelAndJoin()
                assertFalse(preview.exists())
            }
        } finally {
            file.delete()
            db.close()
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
