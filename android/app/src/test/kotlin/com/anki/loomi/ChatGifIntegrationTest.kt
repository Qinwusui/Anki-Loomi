package com.anki.loomi

import android.app.Application
import android.graphics.BitmapFactory
import com.anki.loomi.finance.ChatBillAdapter
import androidx.lifecycle.ViewModelStore
import androidx.room.Room
import com.anki.loomi.chat.*
import com.anki.loomi.database.LoomiDatabase
import com.anki.loomi.database.Storage
import com.anki.loomi.database.Snapshot
import java.io.ByteArrayOutputStream
import java.io.IOException
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.collect
import org.mockito.Answers
import java.io.File
import java.util.Base64
import kotlinx.coroutines.launch
import org.robolectric.annotation.GraphicsMode
import com.anki.loomi.model.*
import com.anki.loomi.network.Api
import com.anki.loomi.sync.*
import com.anki.loomi.webrtc.Calls
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.test.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** 真实内存 Room、聊天状态和私有文件队列，验证撤回、会话隔离与草稿保留。 */
@OptIn(ExperimentalCoroutinesApi::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ChatGifIntegrationTest {
    private val main = StandardTestDispatcher()
    @Before fun setup(): Unit = Dispatchers.setMain(main)
    @After fun tearDown(): Unit = Dispatchers.resetMain()

    /** Robolectric 的虚拟时间执行器与主线程共用测试线程，允许该内存库在这里执行显式事务。 */
    private fun testDatabase(app: Application): LoomiDatabase =
        Room.inMemoryDatabaseBuilder(app, LoomiDatabase::class.java)
            .allowMainThreadQueries().setQueryCoroutineContext(main).build()

    @Test fun sessionHandoffRetainsDraftAndReclaimsInterruptedOutput(): Unit = runTest(main) {
        val app: Application = RuntimeEnvironment.getApplication()
        val db = testDatabase(app)
        val store = ViewModelStore()
        val member = Membership("me", Couple("pair", status = "active", partnerId = "other"))
        val root = File(app.noBackupFilesDir, "chat-media/${member.key}")
        val interrupted = File(root, "aborted").apply { mkdirs() }
        File(interrupted, "generated-gif").createNewFile()
        File(interrupted, "0/source.bin").apply { parentFile!!.mkdirs(); writeBytes(byteArrayOf(1)) }
        val other = File(root, "other/0/source.bin").apply { parentFile!!.mkdirs(); writeBytes(byteArrayOf(2)) }
        val api = mock(Api::class.java)
        val sessions = MutableStateFlow<Session?>(Session(User("me", gender = "female"), "one", "", "", 0))
        `when`(api.sessions).thenReturn(sessions)
        `when`(api.events).thenReturn(MutableSharedFlow())
        `when`(api.cardOnline).thenReturn(flowOf(false))
        `when`(api.messageReactions()).thenReturn(emptyList())
        `when`(api.cowatch()).thenReturn(emptyList())
        `when`(api.couple()).thenReturn(member.pair)
        val storage = mock(Storage::class.java)
        `when`(storage.open()).thenReturn(db)
        val sync = Sync(api, storage, app, main)
        sync.refresh()
        val queue = MediaTransfers(app, sync, api, main, backgroundScope)
        queue.chatActive(true)
        // 测试不启动全局已读会话，直接订阅 WhileSubscribed 队列以观察真实交接。
        backgroundScope.launch { queue.tasks.collect() }
        val worker = backgroundScope.launch { queue.run() }
        try {
            val attachment = ChatAttachment("raw", "thumb", "image", "a.gif", "image/gif", 34)
            val row = Message("m", "pair", "other", "client", 1, "image", mediaId = "raw",
                attachmentsJson = codec.encodeToString(listOf(attachment)))
            db.timeline().receive(member.key, listOf(row))
            db.timeline().saveStars(member.key, null, null, ChatStar("m", 1, false, "猫"))
            val vm = ChatViewModel(api, sync, mock(Calls::class.java), app, main, queue, ChatBillAdapter)
            store.put("chat", vm)
            runCurrent()
            assertFalse(interrupted.exists())
            assertTrue(other.exists())
            vm.accept(Intent.Type("保留正文"))
            vm.accept(Intent.Stars(StarAction.Open(gif = true)))
            runCurrent()
            assertTrue(vm.state.value.stars.items.single().gif)
            val old = requireNotNull(vm.state.value.stars.gif)
            db.timeline().markRecalled(member.key, "m", 9)
            runCurrent()
            assertTrue(vm.state.value.stars.items.isEmpty())
            sessions.value = Session(User("me", gender = "female"), "two", "", "", 0)
            runCurrent()
            assertNull(vm.state.value.stars.gif)
            vm.accept(Intent.Stars(StarAction.Open(gif = true)))
            runCurrent()
            val ticket = requireNotNull(vm.state.value.stars.gif)
            val bytes = Base64.getDecoder().decode("R0lGODlhAQABAIAAAAAAAP///ywAAAAAAQABAAACAkQBADs=")
            vm.accept(Intent.SendGif(old, bytes))
            runCurrent()
            assertTrue(queue.tasks.value.isEmpty())
            vm.accept(Intent.SendGif(ticket, bytes))
            vm.accept(Intent.SendGif(ticket, bytes))
            runCurrent()
            assertFalse(vm.state.value.stars.busy)
            assertNull(vm.state.value.stars.gif)
            val job = queue.tasks.value.single()
            assertFalse(File(root, "${job.id}/0/source.bin").exists())
            assertFalse(File(root, "${job.id}/0/thumb.jpg").exists())
            val chunk = "chat-gif/${job.id}/0"
            assertNotNull(db.archive().read(member.key, chunk))
            assertNull(db.archive().read("other/pair", chunk))
            assertEquals("", job.message.contentMd)
            assertEquals("保留正文", vm.draft.value)
            vm.accept(Intent.CancelUpload(job.id))
            runCurrent()
            assertFalse(File(root, job.id).exists())
            assertNull(db.archive().read(member.key, chunk))
            assertNull(db.archive().read(member.key, "chat-gif/${job.id}/thumbnail"))
            assertTrue(other.exists())
            assertEquals("保留正文", vm.draft.value)
        } finally {
            store.clear()
            worker.cancel()
            db.close()
        }
    }

    /** 白板成品经真实 Room 队列保存、解码预览、网络失败及取消，不涉及原始笔画。 */
    @Test fun boardPngSurvivesQueueAndProducesReadablePreview(): Unit = runTest(main) {
        val app: Application = RuntimeEnvironment.getApplication()
        val db = testDatabase(app)
        val storage = mock(Storage::class.java)
        `when`(storage.open()).thenReturn(db)
        val member = Membership("me", Couple("pair", status = "active", partnerId = "other"))
        val sessions = MutableStateFlow<Session?>(Session(User("me", gender = "female"), "one", "", "", 0))
        val png = boardPng(listOf(BoardRow(1, "me", BoardOp(BoardKind.Draw, "line", "id",
            width = 20, points = listOf(0, 1002000)))))
        var uploaded = false
        val api = mock(Api::class.java) { call ->
            when (call.method.name) {
                "getSessions" -> sessions
                "couple" -> member.pair
                "uploadGif" -> {
                    assertArrayEquals(png, call.arguments[4] as ByteArray)
                    assertEquals("image/png", (call.arguments[0] as PreparedMedia).mime)
                    uploaded = true
                    throw IOException()
                }
                else -> Answers.RETURNS_DEFAULTS.answer(call)
            }
        }
        val sync = Sync(api, storage, app, main)
        sync.refresh()
        val queue = MediaTransfers(app, sync, api, main, backgroundScope)
        queue.chatActive(true)
        backgroundScope.launch { queue.tasks.collect() }
        val worker = backgroundScope.launch { queue.run() }
        try {
            runCurrent()
            val id = queue.enqueueBoard(member, "one", png)
            runCurrent()
            val job = queue.tasks.value.single()
            val thumb = requireNotNull(sync.pendingGifThumb(job))
            val image = requireNotNull(BitmapFactory.decodeByteArray(thumb, 0, thumb.size))
            try {
                assertEquals(320, image.width)
                assertNotEquals(-1, image.getPixel(160,160))
            } finally { image.recycle() }
            queue.previewPresented(id)
            runCurrent()
            assertTrue(uploaded)
            assertEquals(TransferPhase.Failed, queue.tasks.value.single().phase)
            queue.cancel(id)
            runCurrent()
            assertNull(db.archive().read(member.key, "chat-gif/$id/0"))
            assertNull(db.archive().read(member.key, "chat-gif/$id/thumbnail"))
        } finally {
            worker.cancelAndJoin()
            db.close()
        }
    }

    /** 模拟进程重开、账号切换与断网重试；缺片或调换载荷时不得发起上传。 */
    @Test fun encryptedQueueReopensOnlyItsOwnCompleteGif(): Unit = runTest(main) {
        val app: Application = RuntimeEnvironment.getApplication()
        val db = testDatabase(app)
        val storage = mock(Storage::class.java)
        `when`(storage.open()).thenReturn(db)
        val member = Membership("me", Couple("pair", status = "active", partnerId = "other"))
        val login = Session(User("me", gender = "female"), "one", "", "", 0)
        val sessions = MutableStateFlow<Session?>(login)
        val uploads = mutableListOf<ByteArray>()
        val api = mock(Api::class.java) { call ->
            when (call.method.name) {
                "getSessions" -> sessions
                "couple" -> member.pair
                "uploadGif" -> {
                    uploads += (call.arguments[4] as ByteArray).copyOf()
                    val thumb = call.arguments[5] as ByteArray
                    assertTrue(thumb.size in 1..524288)
                    assertEquals(255, thumb[0].toInt() and 255)
                    assertEquals(216, thumb[1].toInt() and 255)
                    throw IOException()
                }
                "uploadAttachment", "sendAttachments" -> error("unexpected upload")
                else -> Answers.RETURNS_DEFAULTS.answer(call)
            }
        }
        val sync = Sync(api, storage, app, main)
        sync.refresh()
        val dao = db.archive()
        val abandoned = "chat-gif/orphan/0"
        dao.put(Snapshot(member.key, abandoned, "obsolete"))
        dao.put(Snapshot("another/pair", abandoned, "untouched"))
        // 有效 GIF 注释块让样例跨过 192 KiB 数据库分块边界。
        val bytes = ByteArrayOutputStream().use { out ->
            val pixel = Base64.getDecoder().decode("R0lGODlhAQABAIAAAAAAAP///ywAAAAAAQABAAACAkQBADs=")
            out.write(pixel, 0, pixel.lastIndex)
            repeat(820) {
                out.write(byteArrayOf(0x21, -2, -1))
                out.write(ByteArray(255) { 65 })
                out.write(0)
            }
            out.write(59)
            out.toByteArray()
        }
        val queue = MediaTransfers(app, sync, api, main, backgroundScope)
        queue.chatActive(true)
        backgroundScope.launch { queue.tasks.collect() }
        var worker = backgroundScope.launch { queue.run() }
        try {
            runCurrent()
            assertNull(dao.read(member.key, abandoned))
            assertEquals("untouched", dao.read("another/pair", abandoned))
            val id = queue.enqueueGif(member, "one", bytes, false)
            runCurrent()
            val first = "chat-gif/$id/0"
            val second = "chat-gif/$id/1"
            val chunk = requireNotNull(dao.read(member.key, first))
            val tail = requireNotNull(dao.read(member.key, second))
            assertTrue(chunk.length <= 300000)
            assertNotNull(dao.read(member.key, "chat-gif/$id/thumbnail"))
            val pending = queue.tasks.value.single()
            assertNotNull(sync.pendingGifThumb(pending))
            worker.cancelAndJoin()
            sessions.value = login.copy(user = User("other", gender = "male"), sessionId = "two")
            sync.refresh()
            worker = backgroundScope.launch { queue.run() }
            runCurrent()
            assertTrue(queue.tasks.value.isEmpty())
            assertTrue(uploads.isEmpty())
            assertNull(sync.pendingGifThumb(pending))
            sessions.value = login.copy(sessionId = "three")
            sync.refresh()
            runCurrent()
            assertEquals(id, queue.tasks.value.single().id)
            queue.previewPresented(id)
            runCurrent()
            assertArrayEquals(bytes, uploads.single())
            assertEquals(TransferPhase.Failed, queue.tasks.value.single().phase)
            val dir = File(app.noBackupFilesDir, "chat-media/${member.key}/$id")
            assertFalse(dir.walkTopDown().any { it.isFile && it.length() > 0L })
            queue.chatActive(false)
            dao.put(Snapshot(member.key, first, tail))
            dao.put(Snapshot(member.key, second, chunk))
            queue.retry(id)
            runCurrent()
            assertEquals(TransferPhase.Failed, queue.tasks.value.single().phase)
            dao.put(Snapshot(member.key, first, chunk))
            db.timeline().dropIndex(member.key, second)
            queue.retry(id)
            runCurrent()
            assertEquals(1, uploads.size)
            dao.put(Snapshot(member.key, second, tail))
            queue.retry(id)
            runCurrent()
            assertArrayEquals(bytes, uploads[1])
            queue.cancel(id)
            runCurrent()
            assertNull(dao.read(member.key, first))
            assertNull(dao.read(member.key, second))
            assertNull(dao.read(member.key, "chat-gif/$id/thumbnail"))
            dao.put(Snapshot(member.key, first, chunk))
            db.timeline().clearOldChat(member.uid, "me/next")
            assertNull(dao.read(member.key, first))
            assertEquals("untouched", dao.read("another/pair", abandoned))
        } finally {
            worker.cancelAndJoin()
            db.close()
        }
    }
}
