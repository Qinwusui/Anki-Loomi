package com.anki.loomi

import android.app.Application
import com.anki.loomi.finance.ChatBillAdapter
import androidx.lifecycle.ViewModelStore
import androidx.room.Room
import com.anki.loomi.chat.*
import com.anki.loomi.database.LoomiDatabase
import java.io.File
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
import org.mockito.Mockito.any
import org.mockito.Mockito.eq
import org.mockito.Mockito.`when`
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

/** 本机损坏原件经过真实解码入口，验证手填核对、会话切换与撤回。 */
@OptIn(ExperimentalCoroutinesApi::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ChatImageIntegrationTest {
    private val main = StandardTestDispatcher()
    @Before fun setup(): Unit = Dispatchers.setMain(main)
    @After fun tearDown(): Unit = Dispatchers.resetMain()

    @Test fun brokenImageCanRetryBillAndRevocationClearsIt(): Unit = runTest(main) {
        val app: Application = RuntimeEnvironment.getApplication()
        val db = Room.inMemoryDatabaseBuilder(app, LoomiDatabase::class.java).setQueryCoroutineContext(main).build()
        val store = ViewModelStore()
        val file = File(app.cacheDir, "session-media/me/pair/broken.bin")
        try {
            val member = Membership("me", Couple("pair", status = "active", partnerId = "other"))
            val timeline = db.timeline()
            val target = ChatImage(member.key, ChatSource("m", 1), "broken")
            val row = Message("m", "pair", "other", "client", 1, "image", "", mediaId = "broken")
            val voice = ChatVoice(member.key, ChatSource("v", 2), "recording")
            val recording = Message("v", "pair", "other", "client2", 2, "voice", "", mediaId = voice.id)
            val text = Message("t", "pair", "other", "client3", 3, "markdown", "Good evening")
            timeline.receive(member.key, listOf(row, recording, text))
            file.parentFile!!.mkdirs()
            file.writeText("invalid")
            val sound = File(file.parentFile, "recording.bin").apply { writeText("old") }
            val api = mock(Api::class.java)
            val sessions = MutableStateFlow<Session?>(Session(User("me"), "one", "", "", 0))
            `when`(api.sessions).thenReturn(sessions)
            `when`(api.events).thenReturn(MutableSharedFlow())
            `when`(api.cardOnline).thenReturn(flowOf(false))
            `when`(api.messageReactions()).thenReturn(emptyList())
            `when`(api.cowatch()).thenReturn(emptyList())
            val sync = mock(Sync::class.java)
            val notices = MutableSharedFlow<ChatNotice>()
            `when`(sync.chatNotices).thenReturn(notices)
            val active = MutableStateFlow(member)
            `when`(sync.member).thenReturn(active)
            `when`(sync.duo).thenReturn(MutableStateFlow(FocusView()))
            `when`(sync.focus).thenReturn(MutableStateFlow(emptyList()))
            `when`(sync.reading).thenReturn(MutableStateFlow(Reading(owner = member.key)))
            `when`(sync.refresh()).thenReturn(member)
            `when`(sync.timeline()).thenReturn(timeline)
            val transfers = mock(MediaTransfers::class.java)
            `when`(transfers.tasks).thenReturn(MutableStateFlow(emptyList()))
            `when`(api.downloadAttachment(eq("recording") ?: "", any(File::class.java) ?: file,
                eq("one") ?: "", any<(Int) -> Unit>() ?: {})).thenAnswer { call ->
                call.getArgument<File>(1).writeText("new")
            }
            val vm = ChatViewModel(api, sync, mock(Calls::class.java), app, main, transfers, ChatBillAdapter)
            store.put("chat", vm)
            val book = CreationBook("", 100, emptyList(), emptyList(), emptyMap())
            `when`(sync.chatCreation(member.key, "one", target.source, CreationChange.LoadBills, ChatBillAdapter))
                .thenThrow(IllegalStateException()).thenReturn(book)
            advanceTimeBy(500)
            runCurrent()
            assertEquals(sound, vm.state.value.media["recording"])
            assertTrue(sound.delete())
            vm.accept(Intent.VisibleThumbnails(listOf("recording")))
            runCurrent()
            assertEquals("new", vm.state.value.media.getValue("recording").readText())
            // 无须连网或可用模型。真实文字和转写入口必须同时绑定当前身份与本机记录。
            val translation = TranslationTarget(member.key, ChatSource("t", 3))
            fun openTranslation() {
                vm.accept(Intent.Translate(TranslationAction.Start(translation)))
                runCurrent()
                assertEquals("Good evening", vm.state.value.translation?.original)
            }
            vm.accept(Intent.Translate(TranslationAction.Start(TranslationTarget(member.key, voice.source, voice.id))))
            runCurrent()
            assertNull(vm.state.value.translation)
            openTranslation()
            sessions.value = Session(User("other"), "two", "", "", 0)
            runCurrent()
            assertNull(vm.state.value.translation)
            sessions.value = Session(User("me"), "one", "", "", 0)
            runCurrent()
            openTranslation()
            active.value = member.copy(pair = member.pair.copy(id = "another"))
            runCurrent()
            assertNull(vm.state.value.translation)
            active.value = member
            runCurrent()
            openTranslation()
            timeline.markRecalled(member.key, "t", 53)
            notices.emit(ChatNotice.Recall("pair", "t", emptySet()))
            runCurrent()
            assertNull(vm.state.value.translation)
            vm.accept(Intent.Translate(TranslationAction.Start(translation)))
            runCurrent()
            assertNull(vm.state.value.translation)
            // 同一套 Room、账号及撤回事件也约束语音。未确认下载不能进入识别。
            fun openVoice() {
                vm.accept(Intent.Voice(VoiceAction.Read(voice)))
                runCurrent()
                assertEquals(VoiceText.NeedsModel, vm.state.value.voiceText?.result)
            }
            assertNull(vm.state.value.voiceText)
            openVoice()
            sessions.value = Session(User("other"), "two", "", "", 0)
            runCurrent()
            assertNull(vm.state.value.voiceText)
            sessions.value = Session(User("me"), "one", "", "", 0)
            runCurrent()
            openVoice()
            active.value = member.copy(pair = member.pair.copy(id = "another"))
            runCurrent()
            assertNull(vm.state.value.voiceText)
            active.value = member
            runCurrent()
            openVoice()
            timeline.markRecalled(member.key, "v", 54)
            notices.emit(ChatNotice.Recall("pair", "v", setOf(voice.id)))
            runCurrent()
            assertNull(vm.state.value.voiceText)
            vm.accept(Intent.Voice(VoiceAction.Read(voice)))
            runCurrent()
            assertNull(vm.state.value.voiceText)
            fun read() {
                vm.accept(Intent.Image(ImageAction.Read(target)))
                runCurrent()
                assertEquals(ImageText.Decode, vm.state.value.imageText?.result)
            }
            read()
            // 未提供网络原件，手动重试应进入原件读取失败，不能再次解码损坏缓存。
            vm.accept(Intent.Image(ImageAction.Read(target)))
            runCurrent()
            assertTrue(vm.state.value.imageText?.note?.isNotBlank() == true)
            assertEquals("invalid", file.readText())
            sessions.value = Session(User("other"), "two", "", "", 0)
            runCurrent()
            assertNull(vm.state.value.imageText)
            sessions.value = Session(User("me"), "one", "", "", 0)
            runCurrent()
            read()
            active.value = member.copy(pair = member.pair.copy(id = "another"))
            runCurrent()
            assertNull(vm.state.value.imageText)
            active.value = member
            runCurrent()
            read()
            vm.accept(Intent.Image(ImageAction.Bill(target, null)))
            runCurrent()
            assertNull(vm.state.value.imageText)
            assertTrue(vm.state.value.creation.failed)
            vm.accept(Intent.Create(CreationAction.Apply(CreationChange.Load)))
            runCurrent()
            assertEquals(CreationKind.Bill, vm.state.value.creation.form.kind)
            assertTrue(vm.state.value.creation.form.amount.isEmpty())
            vm.accept(Intent.Create(CreationAction.Close))
            read()
            timeline.markRecalled(member.key, "m", 55)
            notices.emit(ChatNotice.Recall("pair", "m", setOf("broken")))
            runCurrent()
            assertNull(vm.state.value.imageText)
            vm.accept(Intent.Image(ImageAction.Read(target)))
            runCurrent()
            assertNull(vm.state.value.imageText)
        } finally {
            store.clear()
            db.close()
            file.delete()
            File(file.parentFile, "recording.bin").delete()
        }
    }
}
