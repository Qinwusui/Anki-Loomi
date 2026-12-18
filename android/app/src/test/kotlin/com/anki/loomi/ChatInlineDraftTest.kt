package com.anki.loomi

import android.app.Application
import com.anki.loomi.finance.ChatBillAdapter
import android.content.ContentProvider
import android.content.ContentValues
import android.content.pm.ProviderInfo
import android.database.Cursor
import android.net.Uri
import android.os.ParcelFileDescriptor
import androidx.lifecycle.ViewModelStore
import com.anki.loomi.chat.ChatViewModel
import com.anki.loomi.chat.Intent
import com.anki.loomi.database.TimelineDao
import com.anki.loomi.model.Couple
import com.anki.loomi.model.MediaPick
import com.anki.loomi.model.Membership
import com.anki.loomi.network.Api
import com.anki.loomi.sync.MediaTransfers
import com.anki.loomi.sync.Sync
import com.anki.loomi.sync.Reading
import com.anki.loomi.webrtc.Calls
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import kotlinx.coroutines.test.setMain
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.mockito.Mockito.mockingDetails
import org.mockito.Mockito.`when`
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

        val member = Membership("me", Couple("pair", status = "active", partnerId = "other"))
        val api = mock(Api::class.java)
        `when`(api.events).thenReturn(MutableSharedFlow())
        `when`(api.sessions).thenReturn(flowOf(null))
        `when`(api.cardOnline).thenReturn(flowOf(false))
        `when`(api.messageReactions()).thenReturn(emptyList())
        `when`(api.cowatch()).thenReturn(emptyList())
        val sync = mock(Sync::class.java)
        `when`(sync.member).thenReturn(MutableStateFlow(member))
        `when`(sync.focus).thenReturn(MutableStateFlow(emptyList()))
        `when`(sync.reading).thenReturn(MutableStateFlow(Reading(owner = member.key)))
        `when`(sync.refresh()).thenReturn(member)
        val timeline = mock(TimelineDao::class.java)
        `when`(sync.timeline()).thenReturn(timeline)
        `when`(timeline.messagesPaged(member.key, 60)).thenReturn(flowOf(emptyList()))
        `when`(timeline.pending(member.key)).thenReturn(flowOf(emptyList()))
        `when`(timeline.messageCount(member.key)).thenReturn(flowOf(0))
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
            assertTrue(app.getSharedPreferences("loomi_chat_drafts", 0).contains(member.key))
            assertTrue(mockingDetails(transfers).invocations.none { it.method.name.startsWith("enqueue") })

            // Leaving and reopening the composer restores the private copy and its placeholder.
            val text = vm.draft.value
            store.clear()
            val restored = ChatViewModel(api, sync, mock(Calls::class.java), app, main, transfers, ChatBillAdapter)
            store.put("restored", restored)
            runCurrent()
            assertEquals(text, restored.draft.value)
            assertEquals(image, restored.state.value.draftImages.single())
            assertTrue(restored.state.value.draftImages.single().localFile.isFile)
        } finally {
            store.clear()
        }
    }
}
