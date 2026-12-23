package com.anki.loomi

import android.app.Application
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import com.anki.loomi.chat.ChatScreen
import com.anki.loomi.chat.Intent as ChatIntent
import com.anki.loomi.chat.State as ChatState
import com.anki.loomi.designsystem.*
import com.anki.loomi.home.HomeScreen
import com.anki.loomi.home.State
import com.anki.loomi.home.Intent
import com.anki.loomi.model.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Real home actions cannot trigger a chat nudge or share a draft while typing. */
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w390dp-h844dp")
class MomentUiTest {
    @get:Rule val ui = createComposeRule()

    /** Chat tap is separate from ordinary chat and becomes unavailable immediately on cooling. */
    @Test fun chatAvatarRequiresActivePair(): Unit {
        val member = mutableStateOf(Membership("me", Couple("pair", status = "active", partnerId = "other")))
        var taps = 0
        ui.setContent {
            FluentGlassTheme {
                CompositionLocalProvider(LocalMember provides member.value,
                    LocalMoment provides MomentActions("private", { taps++ }, { fail() })) {
                    ChatScreen(ChatState()) { assertFalse(it == ChatIntent.Nudge || it is ChatIntent.Send) }
                }
            }
        }
        ui.onNodeWithTag("chat.pat").performClick()
        ui.runOnIdle {
            assertEquals(1, taps)
            member.value = member.value.copy(pair = member.value.pair.copy(status = "cooling_off"))
        }
        ui.onNodeWithTag("chat.pat").assertDoesNotExist()
    }

    @Test fun avatarAndManualShare(): Unit {
        val events = mutableListOf<MomentAction>()
        val who = Membership("me", Couple("pair", status = "active", partnerId = "other"))
        ui.setContent {
            var open by remember { mutableStateOf(false) }
            FluentGlassTheme {
                CompositionLocalProvider(LocalMember provides who,
                    LocalMoment provides MomentActions("散步", { events.add(MomentAction.Pat) }, { open = true })) {
                    if (!open) HomeScreen(State(), onOpenChat = {}) { if (it == Intent.Nudge) fail() }
                    else MomentSheet(MomentView(receiving = true, online = true), { open = false }) { events.add(it) }
                }
            }
        }
        ui.onNodeWithTag("home.pat").performClick()
        ui.onNodeWithTag("home.partner.menu").performScrollTo().performClick()
        ui.onNodeWithTag("home.moment").performClick()
        ui.onNodeWithTag("moment.mood").performTextInput("开心")
        ui.runOnIdle { assertEquals(listOf(MomentAction.Pat), events) }
        ui.onNodeWithTag("moment.share").performScrollTo().performClick()
        ui.runOnIdle { assertEquals(MomentAction.Share("开心", "", 4), events.last()) }
        ui.onNodeWithTag("moment.receive").performScrollTo().performClick()
        ui.runOnIdle { assertEquals(MomentAction.Receive(false), events.last()) }
    }
}
