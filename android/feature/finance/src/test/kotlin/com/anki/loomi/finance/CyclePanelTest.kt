package com.anki.loomi.finance

import android.app.Application
import android.content.Intent as PlatformIntent
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import com.anki.loomi.designsystem.FluentGlassTheme
import com.anki.loomi.designsystem.LocalMember
import com.anki.loomi.model.Membership
import java.time.ZoneOffset
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.annotation.GraphicsMode

/** 账本入口、确认、失败恢复及切换身份的界面集成。 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@ConscryptMode(ConscryptMode.Mode.OFF)
@Config(sdk = [30], application = Application::class, qualifiers = "w360dp-h760dp")
@OptIn(ExperimentalCoroutinesApi::class)
class CyclePanelTest {
    @get:Rule val ui = createComposeRule()
    private val store = CycleFixture()
    private val model = CycleModel(store.repository(), UnconfinedTestDispatcher())
    private val ledger = State(accounts = listOf(store.account), ledgerKey = store.member.key)

    private fun click(tag: String): Unit {
        ui.onNodeWithTag(tag).assertIsEnabled().performSemanticsAction(SemanticsActions.OnClick)
    }

    private fun open(): Unit {
        ui.setContent {
            FluentGlassTheme {
                CompositionLocalProvider(LocalMember provides store.member) {
                    LedgerContent(ledger, null, 0, {}, {}, {}, recurring = { close ->
                        CycleSheet(model.state.collectAsState().value, close, model::accept)
                    }) {}
                }
            }
        }
        ui.runOnIdle { model.accept(CycleAction.Refresh(store.member, ledger)) }
        click("finance.tools")
        click("cycle.open")
        ui.onNodeWithTag("cycle.name").performTextInput("房租")
        ui.onNodeWithTag("cycle.amount").performTextInput("12")
    }

    @Test fun saveRetryEditAndConfirmInAccountCurrency(): Unit {
        open()
        store.failWrite = true
        click("cycle.save")
        ui.onNodeWithTag("cycle.error").assertExists()
        ui.onNodeWithTag("cycle.amount").assertTextContains("12")
        store.failWrite = false
        click("cycle.save")
        val rule = ui.runOnIdle { model.state.value.rules.single() }
        val suffix = "${rule.id}.0"
        click("cycle.menu.${rule.id}")
        click("cycle.pause.${rule.id}")
        ui.runOnIdle { assertTrue(model.state.value.rules.single().paused) }
        click("cycle.menu.${rule.id}")
        click("cycle.pause.${rule.id}")
        click("cycle.draft.menu.$suffix")
        click("cycle.edit.$suffix")
        ui.onNodeWithTag("cycle.amount").performTextReplacement("21")
        click("cycle.save")
        ui.onNodeWithTag("cycle.preview.$suffix").assertTextContains("USD 21.00", substring = true)
            .assertTextContains("现金", substring = true)
        ui.onNodeWithTag("cycle.visibility.$suffix").assertTextContains("双方可见", substring = true)
        ui.runOnIdle {
            assertEquals(1200L, model.state.value.rules.single().template.amount)
            assertTrue(store.submitted.isEmpty())
        }
        click("cycle.draft.menu.$suffix")
        click("cycle.confirm.$suffix")
        ui.runOnIdle {
            assertEquals(2100L, store.submitted.single().amountCents)
            assertTrue(model.state.value.rules.single().pending.isEmpty())
        }
    }

    @Test fun invalidDateAndSwitchingPairClearOldInput(): Unit {
        open()
        ui.onNodeWithTag("cycle.anchor").performTextReplacement("2023-02-29")
        click("cycle.save")
        ui.onNodeWithTag("cycle.error").assertExists()
        ui.runOnIdle {
            assertNull(store.row)
            model.accept(CycleAction.Refresh(Membership(), ledger))
            assertNull(model.state.value.form)
            assertTrue(model.state.value.accounts.isEmpty())
        }
    }

    @Test fun timezoneChangeRechecksVisibleLedger(): Unit {
        var rechecks = 0
        ui.setContent {
            BudgetVisibility(store.member) { if (it == BudgetAction.Recheck) rechecks++ }
        }
        ui.runOnIdle {
            RuntimeEnvironment.getApplication().sendBroadcast(PlatformIntent(PlatformIntent.ACTION_TIMEZONE_CHANGED))
        }
        ui.runOnIdle { assertEquals(1, rechecks) }
    }

    @Test fun rollbackBetweenPreviewAndSubmitLeavesPanelUsableUntilDueAgain(): Unit {
        store.clock = store.clock.withZone(ZoneOffset.ofHours(8))
        open()
        click("cycle.save")
        val rule = ui.runOnIdle { model.state.value.rules.single() }
        val tag = "cycle.confirm." + rule.id + ".0"
        store.clock = store.clock.withZone(ZoneOffset.UTC)
        click("cycle.draft.menu.${rule.id}.0")
        click(tag)
        ui.runOnIdle {
            assertTrue(store.submitted.isEmpty())
            assertTrue(model.state.value.ready)
        }
        click("cycle.draft.menu.${rule.id}.0")
        ui.onNodeWithTag(tag).assertIsNotEnabled()
        ui.onNodeWithTag("cycle.preview." + rule.id + ".0").assertTextContains("2024-02-01", substring = true)
        store.clock = store.clock.withZone(ZoneOffset.ofHours(8))
        ui.runOnIdle { model.accept(CycleAction.Recheck) }
        click(tag)
        ui.runOnIdle { assertEquals(1, store.submitted.size) }
    }
}
