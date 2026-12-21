package com.anki.loomi

import android.app.Application
import android.net.Uri
import java.io.File
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
import androidx.room.Room
import com.anki.loomi.database.LoomiDatabase
import com.anki.loomi.database.Storage
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
import kotlin.coroutines.resume
import com.anki.loomi.database.ArchiveDao
import com.anki.loomi.finance.FinanceViewModel
import com.anki.loomi.finance.Form
import com.anki.loomi.finance.Intent as Ledger
import com.anki.loomi.finance.ReceiptPhase
import com.anki.loomi.model.*
import com.anki.loomi.network.Api
import com.anki.loomi.plaza.Intent as Plaza
import com.anki.loomi.plaza.PlazaTab
import com.anki.loomi.plaza.PlazaViewModel
import com.anki.loomi.sync.Sync
import com.anki.loomi.sync.MediaCache
import com.anki.loomi.sync.DownloadFolder
import com.anki.loomi.sync.LedgerRead
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.*
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** 用受控调度器模拟迟到的系统选择器回调和单个分区断网。 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ClientRecoveryTest {
    private val main = StandardTestDispatcher()
    private val api = mock(Api::class.java)
    private val sync = mock(Sync::class.java)
    private val app = RuntimeEnvironment.getApplication()

    @Before fun setup() {
        Dispatchers.setMain(main)
        `when`(sync.member).thenReturn(MutableStateFlow(Membership("a", Couple("pair", status = "active"))))
        `when`(api.events).thenReturn(MutableSharedFlow())
    }

    @After fun finish() = Dispatchers.resetMain()

    @Test fun previousPickerCannotAttachToNextRecord(): Unit = runTest(main) {
        val archive = mock(ArchiveDao::class.java)
        `when`(sync.archive()).thenReturn(archive)
        `when`(sync.beginLedgerRead("a/pair")).thenReturn(mock(LedgerRead::class.java))
        `when`(archive.savedReceipts("a/pair")).thenReturn(emptyList())
        `when`(api.accounts()).thenReturn(emptyList())
        `when`(api.transactions()).thenReturn(emptyList())
        val vm = FinanceViewModel(api, sync, app, main)
        runCurrent()
        assertTrue(vm.state.value.loaded)
        vm.accept(Ledger.BeginRecord(Form(source = "a")))
        val id = vm.state.value.draftId
        val uri = Uri.parse("content://test/image")
        vm.accept(Ledger.AttachReceipt(uri, id))
        assertEquals(ReceiptPhase.Uploading, vm.state.value.receipt)
        vm.accept(Ledger.Record)
        assertFalse(vm.state.value.saving)
        vm.accept(Ledger.CancelRecord)
        vm.accept(Ledger.BeginRecord(Form(source = "b")))
        vm.accept(Ledger.AttachReceipt(uri, id))
        runCurrent()
        assertEquals(ReceiptPhase.Empty, vm.state.value.receipt)
        assertEquals(Form(source = "b"), vm.state.value.form)
        vm.viewModelScope.cancel()
    }

    /** 上传成功不代表已提交。清空、更换、弃稿和窗口销毁应回收各自的唯一暂存文件。 */
    @Test fun uploadedReceiptStaysPrivateOnlyWhileDraftLives(): Unit = runTest(main) {
        val session = Session(User("a"), "session", "", "", 0)
        val sessions = MutableStateFlow<Session?>(session)
        `when`(api.sessions).thenReturn(sessions)
        val archive = mock(ArchiveDao::class.java)
        `when`(sync.archive()).thenReturn(archive)
        `when`(sync.beginLedgerRead("a/pair")).thenReturn(mock(LedgerRead::class.java))
        `when`(archive.savedReceipts("a/pair")).thenReturn(emptyList())
        `when`(api.accounts()).thenReturn(listOf(Account("cash", ownerUserId = "a", poolType = "personal")))
        `when`(api.transactions()).thenReturn(emptyList())
        `when`(api.upload(any(File::class.java) ?: File("unused"))).thenReturn(Media("proof"))
        val store = ViewModelStore()
        val vm = FinanceViewModel(api, sync, app, main)
        store.put("ledger", vm)
        val original = File(app.filesDir, "user.jpg").apply { writeText("user photo") }
        fun attach(): File {
            vm.accept(Ledger.AttachReceipt(Uri.fromFile(original), vm.state.value.draftId))
            runCurrent()
            assertEquals(ReceiptPhase.Ready, vm.state.value.receipt)
            val file = vm.state.value.media.getValue("proof")
            assertEquals(File(app.cacheDir, "receipt-drafts/a/pair"), file.parentFile)
            assertEquals("user photo", file.readText())
            return file
        }
        try {
            runCurrent()
            vm.accept(Ledger.BeginRecord(Form(source = "cash", amount = "1")))
            val first = attach()
            val second = attach()
            assertFalse(first.exists())
            vm.accept(Ledger.ClearReceipt)
            runCurrent()
            assertFalse(second.exists())
            assertFalse("proof" in vm.state.value.media)
            val third = attach()
            vm.accept(Ledger.CancelRecord)
            runCurrent()
            assertFalse(third.exists())
            vm.accept(Ledger.BeginRecord(Form(source = "cash", amount = "1")))
            val fourth = attach()
            val request = TransactionInput("cash", "", "expense", 100, receiptMediaId = "proof")
            `when`(api.transact(request)).thenThrow(IllegalStateException()).thenReturn(Transaction("tx"))
            val cache = mock(MediaCache::class.java)
            `when`(sync.cache).thenReturn(cache)
            val saved = File(app.cacheDir, "media-downloads/a/pair/finance-receipts/proof.bin")
            `when`(cache.confirmed(sync.member.value, DownloadFolder.Receipt, "proof", fourth)).thenAnswer {
                saved.apply { parentFile!!.mkdirs(); writeText("saved") }
            }
            vm.accept(Ledger.Record)
            runCurrent()
            assertTrue(fourth.isFile)
            assertEquals(ReceiptPhase.Ready, vm.state.value.receipt)
            vm.accept(Ledger.Record)
            runCurrent()
            assertFalse(fourth.exists())
            assertEquals(saved, vm.state.value.media["proof"])
            saved.delete()
            val logout = attach()
            sessions.value = null
            runCurrent()
            assertFalse(logout.exists())
            sessions.value = session
            val last = attach()
            store.clear()
            runCurrent()
            assertFalse(last.exists())
            assertTrue(original.isFile)
        } finally {
            store.clear()
            original.delete()
        }
    }

    /** 返回广场不能因为列表重新绑定就下载全部刚删除的图片。 */
    @Test fun plazaOnlyFetchesVisiblePosts(): Unit = runTest(main) {
        val archive = mock(ArchiveDao::class.java)
        val cache = mock(MediaCache::class.java)
        `when`(sync.archive()).thenReturn(archive)
        `when`(sync.cache).thenReturn(cache)
        val files = listOf("visible", "below").associateWith { File(app.cacheDir, "$it.bin") }
        val posts = files.keys.map { Post(id = it, mediaIdsJson = codec.encodeToString(listOf(it))) }
        `when`(api.posts()).thenReturn(posts)
        `when`(sync.savePlaza(sync.member.value.key, null, posts, emptyList())).thenReturn(true)
        `when`(api.albums()).thenReturn(emptyList())
        `when`(api.guestbook()).thenReturn(emptyList())
        for ((id, file) in files) {
            `when`(api.reactions(id)).thenReturn(emptyList())
            `when`(cache.download(sync.member.value, DownloadFolder.Plaza, id)).thenAnswer {
                file.apply { writeText(id) }
            }
        }
        val vm = PlazaViewModel(api, sync, app, main)
        try {
            runCurrent()
            assertTrue(vm.state.value.media.isEmpty())
            vm.accept(Plaza.VisibleMedia(listOf("visible")))
            runCurrent()
            val visible = files.getValue("visible")
            assertEquals("visible", visible.readText())
            assertTrue(visible.delete())
            vm.accept(Plaza.VisibleMedia(listOf("visible")))
            runCurrent()
            assertEquals("visible", visible.readText())
            assertFalse(files.getValue("below").exists())
        } finally {
            vm.viewModelScope.cancel()
            files.values.forEach(File::delete)
        }
    }

    /** 删除已确认后，即使后续刷新离线，全屏页也不能从旧列表取得授权。 */
    @Test fun deletedGallerySourcesStayRemovedWhenRefreshFails(): Unit = runTest(main) {
        val archive = mock(ArchiveDao::class.java)
        `when`(sync.archive()).thenReturn(archive)
        val photo = PlazaAlbumPhoto("photo", "album", mediaId = "image")
        val post = Post(id = "post", mediaIdsJson = """["other"]""")
        `when`(sync.savePlaza(sync.member.value.key, null, listOf(post), emptyList())).thenReturn(true)
        `when`(api.posts()).thenReturn(listOf(post)).thenThrow(IllegalStateException())
        `when`(api.reactions("post")).thenReturn(emptyList())
        `when`(api.albums()).thenReturn(listOf(PlazaAlbum("album", coverMediaId = "image", photoCount = 1)))
            .thenThrow(IllegalStateException())
        `when`(api.albumPhotos("album")).thenReturn(listOf(photo)).thenThrow(IllegalStateException())
        `when`(api.guestbook()).thenReturn(emptyList())
        val vm = PlazaViewModel(api, sync, app, main)
        try {
            runCurrent()
            vm.accept(Plaza.OpenAlbum("album"))
            runCurrent()
            assertEquals(listOf(photo), vm.state.value.albumPhotos["album"])
            assertEquals(post, vm.state.value.threads.single().post)
            vm.accept(Plaza.DeleteAlbumPhoto("album", "photo"))
            runCurrent()
            vm.accept(Plaza.DeletePost("post"))
            runCurrent()
            assertTrue(vm.state.value.albumPhotos["album"].orEmpty().isEmpty())
            assertEquals(PlazaAlbum("album"), vm.state.value.albums.single())
            assertTrue(vm.state.value.threads.isEmpty())
        } finally {
            vm.viewModelScope.cancel()
        }
    }

    /** 同步尚未完成时删除，用原数据库离线重建页面，照片墙和回复都不能恢复旧授权。 */
    @Test fun deletedPostStaysRemovedAfterOfflineRestart(): Unit = runTest(main) {
        val name = "plaza-${messageKey()}.db"
        fun open(): LoomiDatabase = Room.databaseBuilder(app, LoomiDatabase::class.java, name)
            .allowMainThreadQueries().setQueryCoroutineContext(main).build()
        var db = open()
        val archive = db.archive()
        val storage = mock(Storage::class.java)
        `when`(storage.open()).thenReturn(db)
        `when`(api.sessions).thenReturn(flowOf(Session(User("a", gender = "female"), "sid", "", "", 0)))
        `when`(api.couple()).thenReturn(Couple("pair", status = "active"))
        val sync = Sync(api, storage, app, main)
        val key = sync.refresh().key
        val removed = Post(id = "old", mediaIdsJson = """["image"]""")
        val kept = Post(id = "kept")
        val reply = Reaction(id = "reply", postId = kept.id)
        val revision = archive.plazaRevision(key)
        assertTrue(archive.savePlaza(key, revision, listOf(removed, kept), listOf(Reaction(postId = removed.id), reply)))
        archive.savePosts("other/pair", listOf(removed))
        `when`(api.albums()).thenReturn(emptyList())
        `when`(api.guestbook()).thenReturn(emptyList())
        lateinit var late: Continuation<List<Post>>
        `when`(api.posts()).thenAnswer { call ->
            @Suppress("UNCHECKED_CAST")
            late = call.rawArguments.last() as Continuation<List<Post>>
            COROUTINE_SUSPENDED
        }.thenThrow(IllegalStateException())
        val vm = PlazaViewModel(api, sync, app, main)
        try {
            runCurrent()
            assertEquals(listOf(removed, kept), vm.state.value.threads.map { it.post })
            vm.accept(Plaza.DeletePost(removed.id))
            runCurrent()
            late.resume(listOf(removed, kept))
            runCurrent()
            assertEquals(listOf(kept), vm.state.value.threads.map { it.post })
            assertFalse(vm.state.value.loaded)
            assertTrue(PlazaTab.Feed in vm.state.value.failures)
            vm.viewModelScope.cancel()
            db.close()
            db = open()
            val reopened = db.archive()
            assertFalse(reopened.savePlaza(key, revision, listOf(removed, kept), emptyList()))
            `when`(storage.open()).thenReturn(db)
            val restarted = PlazaViewModel(api, sync, app, main)
            try {
                runCurrent()
                assertEquals(listOf(kept), restarted.state.value.threads.map { it.post })
                assertEquals(listOf(reply), reopened.reactions(key))
                assertEquals(listOf(removed), reopened.posts("other/pair"))
            } finally {
                restarted.viewModelScope.cancel()
            }
        } finally {
            vm.viewModelScope.cancel()
            db.close()
            app.deleteDatabase(name)
        }
    }

    /** 首次列表返回前允许新建。模拟其他分区正常完成，只控制相册响应顺序。 */
    private suspend fun prepareAlbumList(): Unit {
        val archive = mock(ArchiveDao::class.java)
        `when`(sync.archive()).thenReturn(archive)
        `when`(sync.savePlaza(sync.member.value.key, null, emptyList(), emptyList())).thenReturn(true)
        `when`(api.posts()).thenReturn(emptyList())
        `when`(api.guestbook()).thenReturn(emptyList())
    }

    /** 首次摘要只包含首次创建的相册时，第二次创建也应保留，旧相册不能丢失。 */
    @Test fun creatingAlbumsDuringInitialLoadMergesById(): Unit = runTest(main) {
        prepareAlbumList()
        val existing = PlazaAlbum("existing", coverMediaId = "cover", photoCount = 3)
        val first = PlazaAlbum("first", name = "旅行")
        val second = PlazaAlbum("second", name = "纪念")
        `when`(api.createAlbum(PlazaAlbumInput(first.name))).thenReturn(first)
        `when`(api.createAlbum(PlazaAlbumInput(second.name))).thenReturn(second)
        lateinit var pending: Continuation<List<PlazaAlbum>>
        `when`(api.albums()).thenAnswer { call ->
            @Suppress("UNCHECKED_CAST")
            pending = call.rawArguments.last() as Continuation<List<PlazaAlbum>>
            COROUTINE_SUSPENDED
        }
        val vm = PlazaViewModel(api, sync, app, main)
        try {
            runCurrent()
            vm.accept(Plaza.CreateAlbum(first.name, ""))
            runCurrent()
            vm.accept(Plaza.OpenAlbum(null))
            vm.accept(Plaza.CreateAlbum(second.name, ""))
            runCurrent()
            assertEquals(second.id, vm.state.value.selectedAlbumId)
            pending.resume(listOf(first, existing))
            runCurrent()
            assertEquals(listOf(second, first, existing), vm.state.value.albums)
            assertEquals(second.id, vm.state.value.selectedAlbumId)
            assertFalse(PlazaTab.Albums in vm.state.value.failures)
        } finally {
            vm.viewModelScope.cancel()
        }
    }

    /** 首次列表迟到时可补回其他相册，但不得恢复刚刚创建又删除的相册。 */
    @Test fun creatingAlbumThenDeletingItKeepsOnlyExistingAlbums(): Unit = runTest(main) {
        prepareAlbumList()
        val existing = PlazaAlbum("existing")
        val created = PlazaAlbum("new", name = "旅行")
        `when`(api.createAlbum(PlazaAlbumInput(created.name))).thenReturn(created)
        `when`(api.deleteAlbum(created.id)).thenReturn(Accepted(ok = true))
        lateinit var pending: Continuation<List<PlazaAlbum>>
        `when`(api.albums()).thenAnswer { call ->
            @Suppress("UNCHECKED_CAST")
            pending = call.rawArguments.last() as Continuation<List<PlazaAlbum>>
            COROUTINE_SUSPENDED
        }
        val vm = PlazaViewModel(api, sync, app, main)
        try {
            runCurrent()
            vm.accept(Plaza.CreateAlbum(created.name, ""))
            runCurrent()
            assertEquals(created.id, vm.state.value.selectedAlbumId)
            vm.accept(Plaza.DeleteAlbum(created.id))
            runCurrent()
            pending.resume(listOf(created, existing))
            runCurrent()
            assertEquals(listOf(existing), vm.state.value.albums)
            assertNull(vm.state.value.selectedAlbumId)
        } finally {
            vm.viewModelScope.cancel()
        }
    }

    /** 新建响应晚于包含该相册的列表时，同一编号只展示一次。 */
    @Test fun creatingAlbumAlreadyInSummaryDoesNotDuplicateIt(): Unit = runTest(main) {
        prepareAlbumList()
        val created = PlazaAlbum("new", name = "旅行")
        val existing = PlazaAlbum("existing")
        lateinit var pending: Continuation<PlazaAlbum>
        `when`(api.createAlbum(PlazaAlbumInput(created.name))).thenAnswer { call ->
            @Suppress("UNCHECKED_CAST")
            pending = call.rawArguments.last() as Continuation<PlazaAlbum>
            COROUTINE_SUSPENDED
        }
        `when`(api.albums()).thenReturn(listOf(created, existing))
        val vm = PlazaViewModel(api, sync, app, main)
        try {
            vm.accept(Plaza.CreateAlbum(created.name, ""))
            runCurrent()
            assertEquals(listOf(created, existing), vm.state.value.albums)
            pending.resume(created)
            runCurrent()
            assertEquals(listOf(created, existing), vm.state.value.albums)
            assertEquals(created.id, vm.state.value.selectedAlbumId)
        } finally {
            vm.viewModelScope.cancel()
        }
    }

    /** 摘要先带回新相册，删除确认后迟到的创建响应不能恢复或选中它。 */
    @Test fun lateCreateCannotRestoreDeletedAlbum(): Unit = runTest(main) {
        prepareAlbumList()
        val created = PlazaAlbum("new", name = "旅行")
        val existing = PlazaAlbum("existing")
        lateinit var pending: Continuation<PlazaAlbum>
        `when`(api.createAlbum(PlazaAlbumInput(created.name))).thenAnswer { call ->
            @Suppress("UNCHECKED_CAST")
            pending = call.rawArguments.last() as Continuation<PlazaAlbum>
            COROUTINE_SUSPENDED
        }
        `when`(api.albums()).thenReturn(listOf(created, existing))
        `when`(api.deleteAlbum(created.id)).thenReturn(Accepted(ok = true))
        val vm = PlazaViewModel(api, sync, app, main)
        try {
            vm.accept(Plaza.CreateAlbum(created.name, ""))
            runCurrent()
            assertEquals(listOf(created, existing), vm.state.value.albums)
            vm.accept(Plaza.DeleteAlbum(created.id))
            runCurrent()
            assertEquals(listOf(existing), vm.state.value.albums)
            pending.resume(created)
            runCurrent()
            assertEquals(listOf(existing), vm.state.value.albums)
            assertNull(vm.state.value.selectedAlbumId)
        } finally {
            vm.viewModelScope.cancel()
        }
    }

    /** 删除封面后快速退出并重进。浏览只更新照片，仍需接收稍后返回的相册摘要。 */
    @Test fun reopeningAlbumKeepsPendingCoverUpdate(): Unit = runTest(main) {
        val album = PlazaAlbum("album", coverMediaId = "one", photoCount = 2)
        val first = PlazaAlbumPhoto("A", album.id, mediaId = "one")
        val keep = PlazaAlbumPhoto("B", album.id, mediaId = "two")
        val added = PlazaAlbumPhoto("C", album.id, mediaId = "three")
        val latest = PlazaAlbumPhoto("D", album.id, mediaId = "four")
        val archive = mock(ArchiveDao::class.java)
        `when`(sync.archive()).thenReturn(archive)
        `when`(sync.savePlaza(sync.member.value.key, null, emptyList(), emptyList())).thenReturn(true)
        `when`(api.posts()).thenReturn(emptyList())
        `when`(api.guestbook()).thenReturn(emptyList())
        `when`(api.albumPhotos(album.id)).thenReturn(listOf(first, keep))
            .thenReturn(listOf(keep)).thenReturn(listOf(latest, added, keep))
        lateinit var pending: Continuation<List<PlazaAlbum>>
        `when`(api.albums()).thenReturn(listOf(album)).thenAnswer { call ->
            @Suppress("UNCHECKED_CAST")
            pending = call.rawArguments.last() as Continuation<List<PlazaAlbum>>
            COROUTINE_SUSPENDED
        }
        val vm = PlazaViewModel(api, sync, app, main)
        try {
            runCurrent()
            vm.accept(Plaza.OpenAlbum(album.id))
            runCurrent()
            vm.accept(Plaza.DeleteAlbumPhoto(album.id, first.id))
            runCurrent()
            vm.accept(Plaza.OpenAlbum(null))
            val waiting = vm.state.value.albums.single()
            vm.accept(Plaza.OpenAlbum(album.id))
            runCurrent()
            val refreshed = album.copy(coverMediaId = "four", photoCount = 3)
            pending.resume(listOf(refreshed))
            runCurrent()
            assertEquals(refreshed, vm.state.value.albums.single())
            assertEquals(listOf(latest, added, keep), vm.state.value.albumPhotos[album.id])
            assertNotEquals(first.mediaId, waiting.coverMediaId)
            assertEquals(1, waiting.photoCount)
        } finally {
            vm.viewModelScope.cancel()
        }
    }

    /** 删除 A 后的查询先看到 B，等相册详情回来时 B 也已删除且刷新失败。 */
    @Test fun deletedAlbumPhotoCannotReturnWithEarlierAlbumResponse(): Unit = runTest(main) {
        val album = PlazaAlbum("album", coverMediaId = "one", photoCount = 3)
        val first = PlazaAlbumPhoto("A", album.id, mediaId = "one")
        val second = PlazaAlbumPhoto("B", album.id, mediaId = "two")
        val keep = PlazaAlbumPhoto("C", album.id, mediaId = "three")
        val archive = mock(ArchiveDao::class.java)
        `when`(sync.archive()).thenReturn(archive)
        `when`(sync.savePlaza(sync.member.value.key, null, emptyList(), emptyList())).thenReturn(true)
        `when`(api.posts()).thenReturn(emptyList())
        `when`(api.guestbook()).thenReturn(emptyList())
        `when`(api.albumPhotos(album.id)).thenReturn(listOf(first, second, keep))
            .thenReturn(listOf(second, keep)).thenThrow(IllegalStateException())
        lateinit var late: Continuation<List<PlazaAlbum>>
        `when`(api.albums()).thenReturn(listOf(album)).thenAnswer { call ->
            @Suppress("UNCHECKED_CAST")
            late = call.rawArguments.last() as Continuation<List<PlazaAlbum>>
            COROUTINE_SUSPENDED
        }
        val vm = PlazaViewModel(api, sync, app, main)
        try {
            runCurrent()
            vm.accept(Plaza.OpenAlbum(album.id))
            runCurrent()
            vm.accept(Plaza.DeleteAlbumPhoto(album.id, first.id))
            runCurrent()
            assertEquals(listOf(second, keep), vm.state.value.albumPhotos[album.id])
            vm.accept(Plaza.DeleteAlbumPhoto(album.id, second.id))
            runCurrent()
            assertEquals(listOf(keep), vm.state.value.albumPhotos[album.id])
            late.resume(listOf(album.copy(coverMediaId = "two", photoCount = 2)))
            runCurrent()
            assertEquals(listOf(keep), vm.state.value.albumPhotos[album.id])
            assertEquals(album.copy(coverMediaId = "three", photoCount = 1), vm.state.value.albums.single())
        } finally {
            vm.viewModelScope.cancel()
        }
    }

    @Test fun partialPlazaFailurePreservesLastSuccessfulAlbums(): Unit = runTest(main) {
        val archive = mock(ArchiveDao::class.java)
        `when`(sync.archive()).thenReturn(archive)
        `when`(sync.savePlaza(sync.member.value.key, null, emptyList(), emptyList())).thenReturn(true)
        `when`(api.posts()).thenReturn(emptyList())
        val albums = listOf(PlazaAlbum("first"))
        val entries = listOf(GuestbookEntry("new"))
        `when`(api.albums()).thenReturn(albums).thenThrow(IllegalStateException()).thenReturn(emptyList())
        `when`(api.guestbook()).thenReturn(emptyList()).thenReturn(entries)
        val vm = PlazaViewModel(api, sync, app, main)
        runCurrent()
        assertEquals(albums, vm.state.value.albums)
        vm.accept(Plaza.Reload)
        runCurrent()
        assertEquals(albums, vm.state.value.albums)
        assertEquals(entries, vm.state.value.guestbook)
        assertEquals(setOf(PlazaTab.Albums), vm.state.value.failures)
        vm.accept(Plaza.Reload)
        runCurrent()
        assertTrue(vm.state.value.failures.isEmpty())
        assertTrue(vm.state.value.albums.isEmpty())
        vm.viewModelScope.cancel()
    }
}
