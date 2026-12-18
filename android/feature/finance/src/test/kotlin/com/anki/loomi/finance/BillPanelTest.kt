package com.anki.loomi.finance

import android.app.Application
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.setValue
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.room.Room
import com.anki.loomi.database.LoomiDatabase
import com.anki.loomi.database.Snapshot
import com.anki.loomi.designsystem.FluentGlassTheme
import com.anki.loomi.model.Account
import com.anki.loomi.model.Couple
import com.anki.loomi.model.Membership
import com.anki.loomi.model.Transaction
import com.anki.loomi.model.codec
import java.time.ZoneId
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.annotation.GraphicsMode

/** 真正的表格解析、界面选择、档案分区与恢复，完全使用本地合成数据。 */
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@ConscryptMode(ConscryptMode.Mode.OFF)
@Config(sdk = [30], application = Application::class, qualifiers = "w360dp-h760dp")
class BillPanelTest {
    @get:Rule val ui = createComposeRule()
    private val csv = "交易时间,交易类型,交易对方,收/支,金额(元),当前状态,交易单号\n" +
        "2026-12-01,餐饮,猫店,支出,2.25,支付成功,000a\n" +
        "2026-12-01,餐饮,猫店,支出,2.25,支付成功,000a"
    private val zone = ZoneId.of("Asia/Shanghai")

    @Test fun selectingNormalOnlySavesOneAndCategoryIsApplied() {
        val account = Account("mine", "pair", "me", "personal", "钱包", 0, "CNY")
        var state by mutableStateOf(BillState(accounts = listOf(account), account = "mine",
            rows = reviewBills(readBills(csv.toByteArray(), zone), emptyList(), emptyList(), zone)))
        var confirmed = emptyList<Bill>()
        ui.setContent {
            FluentGlassTheme {
                BillPanel(state, {}, {}) { action ->
                    if (action == ImportAction.Save) confirmed = state.rows.map { it.bill }.filter { it.selected }
                    else if (action is ImportAction.Edit) state = state.edit(action)
                }
            }
        }
        fun click(tag: String) {
            ui.onNodeWithTag(tag).assertIsEnabled().performSemanticsAction(SemanticsActions.OnClick)
        }
        ui.onNodeWithTag("import.save").assertIsNotEnabled()
        click("import.normal")
        click("import.category")
        ui.onNodeWithTag("import.input").performTextInput("午饭")
        click("import.apply")
        click("import.save")
        ui.runOnIdle {
            assertEquals("午饭", confirmed.single().category)
            assertEquals(225L, confirmed.single().amount)
        }
    }

    @Test fun linkingRequiresSelectingOnesOwnExactTransaction() {
        val owner = Membership("me", Couple("pair", status = "active"))
        val bill = readBills(csv.toByteArray(), zone).first()
        val line = BillLine("batch", 1L, 0, bill, "own", Stage.Uncertain)
        val tx = Transaction("id1", "pair", "own", operatorId = "me", txType = "expense",
            amountCents = 225, category = "餐饮", note = "猫店", occurredAt = bill.seconds)
        val state = BillState(owner = owner, history = listOf(tx.copy(id = "id2", operatorId = "partner"), tx),
            journal = listOf(line), batch = "batch", checking = line)
        val actions = mutableListOf<ImportAction>()
        ui.setContent { FluentGlassTheme { BillPanel(state, {}, {}) { actions += it } } }
        ui.runOnIdle { assertTrue(actions.isEmpty()) }
        ui.onNodeWithTag("import.link.1").assertDoesNotExist()
        ui.onNodeWithTag("import.link.0").performSemanticsAction(SemanticsActions.OnClick)
        ui.runOnIdle { assertEquals(ImportAction.Link(tx), actions.single()) }
    }

    @Test fun archiveResumesUncertainRowsAndCleansOnlyThePreviousPair() = runTest {
        val db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), LoomiDatabase::class.java).build()
        try {
            val dao = db.archive()
            val line = BillLine("batch", 1, 1, readBills(csv.toByteArray(), zone).first(), "mine", Stage.Uncertain)
            val rows = listOf("me/one", "me/two", "you/one").map { line.snapshot(it) }
            dao.saveBillImports(rows)
            dao.put(Snapshot("me/one", "other", "safe"))
            for (row in rows) {
                dao.saveAccounts(row.owner, emptyList())
                dao.saveTransactions(row.owner, emptyList())
            }
            dao.clearOldFinance("me", "me/two")
            assertNull(dao.accounts("me/one"))
            assertNull(dao.transactions("me/one"))
            assertNotNull(dao.accounts("me/two"))
            assertNotNull(dao.transactions("you/one"))
            assertTrue(dao.billImports("me/one").isEmpty())
            assertEquals("safe", dao.read("me/one", "other"))
            assertEquals(line, codec.decodeFromString<BillLine>(dao.billImports("me/two").single()))
            assertEquals(1, dao.billImports("you/one").size)
        } finally {
            db.close()
        }
    }
}
