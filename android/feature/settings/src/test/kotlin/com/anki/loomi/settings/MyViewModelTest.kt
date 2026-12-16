package com.anki.loomi.settings

import com.anki.loomi.model.*
import com.anki.loomi.network.Api
import com.anki.loomi.network.Envelope
import com.anki.loomi.sync.CycleAlerts
import com.anki.loomi.sync.Sync
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import org.junit.After
import org.junit.Assert.*
import org.junit.Before
import org.junit.Test
import org.mockito.Mockito.*
import java.io.IOException

/** 独立验证失效通知、切换会话以及授权响应中断后的重新鉴权。 */
@OptIn(ExperimentalCoroutinesApi::class)
class MyViewModelTest {
    private val main = StandardTestDispatcher()
    private val api = mock(Api::class.java)
    private val sync = mock(Sync::class.java)
    private val alerts = mock(CycleAlerts::class.java)
    private val events = MutableSharedFlow<Envelope>()
    private val member = Membership("me", Couple(id = "pair", status = "active"))
    private val model = MyViewModel(api, sync, alerts)
    private val privateUser = User("me", gender = "female")

    @Before fun setup() {
        Dispatchers.setMain(main)
        `when`(api.events).thenReturn(events)
        `when`(api.online).thenReturn(MutableStateFlow(true))
        `when`(sync.member).thenReturn(MutableStateFlow(member))
        `when`(alerts.days("me")).thenReturn(flowOf(0))
    }
    @After fun close() {
        model.close()
        Dispatchers.resetMain()
    }

    /** 必须在 runTest 清空虚拟时钟队列前关闭页面，停止周期校验。 */
    private fun withPage(test: suspend TestScope.() -> Unit) = runTest(main) {
        try { test() } finally { model.close() }
    }

    @Test fun activeCalendarIsRevokedWithoutWaitingForPolling() = withPage {
        val shared = PartnerCycle(true, listOf(CyclePeriod("2025-12-31")), true)
        `when`(api.partnerCycle("s")).thenReturn(shared, PartnerCycle())
        model.open(User("me", gender = "male"), "s", member)
        runCurrent()
        assertEquals(shared, model.state.value.partner)
        events.emit(Envelope("cycle.changed", couple_id = "pair"))
        runCurrent()
        assertNull(model.state.value.partner)
        assertEquals(0, testScheduler.currentTime)
        verify(api, never()).cycle("s")
    }

    @Test fun failedConsentResponseDoesNotClaimPrivacy() = withPage {
        `when`(api.cycle("s")).thenReturn(CycleBook()).thenAnswer { throw IOException() }
            .thenReturn(CycleBook(revision = 1, sharing = true))
        `when`(api.partnerCycle("s")).thenReturn(PartnerCycle())
        `when`(api.shareCycle(ShareCycle("me", "pair", 0, true), "s")).thenAnswer { throw IOException() }
        model.open(privateUser, "s", member)
        runCurrent()
        model.accept(MyIntent.Share(true))
        runCurrent()
        assertTrue(model.state.value.sharingUnknown)
        model.accept(MyIntent.Refresh)
        runCurrent()
        assertTrue(model.state.value.book!!.sharing)
        assertFalse(model.state.value.sharingUnknown)
        model.close()
        assertNull(model.state.value.book)
    }
}
