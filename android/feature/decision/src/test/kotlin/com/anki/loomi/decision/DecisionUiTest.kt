package com.anki.loomi.decision

import android.app.Application
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import com.anki.loomi.designsystem.FluentGlassTheme
import com.anki.loomi.model.*
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Exercises the same sheet as home and chat without a network or signed-in account. */
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w360dp-h760dp")
class DecisionUiTest {
    @get:Rule val ui = createComposeRule()
    private fun tap(tag: String) = ui.onNodeWithTag(tag).performScrollTo().performClick()

    /** Opening a preset replaces the category grid without sending an invitation. */
    @Test fun foodCategoryOpensEditorWithoutSending(): Unit {
        var screen by mutableStateOf(Screen(page = Page.Topics, ready = true))
        val sent = mutableListOf<Event.Send>()
        ui.setContent { FluentGlassTheme {
            Panel(screen) { event ->
                if (event is Event.Edit) screen = screen.copy(page = Page.Create, topic = event.topic)
                if (event is Event.Send) sent.add(event)
            }
        } }

        tap("decision.topic.0")

        ui.onNodeWithTag("decision.title").assertTextContains("今晚吃什么？")
        ui.onNodeWithTag("decision.option.0").assertTextContains("椰子鸡")
        ui.onNodeWithTag("decision.send").assertIsDisplayed()
        ui.runOnIdle { assertEquals(0, sent.size) }
    }

    @Test fun demoChangesWithoutSending() {
        val events = mutableListOf<Event>()
        ui.setContent { FluentGlassTheme { Panel(Screen(page = Page.Demo)) { events.add(it) } } }
        ui.onNodeWithText("推荐 椰子鸡 · 84 分").assertIsDisplayed()
        tap("decision.demo.阿屿.0")
        ui.onNodeWithText("推荐 烤肉 · 64 分").assertIsDisplayed()
        ui.runOnIdle { assertEquals(0,events.size) }
    }

    @Test fun ballotAndExplicitSubmit() {
        val r = DecisionRound("r",1,"晚餐",listOf("粥","面"),"invite",-1,false,false,false,"",0)
        var s by mutableStateOf(Screen(DecisionSnapshot(r), Page.Current, vote = DecisionVote(listOf(1,1)),ready = true))
        val events = mutableListOf<Event.Send>()
        ui.setContent { FluentGlassTheme {
            Panel(s) {
                if (it is Event.Fill) s = s.copy(vote = it.vote)
                if (it is Event.Send) events.add(it)
            }
        } }
        ui.onNodeWithTag("decision.consent").assertDoesNotExist()
        tap("decision.rating.0.0")
        ui.onNodeWithTag("decision.submit").assertIsDisplayed().performClick()
        ui.runOnIdle {
            assertEquals(listOf(0,1), s.vote.ratings)
            assertEquals("submit",events.single().action)
        }
    }

    /** An available provider evaluates submitted notes without a separate consent control. */
    @Test fun enabledBallotUsesAutomaticAnalysis(): Unit {
        val round = DecisionRound("r", 1, "晚餐", listOf("粥", "面"), "invite", -1, false, false, false, "", 0)
        val screen = Screen(DecisionSnapshot(round, available = true), Page.Current,
            vote = DecisionVote(listOf(1, 1)), ready = true)
        ui.setContent { FluentGlassTheme { Panel(screen) {} } }

        ui.onNodeWithTag("decision.note").assertIsDisplayed()
        ui.onNodeWithTag("decision.consent").assertDoesNotExist()
        ui.onNodeWithTag("decision.submit").assertIsDisplayed()
    }
}
