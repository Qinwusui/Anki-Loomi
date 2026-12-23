package com.anki.loomi

import android.app.Application
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import com.anki.loomi.designsystem.*
import com.anki.loomi.model.*
import com.anki.loomi.plaza.PlazaScreen
import com.anki.loomi.plaza.State
import java.time.LocalDate
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** 从未开放 AI 的广场进入，浏览、选择和预览不能越过费用与自动发送确认。 */
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w390dp-h844dp")
class OnDayUiTest {
    @get:Rule val ui = createComposeRule()

    @Test fun lostReceiptOffersQueryOrExplicitCancellationWithoutAnotherGenerate(): Unit {
        val actions = mutableListOf<DayIntent>()
        ui.setContent {
            FluentGlassTheme {
                DaySheet(DayView(LocalDate.of(2024, 2, 29), pending = "original"), false, {}, { actions.add(it) }) {}
            }
        }
        ui.onNodeWithTag("day.generate").assertDoesNotExist()
        ui.onNodeWithTag("day.menu").performClick()
        ui.onNodeWithTag("day.refresh").performClick()
        ui.runOnIdle { assertEquals(listOf(DayIntent.Refresh), actions) }
        ui.onNodeWithTag("day.menu").performClick()
        ui.onNodeWithTag("day.cancel").performClick()
        ui.runOnIdle { assertEquals(listOf(DayIntent.Refresh, DayIntent.Cancel), actions) }
    }

    @Test fun plazaToReviewAndCancel(): Unit {
        val member = Membership("me", Couple("p", status = "active", partnerId = "you"))
        val open = mutableStateOf("")
        val row = LifeSource("chat", "message", "聊天 · 海边", 1582905600)
        val state = mutableStateOf(DayView(LocalDate.parse("2024-02-29"), available = true).project(listOf(row)))
        val actions = mutableListOf<DayIntent>()
        val launcher = LifeAILauncher { feature, _, _ -> open.value = feature }
        ui.setContent {
            FluentGlassTheme {
                CompositionLocalProvider(LocalMember provides member, LocalLifeAI provides launcher) {
                    if (open.value == "on_day") DaySheet(state.value, false, {}, { event ->
                        actions.add(event)
                        val s = state.value
                        if (event is DayIntent.Toggle) state.value = s.copy(chosen = listOf(event.id))
                        if (event == DayIntent.Preview) state.value = s.copy(preview = LifePanel(
                            form = LifeRequest("preview","memoir", ids = s.chosen),
                            remote = LifeState(enabled = true, autoChat = true, features = listOf(LifeFeature("memoir", enabled = true)),
                                requestId = "r", preview = "核对文字", token = "t", sources = listOf(row))))
                    }) { open.value = "" }
                    else PlazaScreen(State()) {}
                }
            }
        }
        ui.onNodeWithTag("plaza.more").performClick()
        ui.onNodeWithTag("plaza.onDay").performClick()
        ui.onNodeWithTag("day.year.2020").assertExists()
        ui.onNodeWithTag("day.choose.chat").performScrollTo().performClick()
        ui.onNodeWithTag("day.generate").performScrollTo().performClick()
        ui.onNodeWithTag("day.cost").assertTextContains("费用", substring = true)
        ui.onNodeWithTag("day.audience").assertTextContains("自动发到双人聊天，双方可见", substring = true)
        ui.onNodeWithTag("day.confirm").assertIsEnabled()
        ui.onNodeWithTag("day.edit").performClick()
        ui.runOnIdle { assertEquals(listOf(DayIntent.Toggle("chat"),DayIntent.Preview,DayIntent.Edit),actions) }
    }
}
