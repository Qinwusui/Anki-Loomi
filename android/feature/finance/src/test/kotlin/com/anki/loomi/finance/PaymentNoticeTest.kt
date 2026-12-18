package com.anki.loomi.finance

import com.anki.loomi.model.codec
import com.anki.loomi.model.Transaction
import java.time.ZoneId
import org.junit.Assert.*
import org.junit.Test

/** 只使用合成文本，验证通知访问的来源边界和不可回显规则。 */
class PaymentNoticeTest {
    private val zone = ZoneId.of("Asia/Shanghai")
    private val wx = PaymentSource.WeChat
    private val rule = PaymentRules(setOf(wx))
    private val input = "支付成功12.30元，商户：示例餐厅"
    private fun read(
        text: String = input, title: String = "微信支付", rules: PaymentRules = rule,
        source: PaymentSource = wx, granted: Boolean = true, session: String = "login",
    ): Bill? = PaymentInbox(rules, "login").recognize(
        source.pkg, granted, session, "fixture-notice-payload-7b32", 1_800_000_000_000, zone,
    ) { PaymentText(title, text) }

    @Test fun rejectedSourcesNeverReadText() {
        val inbox = PaymentInbox(rule, "login")
        for ((box, pkg) in listOf(inbox to "com.tencent.mm.fake", inbox to PaymentSource.Alipay.pkg,
            inbox.copy(rules = PaymentRules()) to wx.pkg, inbox.copy(activeSession = "") to wx.pkg)) {
            assertNull(box.recognize(pkg, true, "login", "id", 1000, zone) { error("拒绝后读取内容") })
        }
        assertNull(read(granted = false))
        assertNull(read(session = "other"))
        assertNull(read(title = "群聊"))
    }

    @Test fun onlyStructuredFieldsRemainAndDraftIsUnselected() {
        val bill = requireNotNull(read())
        assertEquals(1230L, bill.amount)
        assertEquals("示例餐厅", bill.merchant)
        assertEquals("支出", bill.direction)
        assertEquals(1_800_000_000, bill.seconds)
        assertFalse(bill.selected)
        assertTrue("通知时间" in bill.status)
        assertFalse(codec.encodeToString(bill).contains(input))
        assertTrue(bill.eventDigest.matches(Regex("[a-f0-9]{64}")))
        assertNotEquals(bill.digest, bill.eventDigest)
        val stored = PaymentInbox(rule, "login").add(bill).snapshot("me/pair").payload
        assertFalse(stored.contains("fixture-notice-payload-7b32"))
        assertFalse(stored.contains(input))
        val income = read("支付宝到账0.01元", "支付宝", PaymentRules(setOf(PaymentSource.Alipay)), PaymentSource.Alipay)
        assertEquals("收入", income?.direction)
        assertEquals(1L, income?.amount)
        assertEquals("", income?.merchant)
    }

    @Test fun secretsNonPaymentsAndMalformedAmountsAreDropped() {
        listOf("验证码", "驗證碼", "动态口令", "OTP", "余额提醒", "余額", "失败", "退款", "待支付", "登录",
            "支付密码", "卡号", "校验码", "code", "１３８００００００００", "123456", "撤销").forEach {
            assertNull(read("支付成功1元，商户：$it"))
        }
        listOf("支付成功0元", "支付成功-1元", "支付成功1.234元", "交易成功", "还款1元", "请求付款1元",
            "您有一笔新消息", "支付成功1元，支出2元", "支付成功1元" + "字".repeat(520)).forEach { assertNull(read(it)) }
    }

    @Test fun bankRequiresExplicitRuleAndTrialMasksAllValues() {
        val source = PaymentSource.Cmb
        val rule = """尾号\d{4}于{时间}{方向}{金额}元，商户：{商户}"""
        val bank = PaymentRules(setOf(source), mapOf(source to rule))
        val body = "尾号4321于2026-12-01 12:30:00支出8.12元，商户：小吃铺"
        assertFalse(PaymentRules(setOf(source)).valid)
        assertNull(read(body, "交易提醒", PaymentRules(setOf(source)), source))
        val bill = requireNotNull(read(body, "交易提醒", bank, source))
        assertEquals("2026-12-01 12:30:00", bill.time)
        assertEquals(812L, bill.amount)
        val payload = codec.encodeToString(bill)
        assertFalse("4321" in payload)
        val preview = requireNotNull(bank.trial(source, body, zone))
        assertTrue("支出" in preview)
        assertTrue(listOf("4321", "8.12", "小吃铺", "12:30").none { it in preview })
        assertNull(read(body.replace("12-01", "02-30"), "交易提醒", bank, source))
    }

    @Test fun templateRejectsBacktrackingInvalidFieldsAndExpiredBudget() {
        val base = "{方向}{金额}元"
        for (bad in listOf("(a+)+", ".*", """\d{999}""", "验证码", "123456", "x".repeat(100), "{金额}")) {
            assertFalse(PaymentRules(setOf(wx), mapOf(wx to bad + base)).valid)
        }
        assertFalse(PaymentRules(setOf(wx), mapOf(wx to "{金额}")).valid)
        var now = 0L
        assertNull(parsePayment(wx, "", input, 1000, zone) { now += 100_000_000; now })
    }

    @Test fun replayAndSkipDoNotRemoveUnrelatedDrafts() {
        val a = requireNotNull(read())
        val b = requireNotNull(read(input.replace("12.30", "42.00")))
        val inbox = PaymentInbox(rule, "login").add(a).add(a).add(b)
        assertEquals(2, inbox.pending.size)
        assertEquals(listOf(b), inbox.consume(setOf(a.digest)).add(a).pending)
        assertEquals(inbox, codec.decodeFromString<PaymentInbox>(inbox.snapshot("me/pair").payload))
    }

    @Test fun matchingFileCanLinkAndUnlinkWithoutSelectingTwice() {
        val notice = requireNotNull(read())
        val file = notice.copy(source = "微信", digest = "order")
        val s = BillState(inbox = PaymentInbox(pending = listOf(notice)))
        val rows = s.previewFiles(listOf(file, file.copy(amount = 20)), zone)
        assertEquals(notice.digest, rows.first().candidate?.digest)
        assertNull(rows.last().candidate)
        val linked = s.copy(rows = rows).edit(ImportAction.PairNotice(0))
        assertTrue(linked.rows.first().linked)
        assertTrue(linked.consumedNotices().isEmpty())
        val selected = linked.edit(ImportAction.Normal)
        assertEquals(setOf(notice.digest), selected.consumedNotices())
        assertTrue(selected.edit(ImportAction.PairNotice(0)).consumedNotices().isEmpty())
        assertEquals(setOf(notice.digest), s.edit(ImportAction.ReviewNotices).edit(ImportAction.Normal).consumedNotices())
    }

    @Test fun blockedPackagesNeverReadNotificationBody() {
        for (pkg in listOf("com.android.mms", "com.google.android.apps.messaging", "org.sample.sms")) {
            val custom = PaymentSource.Custom
            val rules = PaymentRules(setOf(custom), mapOf(custom to "{方向}{金额}元"), pkg)
            assertNull(rules.sourceFor(pkg, defaultSms = "org.sample.sms"))
        }
    }

    @Test fun reconnectRequiresFreshConsentButKeepsOldDrafts() {
        val draft = requireNotNull(read())
        val consent = PaymentConsent()
        val proof = consent.proof("login")
        val box = PaymentInbox(rule, proof).add(draft)
        consent.disconnect()
        for (reconnected in listOf(consent, PaymentConsent())) {
            assertNull(box.recognize(wx.pkg, true, reconnected.proof("login"), "new", 1000, zone) {
                error("旧授权失效")
            })
        }
        val paused = box.afterAccessChange(false)
        assertEquals(listOf(draft), paused.pending)
        assertNull(paused.afterAccessChange(true).recognize(wx.pkg, true, proof, "new", 1000, zone) {
            error("撤权后重连不得读取")
        })
    }

    @Test fun repeatedNotificationUpdatesAndSeparateEventsNeedDifferentReview() {
        val base = PaymentInbox(rule, "login")
        fun item(key: String, millis: Long) = requireNotNull(
            base.recognize(wx.pkg, true, "login", key, millis, zone) { PaymentText("微信支付", "支付成功5元") }
        )
        val first = item("a", 100000)
        val replay = item("a", 100500)
        val other = item("b", 101000)
        val inbox = base.add(first).add(replay).add(other)
        assertEquals(3, inbox.pending.size)
        val rows = BillState(inbox = inbox).edit(ImportAction.ReviewNotices).edit(ImportAction.Normal).rows
        assertEquals(2, rows.count { it.bill.selected })
        assertNotNull(rows.last().match)
        val original = Transaction("existing", "pair", "wallet", operatorId = "me",
            txType = "expense", amountCents = 500, category = "其他", note = "", occurredAt = first.seconds)
        val line = BillLine("batch", 1L, 0, first, "wallet", Stage.Saved, original)
        val history = reviewBills(listOf(replay, other), listOf(original), listOf(line), zone).selectNormal()
        assertFalse(history.first().bill.selected)
        assertTrue(history.last().bill.selected)
        assertNotNull(history.first().match)
        assertTrue(BillState(rows = history).edit(ImportAction.Toggle(0)).rows.first().bill.selected)
    }

    @Test fun manuallyChosenBankMustMatchEntirePackageAndRule() {
        val bank = PaymentSource.Custom
        val rules = PaymentRules(setOf(bank), mapOf(bank to "{方向}{金额}元"), "org.sample.bank")
        assertTrue(rules.valid)
        for (pkg in listOf("", "*", "org.sample.*", "org.sample.", "org.sample bank", wx.pkg)) {
            assertFalse(rules.copy(customPackage = pkg).valid)
        }
        val box = PaymentInbox(rules, "login")
        assertNull(box.recognize("org.sample.bank.copy", true, "login", "id", 2000, zone) { error("越权") })
        assertNull(box.copy(started = 3000).recognize("org.sample.bank", true, "login", "id", 2000, zone) { error("早于授权") })
        assertEquals(900L, box.recognize("org.sample.bank", true, "login", "id", 2000, zone) {
            PaymentText("交易通知", "支出9元")
        }?.amount)
    }
}
