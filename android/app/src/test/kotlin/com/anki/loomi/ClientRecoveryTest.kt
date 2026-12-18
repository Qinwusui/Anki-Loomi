package com.anki.loomi

import android.app.Application
import android.net.Uri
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
