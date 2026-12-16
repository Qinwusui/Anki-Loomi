package com.anki.loomi

import org.junit.Test
import org.junit.Assert.*
import com.anki.loomi.model.*
import com.anki.loomi.auth.AuthMode
import com.anki.loomi.auth.AuthViewModel
import com.anki.loomi.auth.Intent as Auth
import com.anki.loomi.settings.SettingsViewModel
import com.anki.loomi.settings.Intent as Settings
import com.anki.loomi.network.Api
import com.anki.loomi.sync.Sync
import com.anki.loomi.sync.Reporter
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import org.junit.After
import org.junit.Before
import org.mockito.Mockito.*
import java.util.ServiceLoader

@OptIn(ExperimentalCoroutinesApi::class)
class ViewModelsTest {
    private val main = StandardTestDispatcher()
    @Before fun setup() { Dispatchers.setMain(main) }
    @After fun resetMain() { Dispatchers.resetMain() }

    @Test fun spiFindsEveryFeatureAndBackend() {
        val names = ServiceLoader.load(KoinModuleProvider::class.java).map { it.javaClass.simpleName }.toSet()
        assertTrue(names.toString(), names.containsAll(listOf("Decision", "Auth", "Home", "Finance", "Plaza", "Chat",
            "Anniversary", "Settings", "Network", "Database", "Datastore", "Webrtc", "Sync").map { it + "Bindings" }))
    }

    @Test fun invalidFormProducesOneEffectWithoutRequest() = runTest(main) {
        val api = mock(Api::class.java)
        val vm = AuthViewModel(api, mock(Sync::class.java))
        vm.accept(Auth.Edit { copy(email = "bad", mode = AuthMode.Register) })
        vm.accept(Auth.Submit)
        assertTrue(vm.state.value.busy)
        runCurrent()
        assertFalse(vm.state.value.busy)
        assertEquals("请检查输入格式与范围", vm.effects.first())
        verifyNoInteractions(api)
    }

    @Test fun repeatedClicksDuringLoginAreIgnoredAndPasswordCleared() = runTest(main) {
        val api = mock(Api::class.java)
        val vm = AuthViewModel(api, mock(Sync::class.java))
        vm.accept(Auth.Edit { copy(email = "test@example.test", password = "test-password") })
        repeat(3) { vm.accept(Auth.Submit) }
        runCurrent()
        verify(api, times(1)).login("test@example.test", "test-password")
        assertEquals("", vm.state.value.password)
        assertFalse(vm.state.value.busy)
    }

    @Test fun studioReducesImmediatelyAndPersistsFinalSliderPosition() = runTest(main) {
        val api = mock(Api::class.java)
        val prefs = mock(PreferencesStore::class.java)
        `when`(api.sessions).thenReturn(flowOf(null))
        `when`(api.devices()).thenReturn(emptyList())
        `when`(prefs.theme).thenReturn(flowOf(ThemeConfig()))
        `when`(prefs.privacy).thenReturn(flowOf(Privacy()))
        val app = mock(android.app.Application::class.java)
        `when`(app.cacheDir).thenReturn(java.io.File(System.getProperty("java.io.tmpdir")))
        val sync = mock(Sync::class.java)
        val reporter = mock(Reporter::class.java)
        `when`(sync.member).thenReturn(MutableStateFlow(Membership()))
        `when`(api.events).thenReturn(MutableSharedFlow())
        `when`(reporter.locationNotice).thenReturn(MutableStateFlow(""))
        val vm = SettingsViewModel(api, sync, prefs, reporter, app, main)
        runCurrent()
        repeat(41) { vm.accept(Settings.Style(ThemeConfig(blur = it.toFloat()))) }
        assertEquals(40f, vm.state.value.theme.blur)
        runCurrent()
        verify(prefs).changeTheme(ThemeConfig(blur = 40f))
        vm.accept(Settings.Unbind)
        assertTrue(vm.state.value.confirm)
        verify(api, never()).unbind(false)
        vm.accept(Settings.Dismiss)
        assertFalse(vm.state.value.confirm)
        vm.accept(Settings.Style(ThemeConfig()))
        runCurrent()
        verify(prefs).changeTheme(ThemeConfig())
    }
}
