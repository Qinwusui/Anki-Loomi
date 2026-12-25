package com.anki.loomi

import android.app.Application
import android.content.ComponentName
import android.content.pm.PackageManager
import com.anki.loomi.model.ActiveFestival
import com.anki.loomi.model.FestivalConfig
import com.anki.loomi.model.FestivalId
import com.anki.loomi.model.FestivalStore
import com.anki.loomi.model.defaultFestivalConfig
import com.anki.loomi.network.Api
import com.anki.loomi.webrtc.Call
import com.anki.loomi.webrtc.Calls
import com.anki.loomi.webrtc.Phase
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.`when`
import org.mockito.Mockito.mock
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.time.LocalDate

/** 验证桌面图标别名安全切换顺序、幂等性以及前后台/通话门禁。 */
@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class FestivalLauncherTest {
    @Test fun controllerHandlesDefaultChristmasNewYearHandoffAndRestoreIdempotently() {
        val app = RuntimeEnvironment.getApplication()
        val pm = app.packageManager
        val controller = LauncherIconController(app)
        val defaultComp = ComponentName(app.packageName, LauncherIconController.DEFAULT_ALIAS)
        val christmasComp = ComponentName(app.packageName, LauncherIconController.CHRISTMAS_ALIAS)
        val newYearComp = ComponentName(app.packageName, LauncherIconController.NEW_YEAR_ALIAS)
        val christmas = ActiveFestival(FestivalId.Christmas, "圣诞节", false, LocalDate.of(2026, 12, 29), "元旦")
        val newYear = ActiveFestival(FestivalId.NewYear, "元旦", false, LocalDate.of(2027, 1, 5))

        // 默认 -> 圣诞
        assertTrue(controller.applyIcon(christmas))
        assertEquals(PackageManager.COMPONENT_ENABLED_STATE_ENABLED, pm.getComponentEnabledSetting(christmasComp))
        assertEquals(PackageManager.COMPONENT_ENABLED_STATE_DISABLED, pm.getComponentEnabledSetting(defaultComp))
        assertEquals(PackageManager.COMPONENT_ENABLED_STATE_DISABLED, pm.getComponentEnabledSetting(newYearComp))
        assertFalse(controller.applyIcon(christmas))

        // 12/29 圣诞 -> 元旦直切，确保仅启用元旦入口
        assertTrue(controller.applyIcon(newYear))
        assertEquals(PackageManager.COMPONENT_ENABLED_STATE_ENABLED, pm.getComponentEnabledSetting(newYearComp))
        assertEquals(PackageManager.COMPONENT_ENABLED_STATE_DISABLED, pm.getComponentEnabledSetting(christmasComp))
        assertEquals(PackageManager.COMPONENT_ENABLED_STATE_DISABLED, pm.getComponentEnabledSetting(defaultComp))
        assertFalse(controller.applyIcon(newYear))

        // 1/5 元旦 -> 恢复默认
        assertTrue(controller.applyIcon(null))
        assertEquals(PackageManager.COMPONENT_ENABLED_STATE_ENABLED, pm.getComponentEnabledSetting(defaultComp))
        assertEquals(PackageManager.COMPONENT_ENABLED_STATE_DISABLED, pm.getComponentEnabledSetting(christmasComp))
        assertEquals(PackageManager.COMPONENT_ENABLED_STATE_DISABLED, pm.getComponentEnabledSetting(newYearComp))
        assertFalse(controller.applyIcon(null))
    }

    @Test fun runtimeNotificationIconMatchesActiveFestival() {
        val christmas = ActiveFestival(FestivalId.Christmas, "圣诞节", false, LocalDate.of(2026, 12, 29), "元旦")
        val newYear = ActiveFestival(FestivalId.NewYear, "元旦", false, LocalDate.of(2027, 1, 5))

        FestivalRuntime.set(null)
        assertEquals(R.drawable.ic_island, FestivalRuntime.notificationIcon())

        FestivalRuntime.set(christmas)
        assertEquals(R.drawable.ic_island_christmas, FestivalRuntime.notificationIcon())

        FestivalRuntime.set(newYear)
        assertEquals(R.drawable.ic_island_new_year, FestivalRuntime.notificationIcon())

        FestivalRuntime.set(null)
    }

    @Test fun coordinatorBlocksLauncherSwapDuringForegroundOrActiveCall() = runTest {
        val app = RuntimeEnvironment.getApplication()
        val calls = mock(Calls::class.java)
        val callState = MutableStateFlow(Call(phase = Phase.Idle))
        `when`(calls.state).thenReturn(callState)
        val api = mock(Api::class.java)
        val store = object : FestivalStore {
            override val festivalConfig = MutableStateFlow<FestivalConfig>(defaultFestivalConfig())
            override suspend fun saveFestivalConfig(value: FestivalConfig) { festivalConfig.value = value }
        }
        val dispatcher = StandardTestDispatcher(testScheduler)
        val coordinator = FestivalCoordinator(
            app = app,
            store = store,
            api = api,
            calls = calls,
            icons = LauncherIconController(app),
            scope = backgroundScope,
            io = dispatcher,
            clock = { LocalDate.of(2026, 12, 24) },
        )

        coordinator.setForegroundForTest(true)
        assertFalse(coordinator.canSwitchLauncherIcon())
        assertFalse(coordinator.reconcileLauncherIconIfSafe())

        coordinator.setForegroundForTest(false)
        callState.value = Call(phase = Phase.Connected)
        assertFalse(coordinator.canSwitchLauncherIcon())
        assertFalse(coordinator.reconcileLauncherIconIfSafe())

        callState.value = Call(phase = Phase.Idle)
        assertTrue(coordinator.canSwitchLauncherIcon())
        assertTrue(coordinator.reconcileLauncherIconIfSafe())
    }
}
