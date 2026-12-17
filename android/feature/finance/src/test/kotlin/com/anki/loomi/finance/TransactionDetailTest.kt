package com.anki.loomi.finance

import android.app.Application
import androidx.compose.runtime.CompositionLocalProvider
import com.anki.loomi.designsystem.LocalMember
import com.anki.loomi.model.Membership
import com.anki.loomi.model.Couple
import org.junit.Assert.assertEquals
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import com.anki.loomi.designsystem.FluentGlassTheme
import com.anki.loomi.model.Account
import com.anki.loomi.model.Transaction
import java.time.LocalDateTime
import java.time.ZoneId
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.annotation.GraphicsMode

/** 在本地 JVM 上验证只读成员也能点击流水查看完整账单。 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@ConscryptMode(ConscryptMode.Mode.OFF)
@Config(sdk = [30], application = Application::class, qualifiers = "w360dp-h760dp")
class TransactionDetailTest {
    @get:Rule val ui = createComposeRule()

    @Test fun tappingRowShowsMerchantAndBothTimes(): Unit {
        val at = LocalDateTime.of(2026, 12, 17, 20, 38, 27).atZone(ZoneId.systemDefault()).toEpochSecond()
        val tx = Transaction(id = "one", accountId = "cash", amountCents = 1800, txType = "expense",
            category = "餐饮", note = "大米先生", occurredAt = at, createdAt = at + 10)
        val state = State(accounts = listOf(Account("cash", name = "现金", poolType = "personal", currency = "CNY")),
            transactions = listOf(tx))
        ui.setContent { FluentGlassTheme { FinanceScreen(state) { error("查看不应修改账本") } } }
        ui.onNodeWithTag("finance.list").performScrollToNode(hasTestTag("tx.one"))
        ui.onNodeWithTag("tx.one").assertTextContains("大米先生")
        ui.onNodeWithTag("tx.one").performSemanticsAction(SemanticsActions.OnClick)
        ui.onNodeWithTag("tx.detail").assertExists()
        ui.onNodeWithTag("tx.detail.note").assertTextContains("大米先生", substring = true)
        ui.onNodeWithTag("tx.detail.occurred").assertTextContains("2026-12-17 20:38:27", substring = true)
        ui.onNodeWithTag("tx.detail.created").assertTextContains("2026-12-17 20:38:37", substring = true)
    }

    /** 有写权限时保留长按引用，避免同时打开详情面板。 */
    @Test fun longPressKeepsQuoteAction(): Unit {
        val member = Membership("me", Couple("pair", status = "active", partnerId = "other"))
        val state = State(transactions = listOf(Transaction(id = "one", note = "大米先生", amountCents = 1800)))
        var quoted = ""
        ui.setContent {
            FluentGlassTheme {
                CompositionLocalProvider(LocalMember provides member) {
                    FinanceScreen(state, onQuoteToChat = { quoted = it.id }) { error("引用不应修改账本") }
                }
            }
        }
        ui.onNodeWithTag("finance.list").performScrollToNode(hasTestTag("tx.one"))
        ui.onNodeWithTag("tx.one").performSemanticsAction(SemanticsActions.OnLongClick)
        ui.onNodeWithTag("tx.detail").assertDoesNotExist()
        ui.onNodeWithText("引用到聊天").performSemanticsAction(SemanticsActions.OnClick)
        ui.runOnIdle { assertEquals("one", quoted) }
    }
}
