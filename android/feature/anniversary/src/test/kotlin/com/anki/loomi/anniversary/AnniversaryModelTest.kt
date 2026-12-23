package com.anki.loomi.anniversary

import com.anki.loomi.database.ArchiveDao
import com.anki.loomi.model.Couple
import com.anki.loomi.model.Entry
import com.anki.loomi.model.Membership
import com.anki.loomi.model.RequestFailure
import com.anki.loomi.network.Api
import com.anki.loomi.sync.Sync
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestCoroutineScheduler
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
import org.mockito.Mockito.mock
import org.mockito.Mockito.times
import org.mockito.Mockito.verify
import org.mockito.Mockito.`when`

/** 下拉刷新使用真实模型，网络和本机缓存由测试控制。 */
@OptIn(ExperimentalCoroutinesApi::class)
class AnniversaryModelTest {
    private val main = StandardTestDispatcher()

    @Before fun setup(): Unit = Dispatchers.setMain(main)
    @After fun teardown(): Unit = Dispatchers.resetMain()

    /** 重复下拉只请求一次，草稿更新与失败回执均不清空已有卡片。 */
    @Test fun refreshCoalescesRequestsAndKeepsDraftAndCachedCards(): Unit = runTest(main) {
        val member = Membership("me", Couple("pair", status = "active"))
        val entry = Entry(id = "visit", title = "见面纪念", dateStr = "2026-12-25")
        val api = mock(Api::class.java)
        val sync = mock(Sync::class.java)
        val archive = mock(ArchiveDao::class.java)
        val render = StandardTestDispatcher(TestCoroutineScheduler())
        `when`(sync.member).thenReturn(MutableStateFlow(member))
        `when`(sync.archive()).thenReturn(archive)
        `when`(archive.anniversaries(member.key)).thenReturn(listOf(entry))
        `when`(api.anniversaries()).thenReturn(listOf(entry))
            .thenAnswer { throw RequestFailure(503, "暂不可用") }
        val model = AnniversaryViewModel(api, sync, render)

        runCurrent()
        assertTrue(model.state.value.refreshing)
        model.accept(Intent.Refresh)
        model.accept(Intent.Edit(State(title = "正在编辑")))
        assertTrue(model.state.value.refreshing)
        render.scheduler.runCurrent()
        runCurrent()
        render.scheduler.runCurrent()
        runCurrent()
        verify(api, times(1)).anniversaries()
        assertFalse(model.state.value.refreshing)
        assertEquals("正在编辑", model.state.value.title)
        assertEquals(listOf(entry), model.state.value.cards.map { it.row })

        model.accept(Intent.Refresh)
        runCurrent()
        render.scheduler.runCurrent()
        runCurrent()
        assertFalse(model.state.value.refreshing)
        assertEquals(listOf(entry), model.state.value.cards.map { it.row })
        verify(api, times(2)).anniversaries()
    }
}
