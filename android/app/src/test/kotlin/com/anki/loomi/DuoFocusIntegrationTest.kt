package com.anki.loomi

import android.app.Application
import androidx.lifecycle.ViewModelStore
import androidx.room.Room
import com.anki.loomi.chat.*
import com.anki.loomi.database.*
import com.anki.loomi.finance.ChatBillAdapter
import com.anki.loomi.model.*
import com.anki.loomi.network.Api
import com.anki.loomi.sync.*
import com.anki.loomi.webrtc.Calls
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.*
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** Real chat intents, membership and Room writes. Simulate a lost reservation response before local save. */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class DuoFocusIntegrationTest {
    @Test fun recoverPrivateMarkAndRejectOldPair(): Unit = runTest {
        val main = StandardTestDispatcher(testScheduler)
        val app: Application = RuntimeEnvironment.getApplication()
        val db = Room.inMemoryDatabaseBuilder(app, LoomiDatabase::class.java)
            .allowMainThreadQueries().setQueryCoroutineContext(main).build()
        val store = ViewModelStore()
        Dispatchers.setMain(main)
        try {
            val storage = mock(Storage::class.java)
            `when`(storage.open()).thenReturn(db)
            val api = mock(Api::class.java)
            val auth = MutableStateFlow<Session?>(Session(User("me", gender = "female"), "one", "", "", 0))
            `when`(api.sessions).thenReturn(auth)
            `when`(api.events).thenReturn(MutableSharedFlow())
            `when`(api.cardOnline).thenReturn(flowOf(false))
            `when`(api.couple()).thenReturn(Couple("pair", status = "active", partnerId = "other"))
            `when`(api.messageReactions()).thenReturn(emptyList())
            `when`(api.cowatch()).thenReturn(emptyList())
            val sync = spy(Sync(api, storage, app, main))
            val member = sync.refresh()
            val habit = Habit("private", "me", HabitRule("本机", "UTC"), "1970-01-01")
            sync.editHabits(member.key, "one") { listOf(habit) }
            val end = FocusFinish("timer", 1000)
            val selection = requireNotNull(end.target("me", habit, 1200))
            val done = end.copy(local = selection.binding)
            val state = DuoState("pair", 1200, "key", emptyList(), DuoMode.Idle, "", finished = done)
            val snapshots = MutableStateFlow(FocusView(state, online = true))
            doReturn(snapshots).`when`(sync).duo
            doReturn(state).`when`(sync).duoFocus("one", DuoRequest("pair", DuoAction.Read))
            doReturn(state).`when`(sync).duoFocus("one", selection.command("pair"))
            val transfers = mock(MediaTransfers::class.java)
            `when`(transfers.tasks).thenReturn(MutableStateFlow(emptyList()))
            fun openChat(): ChatViewModel {
                val next = ChatViewModel(api, sync, mock(Calls::class.java), app, main, transfers, ChatBillAdapter)
                store.put("chat", next)
                advanceTimeBy(300)
                return next
            }
            var vm = openChat()
            fun act(action: FocusAction) {
                vm.accept(Intent.Duo(action))
                advanceTimeBy(300)
            }
            act(FocusAction.Preview("timer"))
            assertEquals(selection, vm.state.value.duo.targets?.single())
            assertTrue(sync.editHabits(member.key, "one") { it }.single().marks.isEmpty())
            act(FocusAction.Mark(selection))
            vm = openChat()
            assertFalse("completed private check-in must not reappear", vm.state.value.duo.visible)
            act(FocusAction.Preview("timer"))
            assertTrue(requireNotNull(vm.state.value.duo.targets).single().done)
            act(FocusAction.Mark(selection))
            assertEquals(1, sync.editHabits(member.key, "one") { it }.single().marks.size)
            snapshots.value = snapshots.value.copy(state = state.copy(finished = FocusFinish("next-timer", 1100)))
            advanceTimeBy(300)
            assertTrue(vm.state.value.duo.visible)
            act(FocusAction.Hide)
            vm = openChat()
            assertFalse("dismissed completion must not reappear", vm.state.value.duo.visible)
            assertEquals("next-timer", vm.state.value.duo.view.state?.finished?.id)
            // A transient local receipt failure must not stop the live stream or resurface
            // a dismissed completion. The next snapshot can still read the actual Room row.
            sync.focusReceipt(member.key, "one", "previous")
            doThrow(IllegalStateException("local read")).doCallRealMethod().`when`(sync)
                .focusReceipt(member.key, "one", null)
            val mine = Entry("mine", "me", endsAt = 2200, active = 1)
            val live = state.copy(mode = DuoMode.Together, mine = mine.id,
                active = listOf(mine, mine.copy(id = "theirs", userId = "other")),
                finished = FocusFinish("previous", 1150))
            snapshots.value = FocusView(live, online = true)
            advanceTimeBy(300)
            assertEquals(DuoMode.Together, vm.state.value.duo.view.state?.mode)
            snapshots.value = FocusView(live, online = false)
            advanceTimeBy(300)
            assertFalse(vm.state.value.duo.view.online)
            snapshots.value = FocusView(live.copy(mode = DuoMode.Choice, active = listOf(mine)), online = true)
            advanceTimeBy(300)
            assertEquals(DuoMode.Choice, vm.state.value.duo.view.state?.mode)
            assertTrue(vm.state.value.duo.view.online)
            snapshots.value = FocusView(state.copy(finished = live.finished), online = true)
            advanceTimeBy(300)
            assertEquals("previous", vm.state.value.duo.hidden)
            assertFalse(vm.state.value.duo.visible)
            `when`(api.couple()).thenReturn(Couple("next", status = "active", partnerId = "new"))
            sync.refresh()
            advanceTimeBy(300)
            assertNull(vm.state.value.duo.targets)
            assertTrue(sync.editHabits("me/next", "one") { it }.isEmpty())
            assertNull(db.archive().read(member.key, "habits"))
            assertNull(db.archive().read(member.key, "receipt.focus-completion"))
        } finally {
            store.clear()
            db.close()
            Dispatchers.resetMain()
        }
    }
}
