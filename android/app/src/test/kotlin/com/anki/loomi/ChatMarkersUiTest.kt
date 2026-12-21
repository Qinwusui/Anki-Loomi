package com.anki.loomi

import android.app.Application
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import com.anki.loomi.chat.*
import com.anki.loomi.designsystem.FluentGlassTheme
import com.anki.loomi.designsystem.LocalMember
import com.anki.loomi.model.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** A recipient must explicitly accept. Disconnected chat exposes only local actions. */
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w390dp-h844dp")
class ChatMarkersUiTest {
    @get:Rule val ui = createComposeRule()

    @Test fun longPressPrivatePinAndConsent(): Unit {
        val member = Membership("me", Couple("pair", status = "active", partnerId = "other"))
        val message = Message("m", "pair", "other", "client", 1, "text", "original")
        val invitation = MarkerInvite("m", 1, now() + 3600, "other", MarkerStatus.Pending)
        val remote = MarkerBoard(emptyList(), listOf(invitation), false)
        val view = mutableStateOf(MarkerView(book = ChatMarkers(remote = remote)))
        val events = mutableListOf<Intent>()
        ui.setContent {
            FluentGlassTheme {
                CompositionLocalProvider(LocalMember provides member) {
                    ChatScreen(State(items = buildChatItems(listOf(message), emptyList(), member.uid), markers = view.value)) { event ->
                        events.add(event)
                        if (event is Intent.Markers && event.action is MarkerAction.Open) {
                            view.value = view.value.copy(open = true, target = (event.action as MarkerAction.Open).row)
                        }
                    }
                }
            }
        }
        ui.onNodeWithTag("message.m", useUnmergedTree = true).performSemanticsAction(SemanticsActions.OnLongClick)
        ui.onNodeWithTag("chat.marker.m").performSemanticsAction(SemanticsActions.OnClick)
        ui.onNodeWithTag("marker.share").assertIsNotEnabled()
        ui.onNodeWithTag("marker.pin").performScrollTo().performClick()
        ui.runOnIdle {
            assertTrue(events.contains(Intent.Markers(MarkerAction.Pin(Marker("m", 1, 0)))))
            view.value = view.value.copy(target = null, online = true)
        }
        ui.onNodeWithTag("marker.preview.in.m").assertTextContains("original", substring = true)
        ui.onNodeWithTag("marker.accept.m").performScrollTo().performClick()
        ui.runOnIdle {
            assertEquals(1, events.count { it is Intent.Markers && it.action is MarkerAction.Send })
            assertTrue(events.contains(Intent.Markers(MarkerAction.Send(MarkerOp.Accept, "m"))))
        }
        ui.onNodeWithTag("marker.locate.in.m").performScrollTo().performClick()
        ui.runOnIdle { assertTrue(events.contains(Intent.JumpToQuote("m"))) }
    }
}
