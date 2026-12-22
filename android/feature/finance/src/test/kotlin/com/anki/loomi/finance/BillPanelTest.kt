package com.anki.loomi.finance

import android.app.Application
import android.app.Notification
import android.app.NotificationManager
import android.content.ComponentName
import android.content.IntentFilter
import android.content.pm.PackageManager
import android.provider.Telephony
import org.robolectric.Shadows.shadowOf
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
import com.anki.loomi.model.TodoItem
import com.anki.loomi.model.Todo
import com.anki.loomi.model.Product
import androidx.compose.foundation.layout.Column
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

    /** 预览选图、关联和解绑都不会提交。实付与拆分类差一分必须阻断。 */
    @Test fun shoppingReviewIsExplicitAndCancelNeverConfirms(): Unit {
        val owner = Membership("me", Couple("pair", status = "active"))
        val account = Account("mine", "pair", "me", "personal", "钱包", 0, "CNY")
        val row = TodoItem("a", "me", 0, Todo("米", shopping = Product("日常","1","袋")))
        val notice = readBills(csv.toByteArray(), zone).first().copy(time = "2026-12-01 20:00:00")
        var s by mutableStateOf(CheckoutState(CheckoutForm(time = notice.time, account = "mine"),
            listOf(account), listOf(notice), scanned = listOf(225L)))
        val events = mutableListOf<CheckoutIntent>()
        var cancelled = false
        ui.setContent {
            FluentGlassTheme { Column {
                CheckoutPanel(s, owner, listOf(row), {}, {}, { cancelled = true }, {}) {
                    if (it is CheckoutIntent.Edit) s = s.copy(form = it.form) else events.add(it)
                }
            } }
        }
        fun click(tag: String) { ui.onNodeWithTag(tag).performSemanticsAction(SemanticsActions.OnClick) }
        ui.onNodeWithTag("pay.confirm").assertIsNotEnabled()
        click("pay.ocr.225")
        click("pay.notices")
        click("pay.link.0")
        ui.runOnIdle { assertEquals(notice, s.form.notice) }
        click("pay.notice.menu")
        click("pay.unlink")
        click("sheet.close")
        ui.runOnIdle {
            assertNull(s.form.notice)
            assertTrue(cancelled)
            assertTrue(events.isEmpty())
            assertEquals(listOf(notice), s.notices)
        }
        click("pay.split")
        ui.onNodeWithTag("pay.amount.0").performTextReplacement("1.25")
        ui.onNodeWithTag("pay.category.1").performTextReplacement("日用")
        ui.onNodeWithTag("pay.amount.1").performTextReplacement("0.99")
        ui.onNodeWithTag("pay.confirm").assertIsNotEnabled()
        ui.onNodeWithTag("pay.amount.1").performTextReplacement("1.00")
        ui.onNodeWithTag("pay.confirm").assertIsEnabled()
        click("pay.confirm")
        ui.runOnIdle { assertEquals(CheckoutIntent.Confirm(listOf(row), s.form), events.single()) }
    }

    /** 关联本人现有支出可以预览后解除，未决订单只能发出核对请求。 */
    @Test fun purchaseLinksAndRecoveryUseExplicitActions(): Unit {
        val owner = Membership("me", Couple("pair", status = "active", partnerId = "partner"))
        val account = Account("mine", "pair", null, "shared", "钱包", 0, "CNY")
        val row = TodoItem("a", "me", 1, Todo("米", shopping = Product("日常","1","袋")), assignee = "me")
        val form = CheckoutForm("3.00", "2026-12-01 20:00:00", account.id)
        val bill = form.plan(listOf(row), owner, listOf(account), zone)!!.single()
        val tx = Transaction("t", "pair", account.id, operatorId = "me", txType = "expense",
            amountCents = 300, occurredAt = bill.seconds, category = "日用")
        val held = HeldCheckout.create(owner,listOf(row),listOf(BillLine("o",1,0,bill,account.id)),null,null)
        val partner = tx.copy(id = "other", operatorId = "partner")
        var s by mutableStateOf(CheckoutState(form, listOf(account), zone = zone, duplicates = listOf(tx, partner)))
        val events = mutableListOf<CheckoutIntent>()
        ui.setContent {
            FluentGlassTheme { Column {
                CheckoutPanel(s, owner, listOf(row), {}, {}, {}, {}) {
                    if (it is CheckoutIntent.Edit) s = s.copy(form = it.form) else events.add(it)
                }
            } }
        }
        fun click(tag: String) { ui.onNodeWithTag(tag).performSemanticsAction(SemanticsActions.OnClick) }
        ui.onNodeWithTag("pay.match.other").assertExists()
        ui.onNodeWithTag("pay.match.menu.other").assertDoesNotExist()
        ui.runOnIdle { s = s.copy(form = form.copy(link = partner)) }
        ui.onNodeWithTag("pay.confirm").assertIsNotEnabled()
        ui.runOnIdle { s = s.copy(form = form) }
        click("pay.match.menu.t")
        click("pay.existing.t")
        ui.runOnIdle { assertEquals(tx, s.form.link) }
        click("sheet.back")
        ui.runOnIdle { assertNull(s.form.link); assertTrue(events.isEmpty()) }
        click("pay.match.menu.t")
        click("pay.existing.t")
        click("pay.confirm")
        ui.runOnIdle {
            assertEquals(CheckoutIntent.Confirm(listOf(row), form.copy(link = tx)), events.single())
            s = s.copy(held = held)
        }
        ui.onNodeWithTag("pay.confirm").assertDoesNotExist()
        click("pay.recover")
        ui.runOnIdle { assertEquals(CheckoutIntent.Recover(held), events.last()) }
    }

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

    @Test fun differenceRequiresPreviewThenConfirmation(): Unit {
        val owner = Membership("me", Couple("pair", status = "active"))
        val account = Account("mine", "pair", "me", "personal", "钱包", 900, "CNY")
        val bill = readBills(csv.toByteArray(), zone).first()
        val tx = Transaction("id1", "pair", "mine", operatorId = "me", txType = "expense",
            amountCents = 125, category = "餐饮", note = "猫店", occurredAt = bill.seconds)
        val base = BillState(owner, listOf(account), listOf(tx), account = "mine", reconciling = true)
        var state by mutableStateOf(base.copy(comparisons = base.compare(listOf(bill), zone)))
        var confirmed: Comparison? = null
        ui.setContent {
            FluentGlassTheme {
                ComparisonPanel(state, {}, {}) { action ->
                    if (action is ImportAction.Correct) confirmed = action.item
                    if (action is ImportAction.Edit) state = state.edit(action)
                }
            }
        }
        ui.onNodeWithTag("reconcile.results").performScrollToNode(hasTestTag("reconcile.preview.0"))
        ui.onNodeWithTag("reconcile.preview.0").assertIsEnabled().performSemanticsAction(SemanticsActions.OnClick)
        ui.runOnIdle {
            assertNotNull(state.correction)
            assertNull(confirmed)
        }
        ui.onNodeWithTag("reconcile.results").performScrollToNode(hasTestTag("reconcile.balance"))
        ui.onNodeWithTag("reconcile.balance").assertTextContains("8.00", substring = true)
        ui.onNodeWithTag("reconcile.confirm").performSemanticsAction(SemanticsActions.OnClick)
        ui.runOnIdle { assertEquals(100L, confirmed!!.posting!!.amount) }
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
            val drafts = PaymentInbox(pending = listOf(line.bill.copy(source = "微信通知")))
            dao.saveBillImports(rows + rows.map { drafts.snapshot(it.owner) })
            dao.put(Snapshot("me/one", "other", "safe"))
            for (row in rows) {
                dao.put(Snapshot(row.owner, "budgets", "local"))
                dao.put(Snapshot(row.owner, "recurring", "draft"))
                dao.put(Snapshot(row.owner, "assets", "holding"))
                dao.put(Snapshot(row.owner, "jars", "jar"))
                dao.put(Snapshot(row.owner, "places", "spot"))
                dao.saveAccounts(row.owner, emptyList())
                dao.saveTransactions(row.owner, emptyList())
            }
            val repair = line.copy(batch = "reconcile-batch", repair = BillRepair(Transaction(id = "id"), line.bill))
            dao.saveBillImports(listOf(repair.snapshot("me/one")))
            assertEquals(repair, codec.decodeFromString<BillLine>(dao.corrections("me/one").single()))
            assertTrue(dao.corrections("me/two").isEmpty())
            dao.clearOldFinance("me", "me/two")
            assertTrue(dao.corrections("me/one").isEmpty())
            assertNull(dao.read("me/one", "recurring"))
            assertNull(dao.read("me/one", "assets"))
            assertNull(dao.read("me/one", "jars"))
            assertNull(dao.read("me/one", "places"))
            assertEquals("spot", dao.read("me/two", "places"))
            assertEquals("spot", dao.read("you/one", "places"))
            assertEquals("holding", dao.read("me/two", "assets"))
            assertEquals("jar", dao.read("me/two", "jars"))
            assertEquals("holding", dao.read("you/one", "assets"))
            assertEquals("jar", dao.read("you/one", "jars"))
            assertEquals("draft", dao.read("me/two", "recurring"))
            assertEquals("draft", dao.read("you/one", "recurring"))
            assertNull(dao.read("me/one", "budgets"))
            assertEquals("local", dao.read("me/two", "budgets"))
            assertEquals("local", dao.read("you/one", "budgets"))
            assertNull(dao.read("me/one", "bill-notices"))
            assertEquals(drafts, codec.decodeFromString<PaymentInbox>(dao.read("me/two", "bill-notices")!!))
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

    @Test fun notificationCardAllowsReviewSkipAndImportWithoutPermission() {
        val item = readBills(csv.toByteArray(), zone).first().copy(source = "微信通知")
        var state by mutableStateOf(BillState(accounts = listOf(Account(id = "a")), account = "a",
            inbox = PaymentInbox(pending = listOf(item))))
        var pick = false
        var skip = ""
        ui.setContent {
            FluentGlassTheme {
                BillPanel(state, { pick = true }, {}) { action ->
                    when (action) {
                        is ImportAction.Edit -> state = state.edit(action)
                        is ImportAction.SkipNotice -> skip = action.digest
                        else -> error("未授权时不可写入")
                    }
                }
            }
        }
        fun click(tag: String) {
            ui.onNodeWithTag("import.list").performScrollToNode(hasTestTag(tag))
            ui.onNodeWithTag(tag).assertIsEnabled().performSemanticsAction(SemanticsActions.OnClick)
        }
        ui.onNodeWithText("猫店", substring = true).assertDoesNotExist()
        click("import.pick")
        click("payments.settings")
        ui.onNodeWithTag("payments.start").assertIsNotEnabled()
        ui.onNodeWithTag("sheet.back").performSemanticsAction(SemanticsActions.OnClick)
        click("payments.review")
        ui.onNodeWithTag("import.save").assertIsNotEnabled()
        click("import.line.menu.0")
        ui.onNodeWithTag("payments.skip.0").performSemanticsAction(SemanticsActions.OnClick)
        ui.runOnIdle {
            assertTrue(pick)
            assertEquals(item.digest, skip)
        }
    }

    @Test fun grantStillRequiresExplicitSourceAndRuleAndRevocationDisablesCapture() {
        val context = RuntimeEnvironment.getApplication()
        val service = ComponentName(context, PaymentListener::class.java)
        val manager = shadowOf(context.getSystemService(NotificationManager::class.java))
        manager.setNotificationListenerAccessGranted(service, true)
        assertTrue(context.paymentGranted())
        var accepted: PaymentRules? = null
        ui.setContent {
            FluentGlassTheme {
                BillPanel(BillState(settings = true), {}, {}) { action ->
                    if (action is ImportAction.Start) accepted = action.rules
                }
            }
        }
        fun click(tag: String) {
            ui.onNodeWithTag(tag).assertIsEnabled().performSemanticsAction(SemanticsActions.OnClick)
        }
        ui.onNodeWithTag("payments.start").assertIsNotEnabled()
        click("payments.source.Cmb")
        ui.onNodeWithTag("payments.start").assertIsNotEnabled()
        click("payments.example")
        ui.onNodeWithTag("payments.sample").performTextInput("支出5元，商户：小饭馆")
        click("payments.trial")
        ui.onNodeWithTag("payments.result").assertExists()
        ui.onNodeWithText("小饭馆", substring = true).assertDoesNotExist()
        click("payments.start")
        ui.runOnIdle { assertEquals(setOf(PaymentSource.Cmb), accepted?.enabled) }
        manager.setNotificationListenerAccessGranted(service, false)
        assertFalse(context.paymentGranted())
    }

    @Test fun customBankRejectsNonDefaultSmsClientEvenWithDisabledReceiver() {
        val context = RuntimeEnvironment.getApplication()
        val pm = context.packageManager
        val receiver = ComponentName("org.example.unlisted", "org.example.unlisted.Inbox")
        val shadow = shadowOf(pm)
        shadow.addReceiverIfNotPresent(receiver)
        shadow.addIntentFilterForReceiver(receiver, IntentFilter(Telephony.Sms.Intents.SMS_DELIVER_ACTION))
        val custom = PaymentSource.Custom
        val rules = PaymentRules(setOf(custom), mapOf(custom to "{方向}{金额}元"), receiver.packageName)
        assertNotEquals(receiver.packageName, Telephony.Sms.getDefaultSmsPackage(context))
        assertFalse(context.bankAllowed(rules))
        pm.setComponentEnabledSetting(receiver, PackageManager.COMPONENT_ENABLED_STATE_DISABLED,
            PackageManager.DONT_KILL_APP)
        assertFalse(context.bankAllowed(rules))
        // 另一包声明的接收器不会让选中的普通银行一同被拒绝。
        assertTrue(context.bankAllowed(rules.copy(customPackage = "org.example.another")))
    }

    @Test fun rejectNotificationsWithSensitiveExpandedOrSummaryContent() {
        val notification = Notification()
        notification.extras.putString(Notification.EXTRA_TITLE, "微信支付")
        notification.extras.putString(Notification.EXTRA_TEXT, "支付成功8元")
        assertNotNull(notification.paymentText(PaymentSource.WeChat))
        notification.extras.putString(Notification.EXTRA_TITLE, "好友")
        assertNull(notification.paymentText(PaymentSource.WeChat))
        notification.extras.putString(Notification.EXTRA_TITLE, "微信支付")
        for (field in listOf(Notification.EXTRA_BIG_TEXT, Notification.EXTRA_SUB_TEXT,
            Notification.EXTRA_TITLE_BIG, Notification.EXTRA_SUMMARY_TEXT)) {
            notification.extras.putString(field, "验证码")
            assertNull(notification.paymentText(PaymentSource.WeChat))
            notification.extras.remove(field)
        }
        notification.flags = Notification.FLAG_GROUP_SUMMARY
        assertNull(notification.paymentText(PaymentSource.WeChat))
    }

    /** 尚未发送和明确失败可放弃，未决必须先核对。 */
    @Test fun chatDraftMayOnlyBeDiscardedBeforeSubmissionOrAfterDefiniteFailure(): Unit {
        val bill = readBills(csv.toByteArray(), zone).first().copy(source = "聊天")
        val line = BillLine("draft", 1, 0, bill, "mine")
        var state by mutableStateOf(BillState(journal = listOf(line), batch = "draft"))
        ui.setContent { FluentGlassTheme { BillPanel(state, {}, {}) {} } }
        fun checkDiscardOption(): Unit {
            ui.onNodeWithTag("import.batch.menu").performSemanticsAction(SemanticsActions.OnClick)
            ui.onNodeWithTag("import.dropChat").performSemanticsAction(SemanticsActions.OnClick)
            ui.onNodeWithTag("import.dropChat.confirm").assertIsEnabled()
            ui.onNodeWithTag("import.dropChat.cancel").performSemanticsAction(SemanticsActions.OnClick)
        }
        checkDiscardOption()
        ui.runOnIdle { state = state.copy(journal = listOf(line.copy(stage = Stage.Failed))) }
        checkDiscardOption()
        ui.runOnIdle { state = state.copy(journal = listOf(line.copy(stage = Stage.Uncertain))) }
        ui.onNodeWithTag("import.batch.menu").assertDoesNotExist()
        ui.onNodeWithTag("import.dropChat").assertDoesNotExist()
        ui.onNodeWithTag("import.check.0").assertExists()
    }
}
