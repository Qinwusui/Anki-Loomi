package com.anki.loomi.anniversary

import android.util.Log
import com.anki.loomi.database.ArchiveDao
import com.anki.loomi.database.TimelineDao
import com.anki.loomi.model.*
import com.anki.loomi.network.Api
import com.anki.loomi.sync.Sync
import com.anki.loomi.sync.EditChoice
import com.anki.loomi.sync.EditState
import com.anki.loomi.sync.EventEdit
import com.anki.loomi.sync.LifeEdit
import com.anki.loomi.sync.LifeEdits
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

    private val member = Membership("a", Couple("pair", status = "active"))
    private val cached = Entry("id", title = "纪念", dateStr = "2022-01-02")

    /** 从真实首页模型进入离线页面，桩只覆盖网络、存储与 JVM 缺少的 Android 日志。 */
    private suspend fun TestScope.offlineHome(
        configure: suspend (ArchiveDao) -> Unit,
        check: suspend (LifeHomeModel, Sync) -> Unit,
    ): Unit {
        val sync = mock(Sync::class.java)
        val api = mock(Api::class.java)
        val archive = mock(ArchiveDao::class.java)
        val timeline = mock(TimelineDao::class.java)
        `when`(sync.purchaseChanges).thenReturn(MutableStateFlow(0L))
        `when`(sync.member).thenReturn(MutableStateFlow(member))
        `when`(sync.archive()).thenReturn(archive)
        `when`(sync.timeline()).thenReturn(timeline)
        `when`(timeline.failedCount(member.key)).thenReturn(MutableStateFlow(0))
        `when`(api.anniversaries()).thenAnswer { throw RequestFailure(503, "暂不可用") }
        configure(archive)
        val model = LifeHomeModel(api, sync, main) { LocalDate.of(2027, 1, 1) }
        mockStatic(Log::class.java).use {
            try {
                model.accept(LifeAction.Start)
                runCurrent()
                check(model, sync)
            } finally {
                model.accept(LifeAction.Stop)
                runCurrent()
            }
        }
    }

    /** 相同失败不会引起列表变化，操作方仍应收到本次结果。 */
    @Test fun unchangedFailureReturnsRetryNotice(): Unit = runTest(main) {
        val plan = Plan("晚饭", "2026-01-01", "12:00", "13:00", "UTC")
        val before = CalendarItem("one", member.uid, 1, PlanStatus.Private, plan)
        val row = LifeEdit(EventEdit(before, plan.copy(title = "午饭")), 0, state = EditState.Failed)
        val edits = mock(LifeEdits::class.java)
        `when`(edits.rows(member.key, "sid")).thenReturn(listOf(row), emptyList())
        val retry = LifeAction.Resolve(row, EditChoice.Retry)
        assertFalse(edits.resolveWithNotice(member.key, "sid", retry).isNullOrBlank())
        assertNull(edits.resolveWithNotice(member.key, "sid", retry))
        verify(edits, times(2)).resolve(member.key, "sid", row, EditChoice.Retry)
    }

    /** 偏好损坏时日期仍可读，默认排序只在用户主动调整后落盘。 */
    @Test fun malformedPreferencesKeepOfflineDatesAndDefaultShortcuts(): Unit = runTest(main) {
        offlineHome({ dao ->
            `when`(dao.read(member.key, "life-home")).thenReturn("{")
            `when`(dao.anniversaries(member.key)).thenReturn(listOf(cached))
        }) { model, sync ->
            assertEquals(listOf("纪念"), model.state.value.dates.map { it.title })
            assertEquals(LifePreferences(), model.state.value.preferences)
            assertTrue(model.state.value.datesFailed)
            verify(sync, never()).saveLifeHome(anyString(), anyString())
            model.accept(LifeAction.Pin(LifeShortcut.Chat))
            runCurrent()
            val adjusted = LifePreferences().applyAction(LifeAction.Pin(LifeShortcut.Chat))
            verify(sync).saveLifeHome(member.key, codec.encodeToString(adjusted))
        }
    }

    /** 存储暂不可用时必须保留原顺序，恢复后重试读取，禁止默认值覆盖。 */
    @Test fun transientReadFailureBlocksWriteUntilOriginalPreferencesReload(): Unit = runTest(main) {
        val original = LifePreferences().applyAction(LifeAction.Pin(LifeShortcut.Finance))
        offlineHome({ dao ->
            `when`(dao.read(member.key, "life-home")).thenThrow(IllegalStateException()).thenReturn(codec.encodeToString(original))
            `when`(dao.anniversaries(member.key)).thenReturn(listOf(cached))
        }) { model, sync ->
            assertEquals(listOf("纪念"), model.state.value.dates.map { it.title })
            assertTrue(model.state.value.localFailed)
            model.accept(LifeAction.Pin(LifeShortcut.Chat))
            runCurrent()
            verify(sync, never()).saveLifeHome(anyString(), anyString())
            model.accept(LifeAction.Refresh)
            runCurrent()
            assertEquals(original, model.state.value.preferences)
            assertFalse(model.state.value.localFailed)
        }
    }

    @Test fun offlineThenRecoverAndStop(): Unit = runTest(main) {
        val api = mock(Api::class.java)
        val sync = mock(Sync::class.java)
        val archive = mock(ArchiveDao::class.java)
        val timeline = mock(TimelineDao::class.java)
        val count = MutableStateFlow(2)
        val prefs = LifePreferences().applyAction(LifeAction.Pin(LifeShortcut.Finance))
        `when`(sync.purchaseChanges).thenReturn(MutableStateFlow(0L))
        `when`(sync.member).thenReturn(MutableStateFlow(member))
        `when`(sync.archive()).thenReturn(archive)
        `when`(sync.timeline()).thenReturn(timeline)
        `when`(timeline.failedCount(member.key)).thenReturn(count)
        `when`(archive.anniversaries(member.key)).thenReturn(listOf(cached))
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
