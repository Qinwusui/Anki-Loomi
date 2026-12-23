package com.anki.loomi

import android.app.Application
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import com.anki.loomi.designsystem.*
import com.anki.loomi.home.HomeScreen
import com.anki.loomi.home.State
import com.anki.loomi.home.LocalOpenDesk
import com.anki.loomi.model.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Home opens the same sheet as a widget. Typing and drawing never send by themselves. */
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w390dp-h844dp")
class DeskUiTest {
    @get:Rule val ui = createComposeRule()

    /** A stroke is editable until Send is tapped. A previously sent drawing has no edit handler. */
    @Test fun inkAndUndo(): Unit {
        val events = mutableListOf<DeskAction>()
        ui.setContent {
            var state by remember { mutableStateOf(DeskView(ready = true, mode = DeskMode.Ink)) }
            FluentGlassTheme {
                DeskSheet(state, "me", {}) {
                    events.add(it)
                    if (it is DeskAction.Edit) state = state.copy(draft = it.value)
                }
            }
        }
        ui.onNodeWithTag("desk.ink").performTouchInput { swipeRight() }
        ui.onNodeWithTag("desk.send").assertIsEnabled()
        ui.onNodeWithTag("desk.undo").performClick()
        ui.onNodeWithTag("desk.send").assertIsNotEnabled()
        ui.runOnIdle {
            assertFalse(events.contains(DeskAction.Send))
            val edits = events.filterIsInstance<DeskAction.Edit>()
            assertTrue(edits.first().value.ink.single().size > 1)
            assertTrue(edits.last().value.ink.isEmpty())
        }
    }

    @Test fun composeAndRemove(): Unit {
        val who = Membership("me", Couple("pair", status = "active", partnerId = "other"))
        val events = mutableListOf<DeskAction>()
        val row = DeskNote("their", 1, "other", true, 123, "received")
        ui.setContent {
            var open by remember { mutableStateOf(false) }
            var state by remember { mutableStateOf(DeskView(ready = true, rows = listOf(row))) }
            FluentGlassTheme {
                CompositionLocalProvider(LocalMember provides who, LocalOpenDesk provides { open = true }) {
                    if (!open) HomeScreen(State(), onOpenChat = {}) {}
                    else DeskSheet(state, who.uid, { open = false }) {
                        events.add(it)
                        if (it is DeskAction.Edit) state = state.copy(draft = it.value)
                    }
                }
            }
        }
        fun node(id: String) = ui.onNodeWithTag("desk.$id")
        ui.onNodeWithTag("home.partner.menu").performScrollTo().performClick()
        ui.onNodeWithTag("home.desk").performClick()
        node("text").performTextInput("draft")
        ui.runOnIdle { assertFalse(events.contains(DeskAction.Send)) }
        node("send").performScrollTo().performClick()
        node("note.their.menu").performScrollTo().performClick()
        node("withdraw.their").assertDoesNotExist()
        node("remove.their").performClick()
        ui.runOnIdle {
            assertEquals(1, events.count { it == DeskAction.Send })
            assertTrue(events.contains(DeskAction.Change("their", DeskOp.Remove)))
        }
    }
}
