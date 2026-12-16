package com.anki.loomi

import android.app.Application
import androidx.activity.OnBackPressedDispatcher
import androidx.activity.compose.LocalOnBackPressedDispatcherOwner
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.test.SemanticsNodeInteraction
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.assertIsNotSelected
import androidx.compose.ui.test.assertIsSelected
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.anki.loomi.auth.AuthMode
import com.anki.loomi.auth.AuthScreen
import com.anki.loomi.auth.Gender
import com.anki.loomi.auth.GenderIntent
import com.anki.loomi.auth.GenderScreen
import com.anki.loomi.auth.GenderState
import com.anki.loomi.auth.Intent
import com.anki.loomi.auth.State
import com.anki.loomi.designsystem.FluentGlassTheme
import com.anki.loomi.designsystem.LocalMember
import com.anki.loomi.model.Membership
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** 使用真实主题与系统返回分发器，界面只与不可变状态和事件交互。 */
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w390dp-h844dp")
class GenderAuthTest {
    @get:Rule val ui = createComposeRule()
    private fun node(tag: String): SemanticsNodeInteraction = ui.onNodeWithTag(tag)

    /** 注册不可默认选择，用户可以撤回确认，切换找回后清空。 */
    @Test fun registerUsesTwoStepsAndResetDropsChoice(): Unit {
        var state by mutableStateOf(State(mode = AuthMode.Register))
        var submitted: Gender? = null
        ui.setContent {
            FluentGlassTheme {
                AuthScreen(state, {}) { event ->
                    when (event) {
                        is Intent.Edit -> state = event.change(state)
                        Intent.Submit -> state = state.copy(confirming = true)
                        is Intent.ConfirmRegistration -> {
                            submitted = event.gender
                            state = state.copy(confirming = false)
                        }
                        Intent.SendCode, Intent.Invite, Intent.Join, Intent.Refresh, Intent.Logout ->
                            error("不应发出其他请求")
                    }
                }
            }
        }
        node("auth.gender.male").assertIsNotSelected()
        node("auth.gender.female").assertIsNotSelected()
        node("auth.submit").assertIsNotEnabled()
        node("auth.gender.female").performScrollTo().performClick().assertIsSelected()
        node("auth.submit").assertIsEnabled().performScrollTo().performClick()
        node("auth.gender.cancel").performClick()
        ui.runOnIdle { assertEquals(null, submitted) }
        node("auth.gender.male").performClick().assertIsSelected()
        node("auth.submit").performClick()
        node("auth.gender.confirm").performClick()
        ui.runOnIdle { assertEquals(Gender.Male, submitted) }
        node("auth.Reset").performScrollTo().performClick()
        node("auth.gender.male").assertDoesNotExist()
        node("auth.submit").assertIsEnabled()
        ui.runOnIdle { assertEquals(null, state.gender) }
    }

    /** 返回只能撤销核对，重试和退出各自对应明确意图。 */
    @Test fun gateConsumesBackAndExposesRetryAndLogout(): Unit {
        var state by mutableStateOf<GenderState>(GenderState.Choice())
        var last: GenderIntent? = null
        lateinit var back: OnBackPressedDispatcher
        ui.setContent {
            back = checkNotNull(LocalOnBackPressedDispatcherOwner.current).onBackPressedDispatcher
            FluentGlassTheme { GenderScreen(state) { last = it } }
        }
        node("auth.gender.submit").assertIsNotEnabled()
        ui.runOnIdle { back.onBackPressed() }
        ui.runOnIdle { assertEquals(GenderIntent.Cancel, last) }
        node("auth.gender.gate").assertExists()
        node("auth.gender.female").performClick()
        ui.runOnIdle {
            assertEquals(GenderIntent.Select(Gender.Female), last)
            state = GenderState.Choice(Gender.Female)
        }
        node("auth.gender.submit").performClick()
        ui.runOnIdle {
            assertEquals(GenderIntent.Review, last)
            state = GenderState.Choice(Gender.Female, confirming = true)
        }
        node("auth.gender.confirm").performClick()
        ui.runOnIdle {
            assertEquals(GenderIntent.Confirm(Gender.Female), last)
            state = GenderState.Failed
        }
        node("auth.gender.submit").assertDoesNotExist()
        node("auth.gender.retry").performClick()
        ui.runOnIdle { assertEquals(GenderIntent.Retry, last) }
        node("auth.logout").performClick()
        ui.runOnIdle { assertEquals(GenderIntent.Logout, last) }
    }

    /** 未配对账号也可直接进入个人页。 */
    @Test fun unpairedAccountCanOpenProfile(): Unit {
        var opened = false
        ui.setContent {
            FluentGlassTheme {
                CompositionLocalProvider(LocalMember provides Membership(uid = "user")) {
                    AuthScreen(State(), { opened = true }) { error("不应触发配对请求") }
                }
            }
        }
        node("pair.me").performScrollTo().performClick()
        ui.runOnIdle { assertTrue(opened) }
    }
}
