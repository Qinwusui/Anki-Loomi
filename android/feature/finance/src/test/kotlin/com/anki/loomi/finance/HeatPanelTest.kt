package com.anki.loomi.finance

import android.app.Application
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import com.anki.loomi.database.Snapshot
import com.anki.loomi.designsystem.FluentGlassTheme
import com.anki.loomi.designsystem.LocalMember
import com.anki.loomi.model.PlaceBook
import java.time.Clock
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.awaitCancellation
import kotlinx.coroutines.CompletableDeferred
import com.anki.loomi.model.PlaceChange
import com.anki.loomi.model.PlaceDraft
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.annotation.GraphicsMode

/** 走账本真实入口，检查按需授权、本机预览和前台取消。 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@ConscryptMode(ConscryptMode.Mode.OFF)
@Config(sdk = [30], application = Application::class, qualifiers = "w360dp-h760dp")
@OptIn(ExperimentalCoroutinesApi::class)
class HeatPanelTest {
    @get:Rule val ui = createComposeRule()
    private val store = HeatFixture()
    private val budget = object : BudgetStore {
        override fun owns(key: String): Boolean = key == store.member.key
        override suspend fun read(key: String): String? = null
        override suspend fun write(row: Snapshot): Unit = error("不得改预算")
    }
    private val model = HeatModel(PlaceRepository(store), budget, UnconfinedTestDispatcher(), Clock.systemUTC())
    private val open = HeatIntent.Open(store.member, store.ledger)

    private fun click(tag: String): Unit {
        ui.onNodeWithTag(tag).assertIsEnabled().performSemanticsAction(SemanticsActions.OnClick)
    }

    @Test fun dailyViewWithoutPermissionAndReviewedUpgrade(): Unit {
        ui.setContent {
            FluentGlassTheme {
                CompositionLocalProvider(LocalMember provides store.member) {
                    LedgerContent(store.ledger, null, 0, {}, {}, {}, heat = { close ->
                        HeatSheet(model.state.collectAsState().value, close, model::accept) {
                            model.accept(HeatIntent.Denied)
                        }
                    }) {}
                }
            }
        }
        ui.runOnIdle { model.accept(open) }
        ui.onNodeWithTag("finance.list").performScrollToNode(hasTestTag("finance.tools"))
        click("finance.tools")
        ui.onNodeWithTag("heat.open").performScrollTo()
        click("heat.open")
        click("heat.day.29")
        click("heat.edit.pay")
        click("heat.locate")
        ui.onNodeWithTag("heat.error").assertExists()
        ui.onNodeWithTag("heat.label").performTextInput("市场")
        ui.runOnIdle { assertEquals(0, store.sampled); assertTrue(store.local.isEmpty()) }
        click("heat.save")
        ui.runOnIdle {
            assertEquals("市场", store.local["pay"]?.label)
            store.remote = PlaceBook("pair", emptyList())
            model.accept(open)
        }
        click("heat.review.pay")
        ui.runOnIdle { assertEquals(0, store.posts) }
        click("heat.save")
        ui.runOnIdle { assertEquals(1, store.posts); assertTrue(store.local.isEmpty()) }
    }

    @Test fun conflictRefreshKeepsInputAndRequiresAnotherConfirmation(): Unit {
        store.remote = PlaceBook("pair", emptyList())
        ui.runOnIdle {
            model.accept(open)
            model.accept(HeatIntent.Edit("pay"))
            model.accept(HeatIntent.Label("新地点"))
            store.remote = PlaceBook("pair", listOf(PlaceChange("pair", "pay", 1, "另一台")))
            model.accept(HeatIntent.Save)
            model.accept(HeatIntent.Refresh)
            val editor = model.state.value.editor
            assertEquals("新地点", editor?.draft?.label)
            assertEquals("另一台", editor?.row?.place)
            assertEquals(1, store.posts)
            model.accept(HeatIntent.Save)
            assertEquals("新地点", store.remote?.items?.single()?.label)
        }
    }

    @Test fun ledgerEventBeforeReceiptDoesNotInterruptLocalCleanup(): Unit {
        val receipt = CompletableDeferred<Unit>()
        store.remote = PlaceBook("pair", emptyList())
        store.local = mapOf("pay" to PlaceDraft("本机"))
        store.afterWrite = { receipt.await() }
        ui.runOnIdle {
            model.accept(open)
            model.accept(HeatIntent.Edit("pay"))
            model.accept(HeatIntent.Save)
            model.accept(open.copy(ledger = store.ledger.copy(loaded = false)))
            model.accept(open)
            receipt.complete(Unit)
        }
        ui.runOnIdle {
            assertEquals(1, store.posts)
            assertTrue(store.local.isEmpty())
            assertEquals("本机", model.state.value.wallet?.labels?.get("pay"))
        }
    }

    @Test fun pausingCancelsNativeSampleAndStalePreviewCannotSubmit(): Unit {
        var released = false
        store.remote = PlaceBook("pair", emptyList())
        store.waitForFix = { try { awaitCancellation() } finally { released = true } }
        ui.runOnIdle {
            model.accept(open)
            model.accept(HeatIntent.Visible(true))
            model.accept(HeatIntent.Edit("pay"))
            model.accept(HeatIntent.Locate("pay"))
            assertEquals(1, store.sampled)
            model.accept(HeatIntent.Visible(false))
            assertTrue(released)
            model.accept(HeatIntent.Locate("pay"))
            assertEquals(1, store.sampled)
            model.accept(HeatIntent.Visible(true))
            model.accept(HeatIntent.Label("商场"))
            model.accept(open.copy(ledger = store.ledger.copy(transactions = emptyList())))
            model.accept(HeatIntent.Save)
            assertEquals(0, store.posts)
            model.accept(HeatIntent.Close)
            assertNull(model.state.value.wallet)
        }
    }
}
