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
import com.anki.loomi.model.JarBook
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

/** 从账本全部进入，测试存钱、提款与升级确认。 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@ConscryptMode(ConscryptMode.Mode.OFF)
@Config(sdk = [30], application = Application::class, qualifiers = "w360dp-h760dp")
@OptIn(ExperimentalCoroutinesApi::class)
class JarPanelTest {
    @get:Rule val ui = createComposeRule()
    private val store = JarFixture()
    private val model = JarModel(JarRepository(store), UnconfinedTestDispatcher(), Clock.systemUTC())

    private fun click(tag: String): Unit {
        ui.onNodeWithTag(tag).assertIsEnabled().performSemanticsAction(SemanticsActions.OnClick)
    }

    @Test fun ledgerToJarAndReviewedMigration(): Unit {
        val out = store.tx.copy(id = "out", amountCents = 501)
        val ledger = store.ledger.copy(transactions = listOf(store.tx, out))
        ui.setContent {
            FluentGlassTheme {
                CompositionLocalProvider(LocalMember provides store.member) {
                    LedgerContent(ledger, null, 0, {}, {}, {}, jars = { close ->
                        JarSheet(model.state.collectAsState().value, close, model::accept)
                    }) {}
                }
            }
        }
        ui.runOnIdle { model.accept(JarIntent.Open(store.member, ledger)) }
        click("finance.tools")
        ui.onNodeWithTag("jar.open").performScrollTo()
        click("jar.open")
        click("jar.new")
        ui.onNodeWithTag("jar.name").performTextInput("旅行")
        ui.onNodeWithTag("jar.amount").performTextInput("12")
        click("jar.save")
        val id = ui.runOnIdle { model.state.value.jars.single().info.id }
        click("jar.menu.$id")
        click("jar.deposit.$id")
        click("jar.tx.pay")
        ui.runOnIdle { assertEquals(0L, model.state.value.jars.single().balance) }
        click("jar.save")
        ui.runOnIdle { assertEquals(500L, model.state.value.jars.single().balance) }
        click("jar.menu.$id")
        click("jar.withdraw.$id")
        ui.onNodeWithTag("jar.tx.out").assertIsNotEnabled()
        ui.onNodeWithTag("jar.tx.pay").assertDoesNotExist()
        click("sheet.back")
        ui.runOnIdle {
            store.server = JarBook("pair", emptyList(), emptyList())
            model.accept(JarIntent.Open(store.member, ledger))
        }
        click("jar.review")
        ui.runOnIdle { assertEquals(0, store.posts) }
        click("jar.confirm")
        ui.runOnIdle {
            assertEquals(1, store.posts)
            assertEquals(500L, model.state.value.jars.single().balance)
            model.accept(JarIntent.Close)
            assertNull(model.state.value.wallet)
        }
    }

    @Test fun staleReviewRejectsConfirmationUntilLedgerReload(): Unit {
        ui.setContent { FluentGlassTheme { JarSheet(model.state.collectAsState().value, {}, model::accept) } }
        ui.runOnIdle { model.accept(JarIntent.Open(store.member, store.ledger)) }
        click("jar.new")
        ui.onNodeWithTag("jar.name").performTextInput("旅行")
        ui.onNodeWithTag("jar.amount").performTextInput("12")
        click("jar.save")
        val id = ui.runOnIdle { model.state.value.jars.single().info.id }
        click("jar.menu.$id")
        click("jar.deposit.$id")
        click("jar.tx.pay")
        click("jar.save")
        ui.runOnIdle { store.server = JarBook("pair", emptyList(), emptyList()) }
        for (changed in listOf(store.ledger.copy(loaded = false), store.ledger.copy(transactions = emptyList()))) {
            ui.runOnIdle { model.accept(JarIntent.Open(store.member, store.ledger)) }
            click("jar.review")
            ui.runOnIdle {
                model.accept(JarIntent.Open(store.member, changed))
                model.accept(JarIntent.Confirm)
                assertEquals(0, store.posts)
            }
            ui.onNodeWithTag("jar.error").assertExists()
            click("sheet.back")
        }
        click("jar.review")
        val transfer = ui.runOnIdle { model.state.value.wallet!!.archive.pending.last().id }
        click("jar.entry.menu.$transfer")
        click("jar.repair.$transfer")
        click("jar.repairConfirm")
        ui.runOnIdle { assertEquals(0, store.posts) }
        click("jar.confirm")
        ui.runOnIdle {
            assertEquals(1, store.posts)
            assertEquals(id, store.server?.items?.single()?.id)
        }
    }
}
