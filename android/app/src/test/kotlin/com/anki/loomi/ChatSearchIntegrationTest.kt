package com.anki.loomi

import android.app.Application
import com.anki.loomi.finance.ChatBillAdapter
import androidx.lifecycle.ViewModelStore
import androidx.room.Room
import com.anki.loomi.chat.*
import com.anki.loomi.database.LoomiDatabase
import com.anki.loomi.database.TimelineDao
import kotlinx.coroutines.delay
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
import org.robolectric.annotation.SQLiteMode

/** 真实 Room 与 ChatViewModel 一起运行，虚拟时间推进查询、快速输入与撤回。 */
@OptIn(ExperimentalCoroutinesApi::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ChatSearchIntegrationTest {
    private val main = StandardTestDispatcher()
    @Before fun setup(): Unit = Dispatchers.setMain(main)
    @After fun tearDown(): Unit = Dispatchers.resetMain()

    @Test fun searchOlderPageLocateRequeryRecallAndSignOut(): Unit = runTest(main) {
        val app: Application = RuntimeEnvironment.getApplication()
        val db = Room.inMemoryDatabaseBuilder(app, LoomiDatabase::class.java).setQueryCoroutineContext(main).build()
        val store = ViewModelStore()
        try {
            val source = db.timeline()
            var stalled = false
            var broken = false
            var slow = false
            val timeline = object : TimelineDao by source {
                override suspend fun sequenceOf(owner: String, id: String): Long? {
                    if (broken) throw IllegalStateException("read")
                    if (slow) delay(700)
                    return source.sequenceOf(owner, id)
                }

                override suspend fun windowSize(owner: String, seq: Long): Int =
                    if (stalled) 0 else source.windowSize(owner, seq)
            }
            val member = Membership("me", Couple("pair", status = "active", partnerId = "other"))
            val rows = (1L..205L).map { id ->
                if (id == 3L) Message("m3", "pair", "me", "c3", 3, "quote", "reply", quoteMsgId = "m2")
                else Message("m$id", "pair", "other", "c$id", id, "text", if (id == 2L) "needle" else "new")
            }
            timeline.receive(member.key, rows)
            timeline.receive("else/pair", listOf(rows[1].copy(id = "wrong")))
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
            `when`(sync.member).thenReturn(MutableStateFlow(member))
            `when`(sync.duo).thenReturn(MutableStateFlow(FocusView()))
            `when`(sync.focus).thenReturn(MutableStateFlow(emptyList()))
            `when`(sync.reading).thenReturn(MutableStateFlow(Reading(owner = member.key)))
            `when`(sync.refresh()).thenReturn(member)
            `when`(sync.timeline()).thenReturn(timeline)
            val transfers = mock(MediaTransfers::class.java)
            `when`(transfers.tasks).thenReturn(MutableStateFlow(emptyList()))
            val vm = ChatViewModel(api, sync, mock(Calls::class.java), app, main, transfers, ChatBillAdapter)
            store.put("chat", vm)
            fun settle() {
                advanceTimeBy(400)
                runCurrent()
            }
            settle()
            assertFalse(vm.state.value.items.any { it.stableKey == "c2" })
            vm.accept(Intent.Search(true, "new"))
            advanceTimeBy(50)
            vm.accept(Intent.Search(true, "needle"))
            settle()
            assertEquals(listOf("m2"), vm.state.value.search.page.hits.map { it.id })
            assertFalse(vm.state.value.items.any { it.stableKey == "c2" })
            // 大窗口暂不可用时保留筛选，允许直接重试。
            stalled = true
            vm.accept(Intent.SearchResult("m2"))
            advanceTimeBy(5100)
            settle()
            assertTrue(vm.state.value.searching)
            assertEquals("needle", vm.state.value.search.filters.keyword)
            assertEquals("m2", vm.state.value.search.page.hits.single().id)
            assertNull(vm.state.value.jumpToMsgKey)
            stalled = false
            vm.accept(Intent.SearchResult("m2"))
            settle()
            assertEquals("c2", vm.state.value.jumpToMsgKey)
            assertFalse(vm.state.value.searching)
            vm.accept(Intent.Search(true, "new"))
            settle()
            assertEquals("m205", vm.state.value.search.page.hits.first().id)
            vm.accept(Intent.SearchPageChange(older = true))
            settle()
            assertEquals("m193", vm.state.value.search.page.hits.first().id)
            val earlier = vm.state.value.search
            broken = true
            vm.accept(Intent.SearchResult("m193"))
            settle()
            assertTrue(vm.state.value.searching)
            assertEquals(earlier, vm.state.value.search)
            broken = false
            vm.accept(Intent.SearchPageChange(older = false))
            settle()
            assertEquals("m205", vm.state.value.search.page.hits.first().id)
            slow = true
            vm.accept(Intent.SearchResult("m205"))
            runCurrent()
            vm.accept(Intent.Search(false))
            advanceTimeBy(800)
            runCurrent()
            assertNull(vm.state.value.jumpToMsgKey)
            assertEquals(0L, vm.state.value.targetSeq)
            vm.accept(Intent.Search(true, "new"))
            settle()
            vm.accept(Intent.SearchResult("m205"))
            runCurrent()
            vm.accept(Intent.FilterSearch(SearchFilters("needle", type = SearchType.Text)))
            advanceTimeBy(800)
            runCurrent()
            assertNull(vm.state.value.jumpToMsgKey)
            assertEquals("m2", vm.state.value.search.page.hits.single().id)
            vm.accept(Intent.SearchResult("m2"))
            runCurrent()
            // 搜索与长按预览并存时，撤回必须同时清空来源与预填输入。
            val ref = ChatSource("m2", 2)
            val book = CreationBook("needle", 1, emptyList(), emptyList(), emptyMap())
            `when`(sync.chatCreation(member.key, "one", ref, CreationChange.Load, ChatBillAdapter)).thenReturn(book)
            vm.accept(Intent.Create(CreationAction.Open(ref)))
            runCurrent()
            assertEquals("needle", vm.state.value.creation.form.title)
            timeline.markRecalled(member.key, "m2", 55)
            notices.emit(ChatNotice.Recall("pair", "m2", emptySet()))
            runCurrent()
            assertEquals(CreationView(), vm.state.value.creation)
            assertTrue(vm.state.value.search.page.hits.isEmpty())
            timeline.receive(member.key, listOf(rows[1]))
            advanceTimeBy(800)
            runCurrent()
            assertNull(vm.state.value.jumpToMsgKey)
            assertEquals(SearchFilters("needle", type = SearchType.Text), vm.state.value.search.filters)
            assertTrue(vm.state.value.search.page.hits.isEmpty())
            vm.accept(Intent.Search(true, "reply"))
            settle()
            val reply = vm.state.value.search.page.hits.single()
            assertEquals("m3", reply.id)
            assertEquals("reply", reply.preview)
            vm.accept(Intent.Search(true, "new"))
            vm.accept(Intent.Search(false))
            settle()
            assertEquals(SearchView(), vm.state.value.search)
            vm.accept(Intent.Search(true, "new"))
            settle()
            assertTrue(vm.state.value.search.page.hits.isNotEmpty())
            sessions.value = Session(User("other"), "two", "", "", 0)
            settle()
            assertFalse(vm.state.value.searching)
            assertEquals(SearchView(), vm.state.value.search)
        } finally {
            store.clear()
            db.close()
        }
    }
}
