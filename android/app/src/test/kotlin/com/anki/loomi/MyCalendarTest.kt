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
        node("cycle.save").assertIsDisplayed().performClick()
        ui.runOnIdle {
            assertEquals(periods, data.book!!.periods)
            assertTrue(data.book!!.days.single().spotting)
        }
    }

    @Test fun maleHasOnlyAuthorizedCalendarAndLosesAccessImmediately() {
        open("male")
        node("me.settings").assertIsDisplayed()
        node("cycle.calendar").assertDoesNotExist()
        ui.runOnIdle { data = data.copy(partner = PartnerCycle(true, periods,
            fields = listOf(CycleField.Period, CycleField.Expected),
            expected = CyclePeriod("2026-06-01", "2026-06-02"))) }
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
        node("cycle.start").assertIsDisplayed().performClick()
        ui.runOnIdle { assertEquals(CyclePeriod(today.toString()), data.book!!.periods.last()) }
        node("cycle.finish").performScrollTo().performClick()
        ui.runOnIdle { assertEquals(today.toString(), data.book!!.periods.last().end) }
        node("cycle.day.menu").performScrollTo().performClick()
        node("cycle.period.edit").performClick()
        node("cycle.delete").assertIsDisplayed().performClick()
        ui.runOnIdle { assertEquals(5, data.book!!.periods.size) }
        node("cycle.delete.confirm").assertIsDisplayed().performClick()
        ui.runOnIdle { assertEquals(periods, data.book!!.periods) }
        node("cycle.share").assertDoesNotExist()
    }

    @Test fun sharingRequiresConfirmationAndRevocationIsDirect() {
        open()
        node("me.list").performScrollToNode(hasTestTag("cycle.sharing.manage"))
        node("cycle.sharing.manage").performScrollTo().performClick()
        node("cycle.share").performClick()
        node("cycle.share.sheet").assertIsDisplayed()
        node("cycle.field.period").assertIsOn()
        node("cycle.field.expected").assertIsOn()
        node("cycle.field.note").assertIsOff()
        ui.runOnIdle { assertTrue(actions.isEmpty()) }
        node("cycle.share.confirm").performClick()
        ui.runOnIdle {
            val scope = defaultCycleScope(today)
            assertEquals(MyIntent.Share(true, scope, revision = 0), actions.single())
            data = data.copy(book = data.book!!.copy(sharing = true, scope = scope, revision = 1))
        }
        node("cycle.share.stop").performScrollTo().performClick()
        ui.runOnIdle { assertEquals(MyIntent.Share(false), actions.last()) }
    }

    @Test fun unknownSharingCanBeStoppedFromTodayAndManagement() {
        data = data.copy(sharingUnknown = true)
        open()
        node("cycle.quick.summary").assertTextContains("共享状态待核实")
        node("cycle.today.menu").performClick()
        node("cycle.quick.stop").assertIsEnabled().performClick()
        node("me.list").performScrollToNode(hasTestTag("cycle.sharing.manage"))
        node("cycle.sharing.manage").assertTextContains("共享状态待核实").performClick()
        node("cycle.share.stop").assertIsEnabled().performClick()
        node("cycle.share").assertDoesNotExist()
        ui.runOnIdle { assertEquals(listOf(MyIntent.Share(false), MyIntent.Share(false)), actions) }
    }

    @Test fun calculationRulesReturnToStatsAndPauseRemainsAvailable() {
        open(paired = false)
        node("me.list").performScrollToNode(hasTestTag("cycle.stats.toggle"))
        node("cycle.stats.toggle").performClick()
        ui.onNodeWithText("也不能用于避孕或诊断", substring = true).assertExists()
        node("cycle.rules").performScrollTo().performClick()
        node("cycle.rules.sheet").assertIsDisplayed()
        node("sheet.close").performClick()
        node("cycle.pause").performScrollTo().performClick()
        ui.runOnIdle { assertTrue((actions.single() as MyIntent.Save).book.paused) }
    }

    @Test fun addingNotesRequiresSeparateConfirmationAndPreviewDoesNotWrite() {
        open()
        node("me.list").performScrollToNode(hasTestTag("cycle.sharing.manage"))
        node("cycle.sharing.manage").performScrollTo().performClick()
        node("cycle.share").performClick()
        node("cycle.field.note").performScrollTo().performClick().assertIsOn()
        node("cycle.history.last3").performScrollTo().performClick()
        node("cycle.share.preview").performClick()
        ui.runOnIdle {
            val event = actions.single() as MyIntent.Preview
            assertEquals(CycleHistory.Last3, event.scope.history)
            data = data.copy(preview = PartnerCycle(authorized = true,
                fields = event.scope.fields, days = listOf(CycleDay(today.toString(), note = "示例记录"))))
        }
        node("cycle.preview.calendar").assertExists()
        node("cycle.shared.note").assertExists()
        node("cycle.share.preview.back").performClick()
        node("cycle.share.confirm").performClick()
        ui.runOnIdle { assertFalse(actions.any { it is MyIntent.Share }) }
        node("cycle.share.notes.confirm").performClick()
        ui.runOnIdle {
            val saved = actions.filterIsInstance<MyIntent.Share>().single()
            assertTrue(saved.notesConfirmed)
            assertTrue(CycleField.Note in saved.scope!!.fields)
        }
    }

    @Test fun backfillStartsAtSelectedDateAndPicksEndImmediately() {
        open(paired = false)
        node("cycle.date.2026-05-01").performScrollTo().performClick()
        node("cycle.day.menu").performScrollTo().performClick()
        node("cycle.period.add").performClick()
        node("cycle.picker.date.2026-05-03").performScrollTo().performClick()
        node("cycle.save").assertIsDisplayed().performClick()
        ui.runOnIdle { assertTrue(CyclePeriod("2026-05-01", "2026-05-03") in data.book!!.periods) }
    }

    @Test fun onlyExplicitPartnerFieldsAreShown() {
        data = data.copy(partner = PartnerCycle(authorized = true, fields = listOf(CycleField.Pain),
            days = listOf(CycleDay(today.toString(), pain = 0, mood = "私密", note = "不应展示"))))
        open("male")
        node("cycle.shared.pain").assertExists()
        node("cycle.shared.mood").assertDoesNotExist()
        node("cycle.shared.note").assertDoesNotExist()
        node("cycle.term.period").assertDoesNotExist()
        node("cycle.term.expected").assertDoesNotExist()
        node("cycle.log.today").assertDoesNotExist()
    }

    @Test fun ongoingDatesEndAtGrantorsTodayRegardlessOfViewerZone() {
        data = data.copy(partner = PartnerCycle(authorized = true, fields = listOf(CycleField.Period),
            periods = listOf(CyclePeriod("2026-05-08")), visibleThrough = "2026-05-09"))
        open("male")
        ui.onNodeWithText("当天没有可见内容").assertExists()
        node("cycle.date.2026-05-09").performScrollTo().performClick()
        ui.onNodeWithText("仍在进行", substring = true).assertExists()
    }
}
