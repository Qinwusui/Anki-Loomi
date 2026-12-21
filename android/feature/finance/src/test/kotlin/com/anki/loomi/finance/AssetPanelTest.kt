package com.anki.loomi.finance

import android.app.Application
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import com.anki.loomi.designsystem.FluentGlassTheme
import com.anki.loomi.designsystem.LocalMember
import java.time.Clock
import java.io.IOException
import com.anki.loomi.model.RequestFailure
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.UnconfinedTestDispatcher
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.annotation.GraphicsMode

/** 从账本全部进入，旧接口只保存本机，升级后明确确认才同步。 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@ConscryptMode(ConscryptMode.Mode.OFF)
@Config(sdk = [30], application = Application::class, qualifiers = "w360dp-h760dp")
@OptIn(ExperimentalCoroutinesApi::class)
class AssetPanelTest {
    @get:Rule val ui = createComposeRule()
    private val store = AssetFixture()
    private val model = AssetModel(AssetRepository(store), UnconfinedTestDispatcher(), Clock.systemUTC())

    private fun click(tag: String): Unit {
        ui.onNodeWithTag(tag).assertIsEnabled().performSemanticsAction(SemanticsActions.OnClick)
    }

    @Test fun offlineShowsHistoryButRefreshDenialHidesData(): Unit {
        ui.setContent {
            FluentGlassTheme { AssetSheet(model.state.collectAsState().value, {}, model::accept) }
        }
        ui.runOnIdle { model.accept(AssetIntent.Open(store.member, store.ledger)) }
        click("asset.add.a")
        ui.onNodeWithTag("asset.name").performTextInput("测试股票")
        ui.onNodeWithTag("asset.units").performTextInput("2")
        ui.onNodeWithTag("asset.amount").performTextInput("10")
        click("asset.save")
        store.outage = IOException()
        click("asset.refresh")
        ui.onNodeWithTag("asset.offline").assertExists()
        ui.onNodeWithTag("asset.add.a").assertDoesNotExist()
        click("asset.history.a")
        ui.onNodeWithText("测试股票", substring = true).assertExists()
        ui.onNodeWithTag("asset.askDiscard").assertDoesNotExist()
        click("asset.back")
        store.outage = RequestFailure(403, "")
        click("asset.refresh")
        ui.onNodeWithTag("asset.list").assertDoesNotExist()
        ui.onNodeWithTag("asset.retry").assertExists()
        ui.runOnIdle { assertNull(model.state.value.wallet) }
    }

    @Test fun ledgerToLocalPurchaseRetryThenReviewedMigration(): Unit {
        ui.setContent {
            FluentGlassTheme {
                CompositionLocalProvider(LocalMember provides store.member) {
                    LedgerContent(store.ledger, null, 0, {}, {}, {}, assets = { close ->
                        AssetSheet(model.state.collectAsState().value, close, model::accept)
                    }) {}
                }
            }
        }
        ui.runOnIdle { model.accept(AssetIntent.Open(store.member, store.ledger)) }
        ui.onNodeWithTag("finance.list").performScrollToNode(hasTestTag("finance.tools"))
        click("finance.tools")
        click("asset.open")
        ui.onNodeWithTag("asset.add.b").assertDoesNotExist()
        click("asset.add.a")
        ui.onNodeWithTag("asset.name").performTextInput("测试股票")
        ui.onNodeWithTag("asset.units").performTextInput("2")
        ui.onNodeWithTag("asset.amount").performTextInput("10")
        store.fail = true
        click("asset.save")
        ui.onNodeWithTag("asset.error").assertExists()
        ui.onNodeWithTag("asset.amount").assertTextContains("10")
        store.fail = false
        click("asset.save")
        ui.runOnIdle {
            assertEquals(1, model.state.value.wallet?.pending?.size)
            store.server = emptyMap()
            model.accept(AssetIntent.Open(store.member, store.ledger))
        }
        click("asset.review.a")
        ui.onNodeWithTag("asset.confirm").assertIsEnabled()
        ui.runOnIdle { assertEquals(0, store.posts) }
        click("asset.confirm")
        ui.runOnIdle {
            assertEquals(1, store.posts)
            assertTrue(model.state.value.wallet!!.pending.isEmpty())
            model.accept(AssetIntent.Close)
            assertNull(model.state.value.wallet)
        }
    }
}
