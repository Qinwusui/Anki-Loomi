package com.anki.loomi.finance

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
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
import org.robolectric.annotation.ConscryptMode
import java.time.YearMonth

/** 在本机 JVM 运行预览确认路径，避免向任何真实服务发请求。 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@ConscryptMode(ConscryptMode.Mode.OFF)
@Config(sdk = [30], application = Application::class, qualifiers = "w360dp-h760dp")
class AnalysisUiTest {
    @get:Rule val ui = createComposeRule()
    private val month = YearMonth.of(2026, 12)
    private val ready = BillSnapshot(autoChat = true, enabled = true, privatePreview = true)
    private val ledger = State(accounts = listOf(
        Account("a", "p", "me", "personal", name = "工资"),
        Account("b", "p", "partner", "personal", name = "对方"),
    ), month = month)
    private val initial = AnalysisState.open(Membership("me", Couple("p", status = "active")), ledger, month)
        .receive(ready, null)

    @Test fun authorizationRequiresSecondTap(): Unit {
        var state by mutableStateOf(initial)
        val actions = mutableListOf<AnalysisIntent>()
        ui.setContent {
            FluentGlassTheme { AnalysisPanel(state, emptyList(), {}, {}, { actions.add(it) }) }
        }
        ui.onNodeWithTag("bill.account.b").assertDoesNotExist()
        ui.onNodeWithTag("bill.confirm").assertDoesNotExist()
        ui.onNodeWithTag("bill.preview").performScrollTo().assertIsEnabled().performSemanticsAction(SemanticsActions.OnClick)
        ui.runOnIdle {
            assertEquals(AnalysisIntent.Preview, actions.single())
            state = initial.receive(ready.copy(requestId = "q", token = "once", preview = "摘要示例"), initial.preview())
        }
        ui.onNodeWithTag("bill.preview").assertDoesNotExist()
        ui.onNodeWithTag("bill.confirm").performScrollTo().assertIsEnabled().performSemanticsAction(SemanticsActions.OnClick)
        ui.runOnIdle { assertEquals(AnalysisIntent.Confirm, actions.last()) }
    }

    @Test fun partnersQuestionsCannotBeRemovedAndHistoryAllowsQuestions(): Unit {
        val report = BillReport(id = "j", shared = true, questions = listOf(
            BillQuestion("theirs", false), BillQuestion("mine", true)))
        val state = initial.receive(ready.copy(reports = listOf(report)), null).read("j")
        ui.setContent { FluentGlassTheme { AnalysisPanel(state, emptyList(), {}, {}, {}) } }
        ui.onNodeWithTag("bill.question.menu.theirs").assertDoesNotExist()
        ui.onNodeWithTag("bill.question.menu.mine").performScrollTo().performSemanticsAction(SemanticsActions.OnClick)
        ui.onNodeWithTag("bill.question.delete.mine").assertExists()
        ui.onNodeWithTag("bill.question").assertExists()
    }

    @Test fun switchToPersonalBeforeAsking(): Unit {
        val shared = BillReport("j", "g", shared = true)
        val mine = BillReport("p", "g", owner = true)
        val state = initial.receive(ready.copy(reports = listOf(shared, mine)), null).read("j")
        val events = mutableListOf<AnalysisIntent>()
        ui.setContent { FluentGlassTheme { AnalysisPanel(state, emptyList(), {}, {}, { events.add(it) }) } }
        ui.onNodeWithTag("bill.ask.private").performScrollTo().assertIsEnabled().performSemanticsAction(SemanticsActions.OnClick)
        ui.runOnIdle { assertEquals(AnalysisIntent.Read("p"), events.single()) }
    }

    /** 生成请求仍在等待响应时，可以直接取消当前编号。 */
    @Test fun activeRequestCanBeCancelledBeforeConfirmReturns(): Unit {
        val command = requireNotNull(initial.preview())
        val preview = initial.receive(ready.copy(requestId = "q", token = "one", preview = "摘要"), command)
        val state = preview.sending(preview.confirm())
        val events = mutableListOf<AnalysisIntent>()
        ui.setContent { FluentGlassTheme { AnalysisPanel(state, null, {}, {}, { events.add(it) }) } }
        ui.onNodeWithTag("bill.task.menu.q").performSemanticsAction(SemanticsActions.OnClick)
        ui.onNodeWithTag("bill.stop.q").assertIsEnabled().performSemanticsAction(SemanticsActions.OnClick)
        ui.runOnIdle { assertEquals(AnalysisIntent.CancelTask("q"), events.single()) }
    }

    @Test fun shareRequiresScopeConfirmationAndCanBeAbandoned(): Unit {
        val report = BillReport("private", month = "2026-12", owner = true, shared = true,
            privateReview = true, answer = "本份解读")
        var state by mutableStateOf(initial.receive(ready.copy(privatePreview = true, reports = listOf(report)), null).read(report.id))
        val events = mutableListOf<AnalysisIntent>()
        ui.setContent { FluentGlassTheme { AnalysisPanel(state, null, {}, {}, { events.add(it) }) } }
        ui.onNodeWithTag("bill.question").assertDoesNotExist()
        ui.onNodeWithTag("bill.share.confirm").assertDoesNotExist()
        ui.onNodeWithTag("bill.report.menu").performSemanticsAction(SemanticsActions.OnClick)
        ui.onNodeWithTag("bill.share").performSemanticsAction(SemanticsActions.OnClick)
        ui.runOnIdle {
            assertEquals(AnalysisIntent.Share, events.single())
            state = state.copy(sharing = state.share())
        }
        ui.onNodeWithTag("bill.share.scope").assertExists()
        ui.onNodeWithTag("bill.share.answer").assertTextEquals("本份解读")
        ui.onNodeWithTag("sheet.back").performSemanticsAction(SemanticsActions.OnClick)
        ui.runOnIdle { assertEquals(AnalysisIntent.Cancel, events.last()) }
    }

    @Test fun oldServiceShowsLocalOnlyWithoutGeneration(): Unit {
        val state = initial.receive(ready.copy(privatePreview = false), null)
        ui.setContent { FluentGlassTheme { AnalysisPanel(state, null, {}, {}, {}) } }
        ui.onNodeWithTag("bill.local").assertExists()
        ui.onNodeWithTag("bill.preview").assertDoesNotExist()
        ui.onNodeWithTag("bill.details").assertDoesNotExist()
    }

    @Test fun marksLocalAndCloudOnlyMonthsAtNewYear(): Unit {
        val january = month.plusMonths(1)
        var state by mutableStateOf(initial.copy(month = january, localLatest = january))
        ui.setContent { FluentGlassTheme { AnalysisPanel(state, null, {}, {}, {}) } }
        ui.onNodeWithTag("bill.month.localOnly").assertExists()
        ui.onNodeWithTag("bill.preview").assertDoesNotExist()
        ui.onNodeWithTag("bill.local").assertExists()
        ui.runOnIdle { state = initial.copy(month = january, cloudLatest = january) }
        ui.onNodeWithTag("bill.month.cloudOnly").assertExists()
        ui.onNodeWithTag("bill.local").assertDoesNotExist()
        ui.onNodeWithTag("bill.preview").assertIsEnabled()
    }
}
