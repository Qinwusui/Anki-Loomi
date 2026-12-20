package com.anki.loomi

import android.app.Application
import android.content.ContentProvider
import android.content.ContentValues
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.lifecycle.ViewModelStore
import androidx.room.Room
import com.anki.loomi.chat.ChatDraftBackup
import com.anki.loomi.chat.ChatViewModel
import com.anki.loomi.chat.Intent
import com.anki.loomi.chat.editorBackup
import com.anki.loomi.database.LoomiDatabase
import com.anki.loomi.database.Snapshot
import com.anki.loomi.database.Storage
import com.anki.loomi.finance.ChatBillAdapter
import com.anki.loomi.model.Couple
import com.anki.loomi.model.Membership
import com.anki.loomi.model.MediaPick
import com.anki.loomi.model.MediaTransfer
import com.anki.loomi.model.Session
import com.anki.loomi.model.User
import com.anki.loomi.model.codec
import com.anki.loomi.model.messageKey
import com.anki.loomi.network.Api
import com.anki.loomi.sync.MediaTransfers
import com.anki.loomi.sync.Sync
import com.anki.loomi.webrtc.Calls
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.`when`
import org.mockito.Mockito.anyList
import org.mockito.Mockito.eq
import org.mockito.Mockito.mock
import org.mockito.Mockito.mockingDetails
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.shadows.ShadowContentResolver

/** Exercises the real draft insertion against synthetic content, without a phone or account. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ChatInlineDraftTest {
    private val main = StandardTestDispatcher()
    @Before fun setup(): Unit { Dispatchers.setMain(main) }
    @After fun tearDown(): Unit { Dispatchers.resetMain() }

    private suspend fun TestScope.withEditor(
        block: suspend (Application, LoomiDatabase, Membership, MediaTransfers, ViewModelStore, () -> ChatViewModel) -> Unit,
    ) {
        val app = RuntimeEnvironment.getApplication() as Application
        val db = Room.inMemoryDatabaseBuilder(app, LoomiDatabase::class.java)
            .allowMainThreadQueries().setQueryCoroutineContext(main).build()
        val storage = mock(Storage::class.java)
        `when`(storage.open()).thenReturn(db)
        val api = mock(Api::class.java)
        `when`(api.events).thenReturn(MutableSharedFlow())
        `when`(api.sessions).thenReturn(flowOf(Session(User("me", gender = "female"), "sid", "", "", 0)))
        `when`(api.couple()).thenReturn(Couple("pair", status = "active", partnerId = "other"))
        `when`(api.cardOnline).thenReturn(flowOf(false))
        `when`(api.messageReactions()).thenReturn(emptyList())
        `when`(api.cowatch()).thenReturn(emptyList())
        val sync = Sync(api, storage, app, main)
        val member = sync.refresh()
        val transfers = mock(MediaTransfers::class.java)
        `when`(transfers.tasks).thenReturn(MutableStateFlow(emptyList()))
        val store = ViewModelStore()
        fun open(): ChatViewModel {
            val vm = ChatViewModel(api, sync, mock(Calls::class.java), app, main, transfers, ChatBillAdapter)
            store.put("chat", vm)
            runCurrent()
            return vm
        }
        try {
            block(app, db, member, transfers, store, ::open)
        } finally {
            store.clear()
            runCurrent()
            db.close()
        }
    }

    /** 用真实 Room 事务打开恢复副本，编辑、销毁、再进入，不能产生普通偏好或持久明文文件。 */
    @Test fun recoveredDraftStaysPrivateAcrossEdits(): Unit = runTest(main) {
        withEditor { app, db, member, transfers, store, open ->
            val saved = ChatDraftBackup("私人文字 [图片1]", mapOf("[图片1]" to "AQIDBA=="))
            val raw = codec.encodeToString(saved)
            db.archive().put(Snapshot(member.key, "chat.restored", raw))
            val vm = open()
            val take = ChatViewModel::class.java.methods.single { it.name.startsWith("takeRecovered") }
            // 模拟恢复介质损坏。失败时原始收件格保留，编辑器不产生半份草稿。
            val invalid = codec.encodeToString(saved.copy(images = mapOf("[图片1]" to "!")))
            db.archive().put(Snapshot(member.key, "chat.restored", invalid))
            take.invoke(vm, false)
            runCurrent()
            assertEquals(invalid, db.archive().read(member.key, "chat.restored"))
            assertNull(db.archive().read(member.key, "chat.editor"))
            db.archive().put(Snapshot(member.key, "chat.restored", raw))
            take.invoke(vm, false)
            runCurrent()
            assertEquals(saved.text, vm.draft.value)
            val edited = saved.text + " 修改"
            vm.accept(Intent.Type(edited))
            advanceTimeBy(300)
            runCurrent()
            assertNull(db.archive().read(member.key, "chat.restored"))
            assertFalse(app.getSharedPreferences("loomi_chat_drafts", 0).contains(member.key))
            assertTrue(File(app.filesDir, "chat-drafts/${member.key}").listFiles().isNullOrEmpty())
            val preview = vm.state.value.draftImages.single().localFile
            store.clear()
            runCurrent()
            assertFalse(preview.exists())
            val reopened = open()
            assertEquals(edited, reopened.draft.value)
            assertEquals(listOf<Byte>(1, 2, 3, 4), reopened.state.value.draftImages.single().localFile.readBytes().toList())
            assertTrue(mockingDetails(transfers).invocations.none { it.method.name.startsWith("enqueue") })
            assertEquals(edited.replace("[图片1]", ""), db.archive().editorBackup(app, member, false)?.text)
            assertNull(db.archive().editorBackup(app, member.copy(uid = "other"), true))
            assertNull(db.archive().editorBackup(app, member.copy(pair = member.pair.copy(id = "else")), true))

            // 接收失败保留加密原件。重试成功后上传任务独占副本，页面销毁不得回收它。
            var received: File? = null
            `when`(transfers.enqueueDurably(eq(member) ?: member, anyList<MediaTransfer>()))
                .thenThrow(IllegalStateException()).thenAnswer { invocation ->
                    val jobs = invocation.getArgument<List<MediaTransfer>>(1)
                    received = File(requireNotNull(Uri.parse(jobs.single().parts.single().pick.uri).path))
                    Unit
                }
            // 输入后立即发送，队列拒绝时即使离页也必须保留防抖窗口内的文字。
            val latest = edited + " 刚输入"
            reopened.accept(Intent.Type(latest))
            reopened.accept(Intent.Send())
            runCurrent()
            assertEquals(latest, reopened.draft.value)
            assertEquals(latest.replace("[图片1]", ""), db.archive().editorBackup(app, member, false)?.text)
            assertTrue(File(app.filesDir, "chat-drafts/${member.key}").listFiles().isNullOrEmpty())
            assertTrue(db.archive().read(member.key, "chat.editor") != null)
            store.clear()
            runCurrent()
            val retry = open()
            assertEquals(latest, retry.draft.value)
            retry.accept(Intent.Send())
            runCurrent()
            assertEquals("", retry.draft.value)
            assertNull(db.archive().read(member.key, "chat.editor"))
            store.clear()
            runCurrent()
            assertEquals(listOf<Byte>(1, 2, 3, 4), requireNotNull(received).readBytes().toList())

            // 再打开旧版正文和图，迁移只处理当前草稿拥有的文件。
            val old = File(app.filesDir, "chat-drafts/${member.key}/${messageKey()}.bin")
            old.writeBytes(byteArrayOf(5, 6))
            val pick = MediaPick(Uri.fromFile(old).toString(), "旧图", "image/jpeg", "image")
            val legacy = """{"text":"旧稿 [图片1]","images":[{"token":"[图片1]","path":"${old.path}","pick":${codec.encodeToString(pick)}}]}"""
            val prefs = app.getSharedPreferences("loomi_chat_drafts", 0)
            prefs.edit().putString(member.key, legacy).apply()
            val migrated = open()
            assertEquals("旧稿 [图片1]", migrated.draft.value)
            assertFalse(prefs.contains(member.key))
            assertFalse(old.exists())
            assertTrue(requireNotNull(received).exists())
            assertEquals(listOf<Byte>(5, 6), migrated.state.value.draftImages.single().localFile.readBytes().toList())
        }
    }

    /** 旧草稿损坏时提供明确的重试和清除入口，不能永久锁死输入。 */
    @Test fun unreadableLegacyDraftCanBeRetriedOrDiscarded(): Unit = runTest(main) {
        withEditor { app, db, member, _, store, open ->
            val prefs = app.getSharedPreferences("loomi_chat_drafts", 0)
            prefs.edit().putString(member.key, "{").apply()
            val vm = open()
            assertTrue(vm.state.value.draftUnavailable)
            assertEquals("{", prefs.getString(member.key, null))
            prefs.edit().putString(member.key, """{"text":"旧稿","images":[]}""").apply()
            vm.accept(Intent.ReloadDraft(false))
            runCurrent()
            assertFalse(vm.state.value.draftUnavailable)
            assertEquals("旧稿", vm.draft.value)
            store.clear()
            runCurrent()
            db.archive().put(Snapshot(member.key, "chat.editor", "{"))
            db.archive().put(Snapshot(member.key, "chat-editor/image/0", "AA=="))
            db.archive().put(Snapshot(member.key, "chat.restored", "保留"))
            val broken = open()
            assertTrue(broken.state.value.draftUnavailable)
            broken.accept(Intent.ReloadDraft(true))
            runCurrent()
            assertFalse(broken.state.value.draftUnavailable)
            assertNull(db.archive().read(member.key, "chat-editor/image/0"))
            assertEquals("保留", db.archive().read(member.key, "chat.restored"))
            broken.accept(Intent.Type("重新输入"))
            assertEquals("重新输入", broken.draft.value)
        }
    }

    /** Picker confirmation must persist a private copy and placeholder before any upload occurs. */
    @Test fun insertingPickerImageCreatesDraftWithoutUploading(): Unit = runTest(main) {
        val app = RuntimeEnvironment.getApplication() as Application
        val source = File(app.cacheDir, "synthetic-picker.png").apply { writeBytes(byteArrayOf(1, 2, 3, 4)) }
        val uri = Uri.parse("content://test.inline/image/1")
        val provider = object : ContentProvider() {
            override fun onCreate(): Boolean = true
            override fun getType(uri: Uri): String = "image/png"
            override fun query(uri: Uri, projection: Array<out String>?, selection: String?,
                selectionArgs: Array<out String>?, sortOrder: String?): Cursor? = null
            override fun insert(uri: Uri, values: ContentValues?): Uri? = null
            override fun delete(uri: Uri, selection: String?, selectionArgs: Array<out String>?): Int = 0
            override fun update(uri: Uri, values: ContentValues?, selection: String?, selectionArgs: Array<out String>?): Int = 0
            override fun openFile(uri: Uri, mode: String): ParcelFileDescriptor =
                ParcelFileDescriptor.open(source, ParcelFileDescriptor.MODE_READ_ONLY)
        }
        provider.attachInfo(app, ProviderInfo().apply { authority = "test.inline" })
        ShadowContentResolver.registerProviderInternal("test.inline", provider)

        val db = Room.inMemoryDatabaseBuilder(app, LoomiDatabase::class.java)
            .allowMainThreadQueries().setQueryCoroutineContext(main).build()
        val storage = mock(Storage::class.java)
        `when`(storage.open()).thenReturn(db)
        val api = mock(Api::class.java)
        `when`(api.events).thenReturn(MutableSharedFlow())
        `when`(api.sessions).thenReturn(flowOf(Session(User("me", gender = "female"), "sid", "", "", 0)))
        `when`(api.couple()).thenReturn(Couple("pair", status = "active", partnerId = "other"))
        `when`(api.cardOnline).thenReturn(flowOf(false))
        `when`(api.messageReactions()).thenReturn(emptyList())
        `when`(api.cowatch()).thenReturn(emptyList())
        val sync = Sync(api, storage, app, main)
        val member = sync.refresh()
        val transfers = mock(MediaTransfers::class.java)
        `when`(transfers.tasks).thenReturn(MutableStateFlow(emptyList()))
        val vm = ChatViewModel(api, sync, mock(Calls::class.java), app, main, transfers, ChatBillAdapter)
        val store = ViewModelStore().apply { put("chat", vm) }
        val effects = mutableListOf<String>()
        backgroundScope.launch(UnconfinedTestDispatcher(testScheduler)) { vm.effects.collect { effects.add(it) } }
        try {
            runCurrent()
            effects.clear()
            vm.accept(Intent.InsertImages(listOf(MediaPick(uri.toString(), "sample.png", "image/png", "image", 4))))
            runCurrent()
            assertTrue("Unexpected draft effects: $effects", effects.isEmpty())
            val image = vm.state.value.draftImages.single()
            assertTrue(image.token in vm.draft.value)
            assertEquals(source.readBytes().toList(), image.localFile.readBytes().toList())
            assertEquals("file", Uri.parse(image.pick?.uri).scheme)
            assertFalse(vm.state.value.preparingImages)
            assertFalse(app.getSharedPreferences("loomi_chat_drafts", 0).contains(member.key))
            assertTrue(db.archive().read(member.key, "chat.editor") != null)
            assertTrue(mockingDetails(transfers).invocations.none { it.method.name.startsWith("enqueue") })

            // Leaving and reopening the composer restores the private copy and its placeholder.
            val text = vm.draft.value
            store.clear()
            val restored = ChatViewModel(api, sync, mock(Calls::class.java), app, main, transfers, ChatBillAdapter)
            store.put("restored", restored)
            runCurrent()
            assertEquals(text, restored.draft.value)
            val recovered = restored.state.value.draftImages.single()
            assertEquals(image.token, recovered.token)
            assertEquals(source.readBytes().toList(), recovered.localFile.readBytes().toList())
            restored.accept(Intent.ClearDraft)
            runCurrent()
            assertNull(db.archive().read(member.key, "chat.editor"))
            assertFalse(recovered.localFile.exists())
        } finally {
            store.clear()
            runCurrent()
            db.close()
        }
    }
}
