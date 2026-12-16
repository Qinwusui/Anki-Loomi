package com.anki.loomi

import android.app.Application
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import com.anki.loomi.designsystem.*
import com.anki.loomi.model.*
import com.anki.loomi.settings.MyIntent
import com.anki.loomi.settings.MyScreen
import com.anki.loomi.settings.MyState
import java.time.LocalDate
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** 完全虚构的数据，不依赖实际登录或设备权限。 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(sdk = [35], application = Application::class, qualifiers = "w390dp-h844dp")
class MyCalendarTest {
    @get:Rule val ui = createComposeRule()
    private val today = LocalDate.of(2026, 5, 10)
    private val member = Membership("me", Couple(id = "pair", status = "active"))
    private val periods = listOf(90L, 62L, 34L, 6L).map {
        CyclePeriod(today.minusDays(it).toString(), today.minusDays(it - 4).toString())
    }
    private var data by mutableStateOf(MyState(CycleBook(periods = periods), loading = false, today = today))
    private val actions = mutableListOf<MyIntent>()
    private fun node(tag: String) = ui.onNodeWithTag(tag)
    private fun open(gender: String = "female", paired: Boolean = true) {
        ui.setContent {
            FluentGlassTheme {
                CompositionLocalProvider(LocalMember provides if (paired) member else Membership("me")) {
                    MyScreen(User("me", gender = gender), data, {}, null) { event ->
                        actions.add(event)
                        if (event is MyIntent.Save) data = data.copy(book = event.book.copy(revision = event.book.revision + 1))
                    }
                }
            }
        }
    }

    @Test fun glossaryOpensWithoutLosingDailyEntry() {
        open()
        node("cycle.calendar").assertIsDisplayed()
        node("cycle.term.period").performScrollTo().performClick()
        node("cycle.glossary").assertIsDisplayed()
        node("sheet.close").performClick()
        node("cycle.log").performScrollTo().performClick()
        node("cycle.spotting").performScrollTo().performClick()
        ui.onNodeWithText("点滴出血").performScrollTo().performClick()
        node("cycle.glossary").assertIsDisplayed()
        ui.onNodeWithText("读懂记录").assertIsDisplayed()
        ui.onNode(hasTestTag("sheet.close") and hasAnyAncestor(hasTestTag("cycle.glossary"))).performClick()
        node("cycle.glossary").assertDoesNotExist()
        node("cycle.save").performScrollTo().performClick()
        ui.runOnIdle {
            assertEquals(periods, data.book!!.periods)
            assertTrue(data.book!!.days.single().spotting)
        }
    }

    @Test fun maleHasOnlyAuthorizedCalendarAndLosesAccessImmediately() {
        open("male")
        node("me.settings").assertIsDisplayed()
        node("cycle.calendar").assertDoesNotExist()
        ui.runOnIdle { data = data.copy(partner = PartnerCycle(true, periods, true)) }
        node("cycle.calendar").assertIsDisplayed()
        node("cycle.term.expected").assertExists()
        node("cycle.term.ovulation").assertDoesNotExist()
        node("cycle.term.fertile").assertDoesNotExist()
        node("cycle.log").assertDoesNotExist()
        node("cycle.start").assertDoesNotExist()
        node("cycle.share").assertDoesNotExist()
        node("cycle.prev").performClick()
        node("cycle.date.2026-04-10").assertExists()
        ui.runOnIdle { data = data.copy(partner = null) }
        node("cycle.calendar").assertDoesNotExist()
        ui.runOnIdle { assertTrue(actions.isEmpty()) }
    }

    @Test fun unpairedOwnerCanRecordBothEndsAndDeleteOnlyAfterConfirmation() {
        open(paired = false)
        node("cycle.start").performScrollTo().performClick()
        ui.runOnIdle { assertEquals(CyclePeriod(today.toString()), data.book!!.periods.last()) }
        node("cycle.finish").performScrollTo().performClick()
        ui.runOnIdle { assertEquals(today.toString(), data.book!!.periods.last().end) }
        node("cycle.period.edit").performScrollTo().performClick()
        node("cycle.delete").performScrollTo().performClick()
        ui.runOnIdle { assertEquals(5, data.book!!.periods.size) }
        node("cycle.delete.confirm").performScrollTo().performClick()
        ui.runOnIdle { assertEquals(periods, data.book!!.periods) }
        node("cycle.share").assertDoesNotExist()
    }

    @Test fun sharingRequiresConfirmationAndRevocationIsDirect() {
        open()
        node("me.list").performScrollToNode(hasTestTag("cycle.share"))
        node("cycle.share").performClick()
        node("cycle.share.sheet").assertIsDisplayed()
        ui.runOnIdle { assertTrue(actions.isEmpty()) }
        node("cycle.share.confirm").performClick()
        ui.runOnIdle {
            assertEquals(MyIntent.Share(true), actions.single())
            data = data.copy(book = data.book!!.copy(sharing = true))
        }
        node("cycle.share").performScrollTo().performClick()
        ui.runOnIdle { assertEquals(MyIntent.Share(false), actions.last()) }
    }
}
