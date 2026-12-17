package com.anki.loomi.finance

import android.app.Application
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.ui.Modifier
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import com.anki.loomi.designsystem.FluentGlassTheme
import com.anki.loomi.model.Account
import com.anki.loomi.model.TransactionInput
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.annotation.GraphicsMode

/** 本地 JVM 合成账单，验证账户过滤、跳过明细与重复项确认。 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@ConscryptMode(ConscryptMode.Mode.OFF)
@Config(sdk = [30], application = Application::class, qualifiers = "w360dp-h760dp")
class ReceiptEditorTest {
    @get:Rule val ui = createComposeRule()

    @Test fun confirmsDuplicatesOnlyAfterCheckingEachRow(): Unit {
        val row = ReceiptRow("2.00", "CNY", "expense", "2026-12-17 08:30:00", "交通", "地铁")
        val accounts = listOf(Account("shared", poolType = "shared", currency = "CNY", name = "共同"),
            Account("other", poolType = "personal", ownerUserId = "partner", currency = "CNY"))
        val sent = mutableListOf<List<TransactionInput>>()
        ui.setContent {
            FluentGlassTheme {
                Column(Modifier.verticalScroll(rememberScrollState())) {
                    ReceiptEditor(listOf(row, row), accounts, emptyList(), "me", false) { sent += it }
                }
            }
        }
        fun tap(tag: String): Unit {
            ui.onNodeWithTag(tag).assertIsEnabled().performSemanticsAction(SemanticsActions.OnClick)
        }
        ui.onNodeWithTag("receipt.account.0.other").assertDoesNotExist()
        ui.onNodeWithTag("receipt.confirm").assertIsNotEnabled()
        tap("receipt.account.0.shared")
        tap("receipt.account.1.shared")
        ui.onNodeWithTag("receipt.confirm").assertIsNotEnabled()
        tap("receipt.duplicates")
        ui.onNodeWithTag("receipt.confirm").assertIsEnabled()
        tap("receipt.toggle.1")
        ui.onNodeWithTag("receipt.duplicates").assertDoesNotExist()
        tap("receipt.toggle.1")
        ui.onNodeWithTag("receipt.confirm").assertIsNotEnabled()
        tap("receipt.duplicates")
        tap("receipt.confirm")
        ui.runOnIdle { assertEquals(listOf(200L, 200L), sent.single().map { it.amountCents }) }
    }
}
