package com.anki.loomi.finance

import android.app.Application
import android.content.Intent as PlatformIntent
import org.robolectric.RuntimeEnvironment
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import com.anki.loomi.database.Snapshot
import com.anki.loomi.designsystem.FluentGlassTheme
import com.anki.loomi.designsystem.LocalMember
import com.anki.loomi.model.Account
import com.anki.loomi.model.Couple
import com.anki.loomi.model.Membership
import com.anki.loomi.model.Transaction
import com.anki.loomi.model.codec
import java.io.IOException
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.annotation.GraphicsMode
import org.robolectric.RobolectricTestRunner

/** 用同一屏幕模型贯穿入口、表单、保存和退款预览，持久化边界记录实际写入内容。 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@ConscryptMode(ConscryptMode.Mode.OFF)
@Config(sdk = [30], application = Application::class, qualifiers = "w360dp-h760dp")
class BudgetPanelTest {
    @get:Rule val ui = createComposeRule()
    private val member = Membership("me", Couple("pair", status = "active"))
    private val clock = Clock.fixed(Instant.parse("2024-02-03T10:00:00Z"), ZoneOffset.UTC)
    private val tx = Transaction("pay", "pair", "mine", txType = "expense", category = "餐饮",
        amountCents = 8100, occurredAt = clock.instant().epochSecond - 120)
    private val state = State(accounts = listOf(Account("mine", "pair", "me", "personal", "现金", 0, "CNY")),
        transactions = listOf(tx, tx.copy(id = "receive", txType = "income", amountCents = 1000,
            occurredAt = tx.occurredAt + 5)), loaded = true, ledgerKey = member.key)
    private var snapshot: Snapshot? = null
    private var offline = false
    private val store = object : BudgetStore {
        override fun owns(key: String): Boolean = key == member.key
        override suspend fun read(key: String): String? = snapshot?.takeIf { it.owner == key }?.payload
        override suspend fun write(row: Snapshot): Unit {
            if (offline) throw IOException()
            snapshot = row
        }
    }

    private fun click(tag: String): Unit {
        ui.onNodeWithTag(tag).assertIsEnabled().performSemanticsAction(SemanticsActions.OnClick)
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    private fun open(): Unit {
        val model = BudgetModel(store, UnconfinedTestDispatcher(), clock)
        ui.setContent {
            FluentGlassTheme {
                CompositionLocalProvider(LocalMember provides member) {
                    BudgetVisibility(member, model::accept)
                    LedgerContent(state, null, 0, {}, {}, {}) { close ->
                        BudgetSheet(model.state.collectAsState().value, close, model::accept)
                    }
                }
            }
        }
        ui.runOnIdle {
            model.accept(BudgetAction.Refresh(member, state))
        }
        ui.onNodeWithTag("finance.list").performScrollToNode(hasTestTag("finance.tools"))
        click("finance.tools")
        click("budget.open")
        ui.onNodeWithTag("budget.day").assertDoesNotExist()
        ui.onNodeWithTag("budget.total").performTextInput("100")
    }

    @OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
    @Test fun reconcileOpensFromAllAndUsesSameRefundArchive(): Unit {
        val model = BudgetModel(store, UnconfinedTestDispatcher(), clock)
        var files = false
        ui.setContent {
            FluentGlassTheme {
                CompositionLocalProvider(LocalMember provides member) {
                    LedgerContent(state, null, 0, {}, {}, {}, reconcile = { close, _ ->
                        ReconcileSheet(model.state.collectAsState().value, close, { files = true }, model::accept)
                    }) { }
                }
            }
        }
        ui.runOnIdle { model.accept(BudgetAction.Refresh(member, state)) }
        ui.onNodeWithTag("finance.list").performScrollToNode(hasTestTag("finance.tools"))
        click("finance.tools")
        click("reconcile.open")
        click("reconcile.refunds")
        click("budget.income.receive")
        click("budget.expense.pay")
        ui.runOnIdle { assertNull(snapshot) }
        click("budget.confirm")
        ui.runOnIdle {
            assertEquals(7100L, model.state.value.refundable["pay"])
            assertEquals("pay", codec.decodeFromString<BudgetBook>(snapshot!!.payload).refunds["receive"])
        }
        click("reconcile.files")
        ui.runOnIdle { assertTrue(files) }
    }

    @Test fun dateChangeAsksVisibleLedgerToRecheckEvenWithoutNewTransactions(): Unit {
        var rechecks = 0
        ui.setContent {
            BudgetVisibility(member) { if (it == BudgetAction.Recheck) rechecks++ }
        }
        ui.runOnIdle { RuntimeEnvironment.getApplication().sendBroadcast(PlatformIntent(PlatformIntent.ACTION_DATE_CHANGED)) }
        ui.runOnIdle { assertEquals(1, rechecks) }
    }

    @Test fun saveRetryAndRefundRequireConfirmation(): Unit {
        open()
        offline = true
        click("budget.save")
        ui.onNodeWithTag("budget.error").assertExists()
        ui.onNodeWithTag("budget.total").assertTextContains("100")
        offline = false
        click("budget.save")
        ui.runOnIdle {
            assertEquals(member.key, snapshot!!.owner)
            assertEquals(80, codec.decodeFromString<BudgetBook>(snapshot!!.payload).notified.single().percent)
        }
        click("budget.refunds")
        click("budget.income.receive")
        click("budget.expense.pay")
        ui.runOnIdle { assertTrue(codec.decodeFromString<BudgetBook>(snapshot!!.payload).refunds.isEmpty()) }
        click("budget.confirm")
        ui.runOnIdle { assertEquals("pay", codec.decodeFromString<BudgetBook>(snapshot!!.payload).refunds["receive"]) }
        ui.onNodeWithTag("budget.result").assertTextContains("29.00", substring = true)
        click("budget.refunds")
        click("budget.unlink.receive")
        ui.runOnIdle { assertTrue(codec.decodeFromString<BudgetBook>(snapshot!!.payload).refunds.isEmpty()) }
    }

    @Test fun advancedValidatesPeriodAndCategoryBeforePersisting(): Unit {
        open()
        click("budget.more")
        ui.onNodeWithTag("budget.day").performTextReplacement("32")
        click("budget.save")
        ui.runOnIdle { assertNull(snapshot) }
        ui.onNodeWithTag("budget.day").performTextReplacement("31")
        click("budget.add")
        ui.onNodeWithTag("budget.name.0").performTextInput("餐饮")
        ui.onNodeWithTag("budget.limit.0").performTextInput("50.01")
        click("budget.save")
        ui.runOnIdle {
            val plan = codec.decodeFromString<BudgetBook>(snapshot!!.payload).plans.single()
            assertEquals(31, plan.day)
            assertEquals(5001L, plan.terms.single().limits["餐饮"])
        }
    }
}
