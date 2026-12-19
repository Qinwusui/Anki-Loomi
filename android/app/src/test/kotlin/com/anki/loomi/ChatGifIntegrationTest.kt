package com.anki.loomi

import android.app.Application
import com.anki.loomi.finance.ChatBillAdapter
import androidx.lifecycle.ViewModelStore
import androidx.room.Room
import com.anki.loomi.chat.*
import com.anki.loomi.database.LoomiDatabase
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

    @Test fun sessionHandoffRetainsDraftAndReclaimsInterruptedOutput(): Unit = runTest(main) {
        val app: Application = RuntimeEnvironment.getApplication()
        val db = Room.inMemoryDatabaseBuilder(app, LoomiDatabase::class.java).setQueryCoroutineContext(main).build()
        val store = ViewModelStore()
        val member = Membership("me", Couple("pair", status = "active", partnerId = "other"))
        val root = File(app.noBackupFilesDir, "chat-media/${member.key}")
        val interrupted = File(root, "aborted").apply { mkdirs() }
        File(interrupted, "generated-gif").createNewFile()
        File(interrupted, "0/source.bin").apply { parentFile!!.mkdirs(); writeBytes(byteArrayOf(1)) }
        val other = File(root, "other/0/source.bin").apply { parentFile!!.mkdirs(); writeBytes(byteArrayOf(2)) }
        val api = mock(Api::class.java)
        val sessions = MutableStateFlow<Session?>(Session(User("me"), "one", "", "", 0))
        `when`(api.sessions).thenReturn(sessions)
        `when`(api.events).thenReturn(MutableSharedFlow())
        `when`(api.cardOnline).thenReturn(flowOf(false))
        `when`(api.messageReactions()).thenReturn(emptyList())
        `when`(api.cowatch()).thenReturn(emptyList())
        val sync = mock(Sync::class.java)
        `when`(sync.chatNotices).thenReturn(MutableSharedFlow())
        `when`(sync.deliveredMedia).thenReturn(MutableSharedFlow())
        `when`(sync.member).thenReturn(MutableStateFlow(member))
        `when`(sync.focus).thenReturn(MutableStateFlow(emptyList()))
        `when`(sync.reading).thenReturn(MutableStateFlow(Reading(owner = member.key)))
        `when`(sync.refresh()).thenReturn(member)
        `when`(sync.timeline()).thenReturn(db.timeline())
        `when`(sync.archive()).thenReturn(db.archive())
        val queue = MediaTransfers(app, sync, api, main, backgroundScope)
        queue.chatActive(true)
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
            sessions.value = Session(User("me"), "two", "", "", 0)
            runCurrent()
            assertNull(vm.state.value.stars.gif)
            vm.accept(Intent.Stars(StarAction.Open(gif = true)))
            runCurrent()
            val ticket = requireNotNull(vm.state.value.stars.gif)
            val bytes = Base64.getDecoder().decode("R0lGODlhAQABAIAAAAAAAP///ywAAAAAAQABAAACAUwAOw==")
            vm.accept(Intent.SendGif(old, bytes))
            runCurrent()
            assertTrue(queue.tasks.value.isEmpty())
            vm.accept(Intent.SendGif(ticket, bytes))
            vm.accept(Intent.SendGif(ticket, bytes))
            runCurrent()
            val job = queue.tasks.value.single()
            assertArrayEquals(bytes, File(root, "${job.id}/0/source.bin").readBytes())
            assertEquals("", job.message.contentMd)
            assertNull(vm.state.value.stars.gif)
            assertEquals("保留正文", vm.draft.value)
            vm.accept(Intent.CancelUpload(job.id))
            runCurrent()
            assertFalse(File(root, job.id).exists())
            assertTrue(other.exists())
            assertEquals("保留正文", vm.draft.value)
        } finally {
            store.clear()
            worker.cancel()
            db.close()
        }
    }
}
