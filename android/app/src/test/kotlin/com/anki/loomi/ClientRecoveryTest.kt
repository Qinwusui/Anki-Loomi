package com.anki.loomi

import android.app.Application
import android.net.Uri
import java.io.File
import androidx.lifecycle.ViewModelStore
import androidx.lifecycle.viewModelScope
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
        `when`(sync.archive()).thenReturn(mock(ArchiveDao::class.java))
        val photo = PlazaAlbumPhoto("photo", "album", mediaId = "image")
        val post = Post(id = "post", mediaIdsJson = """["other"]""")
        `when`(api.posts()).thenReturn(listOf(post)).thenThrow(IllegalStateException())
        `when`(api.reactions("post")).thenReturn(emptyList())
        `when`(api.albums()).thenReturn(listOf(PlazaAlbum("album")))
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
            assertTrue(vm.state.value.threads.isEmpty())
        } finally {
            vm.viewModelScope.cancel()
        }
    }

    @Test fun partialPlazaFailurePreservesLastSuccessfulAlbums(): Unit = runTest(main) {
        val archive = mock(ArchiveDao::class.java)
        `when`(sync.archive()).thenReturn(archive)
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
