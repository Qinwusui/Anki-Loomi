package com.anki.loomi.anniversary

import com.anki.loomi.database.ArchiveDao
import com.anki.loomi.database.TimelineDao
import com.anki.loomi.model.*
import com.anki.loomi.network.Api
import com.anki.loomi.sync.Sync
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.mockito.Mockito.*
import java.time.LocalDate

/** 虚拟时间覆盖跨日、重进、老缓存、网络失败和宿主退出。 */
@OptIn(ExperimentalCoroutinesApi::class)
class LifeHomeModelTest {
    private val main = StandardTestDispatcher()
    @Before fun setup(): Unit = Dispatchers.setMain(main)
    @After fun teardown(): Unit = Dispatchers.resetMain()

    @Test fun offlineThenRecoverAndStop(): Unit = runTest(main) {
        val api = mock(Api::class.java)
        val sync = mock(Sync::class.java)
        val archive = mock(ArchiveDao::class.java)
        val timeline = mock(TimelineDao::class.java)
        val member = Membership("a", Couple("pair", status = "active"))
        val count = MutableStateFlow(2)
        val date = Entry("id", title = "纪念", dateStr = "2022-01-02")
        val prefs = LifePreferences().applyAction(LifeAction.Pin(LifeShortcut.Finance))
        `when`(sync.member).thenReturn(MutableStateFlow(member))
        `when`(sync.archive()).thenReturn(archive)
        `when`(sync.timeline()).thenReturn(timeline)
        `when`(timeline.failedCount(member.key)).thenReturn(count)
        `when`(archive.anniversaries(member.key)).thenReturn(listOf(date))
        `when`(archive.read(member.key, "life-home")).thenReturn(codec.encodeToString(prefs))
        `when`(api.anniversaries()).thenAnswer { throw RequestFailure(503, "暂不可用") }.thenReturn(emptyList())
        var day = LocalDate.of(2027, 1, 1)
        val model = LifeHomeModel(api, sync, main) { day }
        try {
            model.accept(LifeAction.Start)
            runCurrent()
            assertEquals(2, model.state.value.failedMessages)
            assertEquals(prefs, model.state.value.preferences)
            assertEquals("纪念", model.state.value.dates.single().title)
            assertTrue(model.state.value.datesFailed)
            day = day.plusDays(1)
            advanceTimeBy(60_000)
            runCurrent()
            assertEquals(day, model.state.value.today)
            model.accept(LifeAction.Refresh)
            runCurrent()
            assertTrue(model.state.value.dates.isEmpty())
            assertFalse(model.state.value.datesFailed)
            model.accept(LifeAction.Pin(LifeShortcut.Chat))
            runCurrent()
            val saved = model.state.value.preferences!!
            assertEquals("Chat", saved.order.first())
            verify(sync).saveLifeHome(member.key, codec.encodeToString(saved))
        } finally {
            model.accept(LifeAction.Stop)
        }
        runCurrent()
        assertEquals(0, count.subscriptionCount.value)
    }
}
