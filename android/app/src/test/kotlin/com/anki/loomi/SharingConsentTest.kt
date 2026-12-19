package com.anki.loomi

import android.Manifest
import android.app.Application
import com.anki.loomi.model.*
import com.anki.loomi.database.ArchiveDao
import com.anki.loomi.home.HomeViewModel
import com.anki.loomi.home.Intent as HomeIntent
import androidx.lifecycle.viewModelScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.cancel
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.setMain
import com.anki.loomi.network.Api
import com.anki.loomi.sync.Reporter
import com.anki.loomi.sync.WithdrawalPhase
import com.anki.loomi.sync.Sync
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.*
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.Shadows.shadowOf
import org.robolectric.annotation.Config
import java.io.IOException

/** 无网络、无真定位，覆盖全设备撤回和离线降低共享精度。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class SharingConsentTest {
    /** 点击后立刻离页，原页面读取可取消，用户明确提交的撤回必须到达服务端。 */
    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun confirmedStopSurvivesImmediatePageExit() = runTest {
        val dispatcher = StandardTestDispatcher(testScheduler)
        Dispatchers.setMain(dispatcher)
        val app = RuntimeEnvironment.getApplication()
        val api = mock(Api::class.java)
        val sync = mock(Sync::class.java)
        val active = MeetingState("pair", "me", "v", trend = true, trendMine = true, trendPeer = true, round = "r1")
        val command = active.command(MeetingAction.Disable)
        `when`(sync.member).thenReturn(MutableStateFlow(member))
        `when`(sync.archive()).thenReturn(mock(ArchiveDao::class.java))
        `when`(api.sessions).thenReturn(MutableStateFlow(Session(User("me"), "s", "", "", 999)))
        `when`(api.online).thenReturn(MutableStateFlow(true))
        `when`(api.events).thenReturn(MutableSharedFlow())
        `when`(api.meeting("s", member)).thenReturn(active)
        `when`(api.meeting("s", member, command)).thenAnswer { throw IOException() }
        val reporter = Reporter(app, preferences, api, dispatcher, sync, backgroundScope)
        val vm = HomeViewModel(api, sync, reporter, dispatcher, preferences, app)
        try {
            vm.accept(HomeIntent.MeetingVisible(true))
            runCurrent()
            assertTrue(vm.state.value.meeting?.trend == true)
            vm.accept(HomeIntent.MeetingChange(command))
            vm.accept(HomeIntent.MeetingVisible(false))
            runCurrent()
            verify(api).meeting("s", member, command)
            assertNull(vm.state.value.meeting)
            assertEquals(WithdrawalPhase.Unconfirmed, vm.state.value.withdrawal)
            vm.accept(HomeIntent.MeetingVisible(true))
            runCurrent()
            assertTrue(vm.state.value.meeting?.trend == true)
            assertEquals(WithdrawalPhase.Unconfirmed, vm.state.value.withdrawal)
            `when`(api.meeting("s", member)).thenReturn(MeetingState("pair", "me", "v2"))
            vm.accept(HomeIntent.MeetingChange())
            runCurrent()
            assertNull(vm.state.value.withdrawal)
        } finally {
            vm.viewModelScope.cancel()
            Dispatchers.resetMain()
        }
    }
    private val member = Membership("me", Couple(id = "pair", status = "active"))
    private val preferences = object : PreferencesStore {
        override val theme = MutableStateFlow(ThemeConfig())
        override val privacy = MutableStateFlow(Privacy(
            sharing = SharingMode.Precise, sharingKey = member.key, sharingRevision = 8, weather = true,
            fence = true, latitude = 1.0, longitude = 2.0,
        ))
        override suspend fun changeTheme(value: ThemeConfig) { theme.value = value }
        override suspend fun changePrivacy(value: Privacy) { privacy.value = value }
    }

    @Test fun failedDowngradeCannotRestorePreciseEvenAfterReconnect() = runTest {
        val app = RuntimeEnvironment.getApplication()
        shadowOf(app).grantPermissions(Manifest.permission.ACCESS_COARSE_LOCATION)
        val api = mock(Api::class.java)
        val sync = mock(Sync::class.java)
        `when`(sync.member).thenReturn(MutableStateFlow(member))
        val off = LocationShare("pair", "off", 8)
        `when`(api.changeSharing(off)).thenAnswer {
            assertTrue(preferences.privacy.value.pendingRevoke)
            assertFalse(preferences.privacy.value.location)
            throw IOException()
        }.thenReturn(off.copy(revision = 9))
        val reporter = Reporter(app, preferences, api, StandardTestDispatcher(testScheduler), sync, this)
        reporter.selectSharing(SharingMode.City)
        testScheduler.advanceUntilIdle()
        assertTrue(preferences.privacy.value.pendingRevoke)
        assertFalse(preferences.privacy.value.location)
        assertNull(preferences.privacy.value.latitude)
        assertTrue(reporter.locationNotice.value.contains("待同步"))
        reporter.selectSharing(SharingMode.Off)
        testScheduler.advanceUntilIdle()
        assertFalse(preferences.privacy.value.pendingRevoke)
        assertEquals(9L, preferences.privacy.value.sharingRevision)
        assertEquals(SharingMode.Off, preferences.privacy.value.sharing)
        verify(api, times(2)).changeSharing(off)
        verifyNoMoreInteractions(api)
    }
}
