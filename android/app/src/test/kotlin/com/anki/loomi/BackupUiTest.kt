package com.anki.loomi

import android.app.Application
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import com.anki.loomi.designsystem.*
import com.anki.loomi.model.*
import com.anki.loomi.settings.SettingsScreen
import com.anki.loomi.settings.State
import com.anki.loomi.chat.ChatRoute
import com.anki.loomi.chat.ChatViewModel
import com.anki.loomi.chat.State as ChatState
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.emptyFlow
import org.koin.compose.KoinIsolatedContext
import org.koin.core.module.dsl.viewModel
import org.koin.dsl.koinApplication
import org.koin.dsl.module
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** 入口来自设置，未核实配对不能进入。 */
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w390dp-h844dp")
class BackupUiTest {
    @get:Rule val ui = createComposeRule()

    @Test fun settingsOffersEncryptedBackup(): Unit {
        ui.setContent {
            FluentGlassTheme {
                CompositionLocalProvider(LocalMember provides Membership("u", Couple("p", status = "active"))) {
                    SettingsScreen(State(), {}) {}
                }
            }
        }
        ui.onNodeWithTag("settings.list").performScrollToNode(hasTestTag("settings.security"))
        ui.onNodeWithTag("settings.backup").performScrollTo().assertIsEnabled().performClick()
    }

    @Test fun optInAndSeparateConfirmation(): Unit {
        var pressed = 0
        ui.setContent {
            var state by remember { mutableStateOf(BackupState()) }
            FluentGlassTheme { BackupSheet(state, { state = it }, {}) { pressed++ } }
        }
        fun node(name: String) = ui.onNodeWithTag("backup.$name")
        node("proceed").assertIsNotEnabled()
        node("modules").performScrollTo().performClick()
        node("part.Memory").assertIsOff().performScrollTo().performClick().assertIsOn()
        node("part.Media").assertIsOff()
        node("restore").performScrollTo().performClick()
        node("repeat").assertDoesNotExist()
        node("password").performTextInput(messageKey())
        node("proceed").assertIsEnabled().performScrollTo().performClick()
        ui.runOnIdle { check(pressed == 1) }
    }

    /** 消费独立副本前，正在编辑的普通草稿必须优先。 */
    @Test fun chatProtectsCurrentInput(): Unit {
        val vm = mock(ChatViewModel::class.java)
        val draft = MutableStateFlow("editing")
        `when`(vm.state).thenReturn(MutableStateFlow(ChatState(recoveredDraft = true)))
        `when`(vm.draft).thenReturn(draft)
        `when`(vm.effects).thenReturn(emptyFlow())
        val koin = koinApplication { modules(module {
            single<CoroutineDispatcher> { Dispatchers.IO }
            viewModel { vm }
        }) }
        ui.setContent {
            DisposableEffect(koin) { onDispose { koin.close() } }
            KoinIsolatedContext(koin) {
                FluentGlassTheme {
                    CompositionLocalProvider(LocalMember provides Membership("me", Couple("p", status = "active"))) {
                        ChatRoute()
                    }
                }
            }
        }
        ui.onNodeWithTag("chat.recovered.take").assertIsNotEnabled()
        ui.runOnIdle { draft.value = "" }
        ui.onNodeWithTag("chat.recovered.take").assertIsEnabled()
        ui.onNodeWithTag("chat.recovered.later").performClick()
        ui.onNodeWithTag("chat.recovered.take").assertDoesNotExist()
    }
}
