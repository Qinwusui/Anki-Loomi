package com.anki.loomi

import android.app.Application
import androidx.room.Room
import com.anki.loomi.database.LoomiDatabase
import com.anki.loomi.database.Storage
import com.anki.loomi.network.Api
import com.anki.loomi.sync.Sync
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.withContext
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import com.anki.loomi.model.*
import java.io.IOException
import java.time.Instant
import java.time.LocalDate
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

private val member = Membership("me", Couple("pair", status = "active", partnerId = "you"))
private val leap = LocalDate.parse("2024-02-29")
private val start = Instant.parse("2020-02-28T16:00:00Z").epochSecond
private val chat = LifeSource("c", "message", "对方 · 海边", start)
private val photo = LifeSource("p", "photo", "照片", Instant.parse("2016-02-29T03:00:00Z").epochSecond)
private val place = LifeSource("f", "footprint", "海边", start + 86399)
private val book = LifeState(enabled = true, autoChat = true, features = listOf(LifeFeature("memoir", enabled = true)),
    onDay = LifeDay(leap.toString(), "pair"), sources = listOf(chat, photo, place))

/** 真正的 Room 游标跨页读取，拒绝未发送、跨账号、跨配对和不适合展示的消息。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class OnDayRoomTest {
    @Test fun rejectedAccessSurvivesImmediateCloseAndRebuildUntilVerified(): Unit = runTest {
        val app: Application = RuntimeEnvironment.getApplication()
        val db = Room.inMemoryDatabaseBuilder(app, LoomiDatabase::class.java).build()
        val api = mock(Api::class.java)
        val storage = mock(Storage::class.java)
        val login = MutableStateFlow(Session(User("me", gender = "female"), "s1", "", "", 0))
        `when`(storage.open()).thenReturn(db)
        `when`(api.sessions).thenReturn(login)
        `when`(api.couple()).thenReturn(member.pair)
        val io = StandardTestDispatcher(testScheduler)
        val writing = CompletableDeferred<Unit>()
        val resume = CompletableDeferred<Unit>()
        suspend fun page(deny: Boolean = false): DayController {
            val sync = Sync(api, storage, app, io)
            sync.refresh()
            val sid = login.value.sessionId
            return DayController(this, member, leap, { listOf(chat) }, { error("photo") }, { update ->
                if (update == true) {
                    writing.complete(Unit)
                    resume.await()
                }
                sync.dayDenied(member, sid, update)
            }) {
                if (deny) throw RequestFailure(403, "denied")
                book
            }
        }
        suspend fun DayController.load(online: Boolean): DayView {
            connect(online)
            return state.first { !it.busy }
        }
        try {
            val first = page(true)
            first.connect(true)
            writing.await()
            first.stop()
            resume.complete(Unit)
            val reopened = page()
            assertTrue(reopened.load(false).groups.isEmpty())
            login.value = login.value.copy(sessionId = "s2")
            assertEquals(listOf(chat),page().load(false).groups[2020])
            login.value = login.value.copy(sessionId = "s1")
            assertTrue(page().load(false).groups.isEmpty())
            assertTrue(page().load(true).available)
            assertEquals(listOf(chat),page().load(false).groups[2020])
            page(true).load(true)
            db.timeline().clearOldChat(member.uid, "me/next")
            assertEquals(listOf(chat),page().load(false).groups[2020])
        } finally { db.close() }
    }

    @Test fun excludedWireRowsAndLocallyDetachedRepliesDoNotReappear(): Unit = runTest {
        val db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), LoomiDatabase::class.java)
            .setQueryCoroutineContext(StandardTestDispatcher(testScheduler)).build()
        try {
            val dao = db.timeline()
            val row = Message("reply","pair","you","client",1,"text","reply",createdAt = start)
            val legacy = row.copy(id = "legacy", seq = 4)
            val marked = codec.decodeFromString<Message>("""{"id":"restricted","couple_id":"pair","sender_id":"you","seq":2,"msg_type":"text","content_md":"private","created_at":$start,"day_excluded":1}""")
            dao.receive(member.key, listOf(row.copy(quoteMsgId = "q"), marked))
            dao.markRecalled(member.key, "q", start)
            dao.receive(member.key, listOf(row.copy(seq = 3, id = "late", quoteMsgId = "q"), legacy))
            assertEquals(listOf("legacy"), localDay(dao, member, leap).map { it.id })
            dao.receive(member.key, listOf(row, row.copy(id = "restricted", seq = 2)))
            assertEquals(listOf("legacy"), localDay(dao, member, leap).map { it.id })
        } finally { db.close() }
    }

    @Test fun offlineOlderRowsAndRecall(): Unit = runTest {
        val db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), LoomiDatabase::class.java)
            .setQueryCoroutineContext(StandardTestDispatcher(testScheduler)).build()
        try {
            val dao = db.timeline()
            val row = Message("c","pair","you","c",1,"text","hello",createdAt = start)
            val first = listOf(row, row.copy(botCard = "{}"), row.copy(cycleCard = 1), row.copy(quoteMsgId = "x"),
                row.copy(coupleId = "other"), row.copy(senderId = "else"), row.copy(createdAt = start - 1),
                row.copy(createdAt = start + 86400), row.copy(recalledAt = start), row.copy(contentMd = "[[loomi:nudge]]"))
            val mixed = first + List(150) { row.copy(createdAt = Instant.parse("2024-02-29T10:00:00Z").epochSecond) }
            dao.receive(member.key, mixed.mapIndexed { i, m -> m.copy(seq = i + 1L, id = "m$i", clientMsgId = "c$i") })
            dao.receive("else/pair", listOf(row))
            assertEquals(listOf("m0"), localDay(dao, member, leap).map { it.id })
            dao.receive(member.key, listOf(row.copy(id = "m0", recalledAt = start)))
            assertTrue(localDay(dao, member, leap).isEmpty())
        } finally { db.close() }
    }
}

/** 真正的筛选与确认状态机，外部请求只接本地替身。 */
@OptIn(ExperimentalCoroutinesApi::class)
class OnDayTest {
    private fun access(): suspend (Boolean?) -> Boolean {
        var denied = false
        return { value ->
            if (value != null) denied = value
            denied
        }
    }

    @Test fun filtersCannotRetainHiddenItemsOrReuseCancelledTokens(): Unit = runTest {
        val sent = mutableListOf<LifeRequest>()
        val controller = DayController(this, member, leap, { emptyList() }, { "masked" }, access()) { q ->
            sent.add(q)
            book.copy(requestId = "r", preview = "checked", token = "token")
        }
        val s = controller.state
        controller.connect(true)
        runCurrent()
        assertEquals(listOf(2020, 2016), s.value.groups.keys.toList())
        controller.send(DayIntent.Toggle(chat.id))
        controller.send(DayIntent.Filter(DayKind.Photo))
        assertEquals(listOf(2016), s.value.groups.keys.toList())
        assertTrue(s.value.chosen.isEmpty())
        controller.send(DayIntent.Toggle(photo.id))
        controller.send(DayIntent.Preview)
        runCurrent()
        assertEquals(listOf("masked"), sent.last().albumImages)
        controller.send(DayIntent.Confirm)
        assertEquals(listOf("on_day","preview"), sent.map { it.action })
        controller.send(DayIntent.Decoded("token",0,true))
        assertTrue(s.value.preview!!.canConfirm)
        controller.send(DayIntent.Edit)
        controller.send(DayIntent.Confirm)
        assertNull(s.value.preview)
        assertEquals(2, sent.size)
        controller.send(DayIntent.Preview)
        runCurrent()
        controller.connect(false)
        runCurrent()
        assertTrue(s.value.groups.isEmpty())
        assertNull(s.value.preview)
        controller.stop()
    }

    @Test fun lostResponseQueriesOnlyOriginalReceiptAndInvalidationClearsSelection(): Unit = runTest {
        val actions = mutableListOf<String>()
        val controller = DayController(this, member, leap, { emptyList() }, { error("no photo") }, access()) { q ->
            actions += q.action
            when (q.action) {
                "preview" -> book.copy(requestId = "r", preview = "checked", token = "t")
                "confirm" -> throw IOException()
                "status" -> {
                    assertEquals("r",q.requestId)
                    book.copy(tasks = listOf(AiTask("r","memoir",parts = listOf(AiPart(AiScope.Life,AiStatus.Done)))))
                }
                else -> book
            }
        }
        controller.connect(true)
        runCurrent()
        controller.send(DayIntent.Toggle(chat.id))
        controller.send(DayIntent.Preview)
        runCurrent()
        controller.send(DayIntent.Confirm)
        controller.send(DayIntent.Confirm)
        runCurrent()
        controller.send(DayIntent.Refresh)
        runCurrent()
        assertEquals(listOf("on_day","preview","confirm","status"), actions)
        assertTrue(controller.state.value.notice.contains("已自动发送"))
        controller.send(DayIntent.Toggle(photo.id))
        controller.invalidate()
        assertTrue(controller.state.value.chosen.isEmpty())
        controller.stop()
    }

    @Test fun offlineAndOldServerFallbackButNoFallbackForDeniedAccess(): Unit = runTest {
        var failure = 400
        val controller = DayController(this, member, leap, { listOf(chat) }, { error("photo") }, access()) {
            throw RequestFailure(failure, "refused")
        }
        controller.connect(false)
        runCurrent()
        assertEquals(listOf(chat),controller.state.value.groups[2020])
        controller.connect(true)
        runCurrent()
        assertTrue(controller.state.value.notice.contains("升级"))
        assertFalse(controller.state.value.available)
        failure = 403
        controller.send(DayIntent.Refresh)
        runCurrent()
        controller.connect(false)
        runCurrent()
        assertTrue(controller.state.value.groups.isEmpty())
    }

    @Test fun rejectedConfirmationAllowsFreshSelectionAndChangingDate(): Unit = runTest {
        val controller = DayController(this, member, leap, { emptyList() }, { error("no image") }, access()) { q ->
            when (q.action) {
                "preview" -> book.copy(requestId = "r", preview = "checked", token = "t")
                "confirm" -> codec.decodeFromString<LifeState>("""{"on_day":{"pair":"pair","date":"2024-02-29"},"rejected":true,"message":"changed"}""")
                else -> book.copy(onDay = q.onDay)
            }
        }
        controller.connect(true)
        runCurrent()
        controller.send(DayIntent.Toggle(chat.id))
        controller.send(DayIntent.Preview)
        runCurrent()
        controller.send(DayIntent.Confirm)
        runCurrent()
        assertEquals("", controller.state.value.pending)
        assertNull(controller.state.value.preview)
        controller.send(DayIntent.Date(leap.minusDays(1)))
        runCurrent()
        assertEquals(leap.minusDays(1), controller.state.value.day)
        assertTrue(controller.state.value.available)
    }

    @Test fun failedPhotoMaskingNeverUploadsAnOriginal(): Unit = runTest {
        val sent = mutableListOf<String>()
        val controller = DayController(this, member, leap, { emptyList() }, {
            throw RequestFailure(400,"unsafe")
        }, access()) { q -> sent.add(q.action); book }
        controller.connect(true)
        runCurrent()
        controller.send(DayIntent.Toggle(photo.id))
        controller.send(DayIntent.Preview)
        runCurrent()
        assertEquals("unsafe", controller.state.value.notice)
        assertEquals(listOf(photo.id), controller.state.value.chosen)
        assertNull(controller.state.value.preview)
        assertEquals(listOf("on_day"),sent)
    }

    @Test fun unknownReceiptWaitsForExplicitFenceAndIgnoresLateConfirm(): Unit = runTest {
        val actions = mutableListOf<String>()
        val late = CompletableDeferred<Unit>()
        var acknowledged = false
        val controller = DayController(this, member, leap, { emptyList() }, { error("photo") }, access()) { q ->
            actions += q.action
            when (q.action) {
                "preview" -> book.copy(requestId = "r", preview = "checked", token = "t")
                "confirm" -> withContext(NonCancellable) {
                    late.await()
                    book.copy(tasks = listOf(AiTask("r","memoir",parts = listOf(AiPart(AiScope.Life,AiStatus.Done)))))
                }
                "cancel" -> {
                    assertEquals("r", q.requestId)
                    book.copy(rejected = true, requestId = if (acknowledged) "r" else "other")
                }
                else -> book.copy(onDay = q.onDay)
            }
        }
        controller.connect(true)
        runCurrent()
        controller.send(DayIntent.Toggle(chat.id))
        controller.send(DayIntent.Preview)
        runCurrent()
        controller.send(DayIntent.Confirm)
        runCurrent()
        controller.invalidate()
        runCurrent()
        controller.send(DayIntent.Refresh)
        runCurrent()
        assertEquals(listOf("on_day","preview","confirm","status","status"), actions)
        controller.send(DayIntent.Cancel)
        runCurrent()
        assertEquals("r", controller.state.value.pending)
        acknowledged = true
        controller.send(DayIntent.Cancel)
        runCurrent()
        assertTrue(controller.state.value.available)
        assertEquals("", controller.state.value.pending)
        late.complete(Unit)
        runCurrent()
        assertFalse(controller.state.value.notice.contains("已自动发送"))
        controller.send(DayIntent.Date(leap.minusDays(1)))
        runCurrent()
        assertEquals(leap.minusDays(1),controller.state.value.day)
        assertEquals(1,actions.count { it == "confirm" })
    }
}
