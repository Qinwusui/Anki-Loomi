package com.anki.loomi

import android.app.Application
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import com.anki.loomi.chat.*
import com.anki.loomi.designsystem.*
import com.anki.loomi.model.*
import com.anki.loomi.sync.FocusView
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** The chat surface must send explicit, timer-bound decisions and hide them in cooling. */
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w390dp-h844dp")
class DuoFocusUiTest {
    @get:Rule val ui = createComposeRule()

    @Test fun chatRequiresSeparateConsentAndChoice(): Unit {
        val member = mutableStateOf(Membership("me", Couple("pair", status = "active", partnerId = "other")))
        val state = DuoState("pair", 100, "offer", emptyList(), DuoMode.Idle, "",
            invite = FocusOffer("other", 25, "阅读", 400))
        val view = mutableStateOf(FocusView(state = state, online = true))
        val events = mutableListOf<Intent>()
        ui.setContent {
            FluentGlassTheme {
                CompositionLocalProvider(LocalMember provides member.value) {
                    ChatScreen(State(duo = DuoPanel(view.value))) { events.add(it) }
                }
            }
        }
        ui.onNodeWithTag("duo.accept").performScrollTo().performClick()
        ui.runOnIdle {
            assertTrue(events.contains(Intent.Duo(FocusAction.Act(DuoAction.Accept, "offer"))))
            view.value = view.value.copy(state = state.copy(mine = "timer", mode = DuoMode.Choice, invite = null,
                active = listOf(Entry("timer", "me", title = "阅读", endsAt = 1600))))
        }
        ui.onNodeWithTag("duo.continue").performScrollTo().performClick()
        ui.runOnIdle {
            assertTrue(events.contains(Intent.Duo(FocusAction.Act(DuoAction.Continue, "timer"))))
            member.value = member.value.copy(pair = member.value.pair.copy(status = "cooling_off"))
        }
        ui.onNodeWithTag("duo.continue").assertDoesNotExist()
    }
}
