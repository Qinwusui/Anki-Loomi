package com.anki.loomi

import android.Manifest
import android.app.Application
import com.anki.loomi.model.*
import com.anki.loomi.network.Api
import com.anki.loomi.sync.Reporter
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
