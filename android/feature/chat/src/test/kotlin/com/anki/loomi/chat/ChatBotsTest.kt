package com.anki.loomi.chat

import com.anki.loomi.model.*
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDateTime
import java.time.ZoneId

/** 不连接真实服务器，验证命令边界、重试身份、草稿状态和取消行为。 */
class ChatBotsTest {
    private val member = Membership("me", Couple("pair", status = "active", partnerId = "other"))
    private val ledger = BotDraft("draft", 1, BotKind.Ledger,
        entries = listOf(BotEntry("cash", 1350, "expense", "餐饮", occurredAt = 1797000000)))
    private val accounts = listOf(BotAccount("cash", "现金", "personal"))
    private val question = "/记账 午餐13.50元"

    @Test fun onlyExplicitCommandsAreRecognized() {
        listOf("/未知", "//问", "谢谢 @小屿", "邮箱a@b.net", "https://a.b/", " /问 好", "@小屿明天",
            "`/画像`", "/问答 更多", "> /记账", "正文\n/记账 5").forEach { assertNull(it, botInput(it)) }
        assertEquals(BotCommand.Weekly, botInput("／周报")?.command)
        assertEquals(BotIdentity.Zhang, botInput(question)?.recipient)
        assertEquals(BotIdentity.Ji, botInput("＠小记 下一次纪念日")?.recipient)
        assertEquals("/问 你好", botInput("／问 你好 ")?.text)
        assertEquals("下一次纪念日", botInput("＠小记 下一次纪念日")?.body)
        assertFalse(State(preparingImages = true).botComposerEnabled())
    }

    @Test fun moneyAndEditableRulesDoNotRound() {
        assertEquals(120L, "1.20".botCents())
        assertEquals(123L, "1.23".botCents())
        listOf("0.009", "2e4", "-1", "0", "99999999999999999.99", "1,50").forEach { assertNull(it.botCents()) }
        assertEquals("123.45", 12345L.botMoney())
        assertNull(99L.withBotDate("2026-02-29"))
        assertEquals("2024-02-29", 99L.withBotDate("2024-02-29")!!.botDay())
        assertTrue(ledger.validForConfirm(setOf("cash")))
        assertFalse(ledger.validForConfirm(setOf("other")))
        val choice = BotDraft("x", 1, BotKind.Decision, title = "晚上", options = listOf("慢跑", " 看电影"))
        assertTrue(choice.validForConfirm(emptySet()))
        assertFalse(choice.copy(options = listOf("慢跑", " 慢跑")).validForConfirm(emptySet()))
        assertFalse(choice.copy(options = listOf("慢跑", "画".repeat(25))).validForConfirm(emptySet()))
    }

    @Test fun wireFormatKeepsExpenseAndPrivateDraftVersion() {
        val raw = codec.encodeToString(BotRequest("pair", "id", BotAction.Confirm, BotIdentity.Zhang, draft = ledger))
        assertTrue(raw.contains("\"account_id\":\"cash\""))
        assertTrue(raw.contains("\"type\":\"expense\""))
        assertTrue(raw.contains("\"bot\":\"zhang\""))
        assertTrue(raw.contains("\"amount_cents\":1350"))
        val empty = codec.decodeFromString<BotResult>("""{"status":"idle","bot":""}""")
        assertEquals(BotStatus.Idle, empty.status)
        assertNull(empty.draft)
    }

    private inner class Fixture(scope: CoroutineScope) {
        var restored = BotResult(BotStatus.Idle)
        val searches = mutableListOf<String>()
        var state = State(online = true)
        var text = question
        val sent = mutableListOf<BotRequest>()
        val notices = mutableListOf<String>()
        var result = BotResult(BotStatus.Draft, accounts, ledger)
        var failure: Int? = null
        var edits = 0
        val bots = ChatBots(
            member, { state }, { state = it(state) }, { scope.launch(block = it) }, { notices += it },
            { _, req ->
                if (req == null) restored
                else {
                    sent += req
                    failure?.let { throw RequestFailure(it, "失败") }
                    result
                }
            },
            { _, edit ->
                if (edit != null) edits++
                listOf(BotTrait("a", member.uid, "我的"), BotTrait("b", "other", "伴侣"))
            },
            { emptyList() }, { ReceiptScan("sanitized", emptyList()) }, { emptyList() }, { text = it }, { if (it == text) text = "" },
            memory = { searches += it },
        )
        init { bots.bind("session", member) }
    }

    @Test fun offlineAndOldServerNeverFallThroughToPartnerAndRetryUsesSameId() = runTest {
        val f = Fixture(this)
        f.state = f.state.copy(online = false)
        assertTrue(f.bots.intercept(question))
        assertEquals(question, f.text)
        assertTrue(f.sent.isEmpty())
        assertEquals("Local", f.state.bot.page?.name)
        f.bots.event(BotEvent.Open(null))
        f.state = f.state.copy(online = true)
        f.failure = 404
        assertTrue(f.bots.intercept(question))
        testScheduler.advanceUntilIdle()
        assertEquals(question, f.text)
        assertEquals("Local", f.state.bot.page?.name)
        f.bots.event(BotEvent.Open(null))
        f.failure = null
        assertTrue(f.bots.intercept(question))
        testScheduler.advanceUntilIdle()
        assertEquals(2, f.sent.size)
        assertEquals(f.sent.first().id, f.sent.last().id)
        assertEquals("", f.text)
        assertEquals(ledger, f.state.bot.draft)
        f.bots.event(BotEvent.Write(BotAction.Confirm))
        f.bots.event(BotEvent.Write(BotAction.Confirm))
        assertEquals(BotAction.Confirm, f.state.bot.busy)
        f.result = BotResult(BotStatus.Success, accounts, ledger)
        testScheduler.advanceUntilIdle()
        assertEquals(3, f.sent.size)
        assertTrue(f.state.bot.success)
        f.bots.event(BotEvent.DismissSuccess)
        assertNull(f.state.bot.draft)
    }

    @Test fun rewritingKeepsCardOnFailureAndCancelRemovesOnlyDraft() = runTest {
        val f = Fixture(this)
        f.bots.intercept(question)
        testScheduler.advanceUntilIdle()
        f.text = "这是另一条消息"
        f.failure = 400
        f.bots.event(BotEvent.Write(BotAction.Rewrite, "改为昨天"))
        assertEquals(BotAction.Rewrite, f.state.bot.busy)
        testScheduler.advanceUntilIdle()
        assertEquals(ledger, f.state.bot.draft)
        assertEquals("改为昨天", f.sent.last().text)
        f.failure = null
        f.result = BotResult(BotStatus.Cancelled)
        f.bots.event(BotEvent.Write(BotAction.Cancel))
        testScheduler.advanceUntilIdle()
        assertNull(f.state.bot.draft)
        assertEquals("这是另一条消息", f.text)
    }

    @Test fun replacementRequiresExplicitSecondConfirmation() = runTest {
        val f = Fixture(this)
        val choice = BotDraft("id", 1, BotKind.Decision, title = "晚上", options = listOf("慢跑", "看电影"))
        f.result = BotResult(BotStatus.Draft, accounts, choice)
        f.bots.intercept("/决定 晚上：慢跑、看电影")
        testScheduler.advanceUntilIdle()
        f.bots.event(BotEvent.Write(BotAction.Confirm, replace = true))
        assertEquals(1, f.sent.size)
        f.result = BotResult(BotStatus.Replace, accounts, choice.copy(version = 2))
        f.bots.event(BotEvent.Write(BotAction.Confirm))
        testScheduler.advanceUntilIdle()
        assertEquals(BotPage.Replace, f.state.bot.page)
        f.result = BotResult(BotStatus.Success, accounts, choice)
        f.bots.event(BotEvent.Write(BotAction.Confirm, replace = true))
        testScheduler.advanceUntilIdle()
        assertTrue(f.sent.last().draft!!.replace)
        assertEquals(2, f.sent.last().draft!!.version)
        assertNull(f.state.bot.draft)
    }

    @Test fun privatePagesDoNotSendAndForeignEditsAreIgnored() = runTest {
        val f = Fixture(this)
        f.bots.intercept("/画像")
        testScheduler.advanceUntilIdle()
        assertTrue(f.sent.isEmpty())
        assertEquals(2, f.state.bot.traits.size)
        f.bots.event(BotEvent.Correct("b", "尝试修改"))
        testScheduler.advanceUntilIdle()
        assertEquals(0, f.edits)
        f.bots.event(BotEvent.Correct("a", "新内容"))
        testScheduler.advanceUntilIdle()
        assertEquals(1, f.edits)
        f.bots.bind(null, Membership())
        assertEquals(BotUi(), f.state.bot)
    }

    @Test fun atRequiresSelectionAndSessionChangeCancelsDispatch() = runTest {
        val f = Fixture(this)
        val query = "@小记 下次纪念日"
        assertTrue(f.bots.intercept(query))
        assertTrue(f.sent.isEmpty())
        f.bots.event(BotEvent.Complete(query, BotIdentity.Ji))
        f.bots.intercept(query)
        f.bots.bind("replacement", member)
        testScheduler.advanceUntilIdle()
        assertTrue(f.sent.isEmpty())
        f.bots.event(BotEvent.Complete(query, BotIdentity.Ji))
        f.bots.intercept(query)
        testScheduler.advanceUntilIdle()
        assertEquals(BotIdentity.Ji, f.sent.single().bot)
    }

    /** 编辑时必须保留秒并拒绝自动进位的非法时间。 */
    @Test fun ledgerEditorAcceptsSeconds(): Unit {
        val stamp = 99L.withBotDate("2026-12-17 20:38:27")
        val expected = LocalDateTime.of(2026, 12, 17, 20, 38, 27).atZone(ZoneId.systemDefault())
        assertEquals(expected.toEpochSecond(), stamp)
        assertNull(99L.withBotDate("2026-12-17 24:00:00"))
        assertNull(99L.withBotDate("2026-12-17 20:38:60"))
    }

    /** 两张重叠票据不能被 AI 合并，也不能未经二次确认就写入。 */
    @Test fun duplicateScanNeedsExplicitConfirmation(): Unit = runTest {
        val f = Fixture(this)
        val row = ScannedPayment(1350, "支出", merchant = "大米先生")
        val batch = ledger.withPayments(listOf(row, row), accounts, 1797000000)
        assertEquals(listOf("大米先生", "大米先生"), batch.entries.map { it.note })
        f.result = BotResult(BotStatus.Draft, accounts, batch)
        f.bots.intercept(question)
        testScheduler.advanceUntilIdle()
        f.bots.event(BotEvent.Write(BotAction.Confirm))
        testScheduler.advanceUntilIdle()
        assertEquals(setOf(0, 1), f.state.bot.duplicates)
        assertEquals(1, f.sent.size)
        f.bots.event(BotEvent.Write(BotAction.Confirm))
        testScheduler.advanceUntilIdle()
        assertEquals(BotAction.Confirm, f.sent.last().action)
    }

    /** 最多 4 页、12 笔，拒绝超限后仍保留先前成功的页。 */
    @Test fun chatBatchIsAllOrNothing(): Unit {
        val page = ReceiptScan("safe", List(3) { ScannedPayment(1500, "支出") })
        val kept = List(3) { page }.appendScans(listOf(page), 12)
        assertEquals(4, kept.size)
        assertThrows(RequestFailure::class.java) { kept.appendScans(listOf(page), 12) }
        assertThrows(RequestFailure::class.java) {
            kept.take(3).appendScans(listOf(page.copy(payments = page.payments + page.payments)), 12)
        }
        assertEquals(12, kept.flatMap { it.payments }.size)
    }

    /** 同额不同方向不算重复，历史同日支出需要提示。 */
    @Test fun historyChecksAccountAndDirection(): Unit {
        val first = ledger.entries.single()
        val history = listOf(Transaction(accountId = first.accountId, txType = first.type, amountCents = first.amountCents,
            occurredAt = first.occurredAt))
        val draft = ledger.copy(entries = listOf(first, first.copy(type = "income"), first.copy(accountId = "other")))
        assertEquals(setOf(0), draft.duplicatePayments(history))
    }

    /** 多笔只上传结构化草稿，金额、商户和时间必须逐笔保留。 */
    @Test fun privateBatchAndAmbiguityNeverPublish(): Unit = runTest {
        val f = Fixture(this)
        val batch = "/记账 2026-01-02 12:35:07 米饭 13.50元，奶茶 9元"
        assertTrue(f.bots.intercept(batch))
        testScheduler.advanceUntilIdle()
        val request = f.sent.single()
        assertEquals("Stage", request.action.name)
        assertEquals("", request.text)
        val entries = requireNotNull(request.draft).entries
        assertEquals(listOf(1350L, 900L), entries.map { it.amountCents })
        assertEquals(listOf("米饭", "奶茶"), entries.map { it.note })
        assertEquals("2026-01-02 12:35:07", entries.first().occurredAt.ledgerTime())
        for (bad in listOf("/记账 1.236元", "/记账 饭 12 14", "/记账 1,50元",
            "/决定 晚餐：火锅、火锅", "／查账 昨天 今天", "/预算 -20", "/提醒 晚餐")) {
            val g = Fixture(this)
            assertTrue(bad, g.bots.intercept(bad))
            testScheduler.advanceUntilIdle()
            assertTrue(bad, g.sent.isEmpty())
            assertEquals(bad, "Clarify", g.state.bot.page?.name)
        }
    }

    /** 服务端绝不代替本机静默调用云模型，输入和结果都不发普通聊天。 */
    @Test fun unknownInputAsksBeforeCloudOrShare(): Unit = runTest {
        val f = Fixture(this)
        f.text = "/问 先做哪件好"
        assertTrue(f.bots.intercept(f.text))
        testScheduler.advanceUntilIdle()
        assertTrue(f.sent.isEmpty())
        assertEquals("Clarify", f.state.bot.page?.name)
        assertEquals("/问 先做哪件好", f.text)
    }

    /** 每次外发都需要预览。结果分享只带编号，失败不发送原问题或降级公开接口。 */
    @Test fun previewAndShareOnlyTheReviewedResult(): Unit = runTest {
        val f = Fixture(this)
        f.text = "/问 这周末吃点啥"
        f.bots.intercept(f.text)
        f.bots.event(BotEvent.Consult)
        f.bots.event(BotEvent.Share)
        assertTrue(f.sent.isEmpty())
        f.bots.event(BotEvent.PreviewCloud)
        assertEquals(f.text, f.state.bot.prompt)
        f.bots.event(BotEvent.Open(null))
        f.bots.event(BotEvent.Consult)
        assertTrue(f.sent.isEmpty())
        f.bots.intercept(f.text)
        f.bots.event(BotEvent.PreviewCloud)
        f.result = BotResult(BotStatus.Answered, answer = "一起做饭")
        f.bots.event(BotEvent.Consult)
        f.bots.event(BotEvent.Consult)
        testScheduler.advanceUntilIdle()
        val request = f.sent.single()
        assertTrue(request.consent)
        assertEquals(f.text, request.text)
        assertEquals(BotPage.Answer, f.state.bot.page)
        assertEquals("一起做饭", f.state.bot.answer)
        f.bots.event(BotEvent.Share)
        f.bots.event(BotEvent.Share)
        testScheduler.advanceUntilIdle()
        assertEquals(2, f.sent.size)
        assertEquals(request.id, f.sent.last().source)
        assertEquals("", f.sent.last().text)
        assertEquals("", f.text)
    }

    /** 断网仍能打开本机购物表单，取消、换号和完成绝不当成普通发信。 */
    @Test fun editorHandoffWorksOffline(): Unit = runTest {
        val f = Fixture(this)
        f.text = "/购物 牛奶 2瓶"
        f.state = f.state.copy(online = false)
        f.bots.intercept(f.text)
        assertEquals(CommandForm.Product("牛奶", "2", "瓶"), f.state.bot.form)
        f.bots.event(BotEvent.FinishForm(false))
        assertEquals("/购物 牛奶 2瓶", f.text)
        f.bots.intercept(f.text)
        f.bots.event(BotEvent.FinishForm(true))
        assertEquals("", f.text)
        assertTrue(f.sent.isEmpty())
        f.bots.bind(null, Membership())
        assertEquals(BotUi(), f.state.bot)
    }

    /** 只有结构完整的建议能填回本机，填回仍不执行写入。 */
    @Test fun cloudSuggestionMustPassLocalValidation(): Unit = runTest {
        for (proposal in listOf("/记账 星冰乐 13.006元", "/记账 星冰乐 13.50元")) {
            val f = Fixture(this)
            val original = "/问 不知道怎么记"
            f.text = original
            f.bots.intercept(original)
            f.bots.event(BotEvent.PreviewCloud)
            f.result = BotResult(BotStatus.Answered, answer = proposal)
            f.bots.event(BotEvent.Consult)
            testScheduler.advanceUntilIdle()
            f.bots.event(BotEvent.UseSuggestion)
            assertEquals(if (proposal.endsWith("50元")) proposal else original, f.text)
            assertEquals(BotAction.Consult, f.sent.single().action)
            assertNull(f.state.bot.draft)
        }
    }

    /** 私有指令与引用混用时阻止普通发送。服务缺失时保留输入且不经旧路由降级。 */
    @Test fun oldServerOrAttachmentCannotPublish(): Unit = runTest {
        val f = Fixture(this)
        f.state = f.state.copy(preparingImages = true)
        assertTrue(f.bots.intercept(f.text))
        assertTrue(f.sent.isEmpty())
        f.state = f.state.copy(preparingImages = false)
        f.text = "/问 怎么做比较好"
        f.failure = 404
        f.bots.intercept(f.text)
        f.bots.event(BotEvent.PreviewCloud)
        f.bots.event(BotEvent.Consult)
        testScheduler.advanceUntilIdle()
        assertEquals(BotAction.Consult, f.sent.single().action)
        assertEquals(BotPage.Clarify, f.state.bot.page)
        assertEquals("/问 怎么做比较好", f.text)
        assertNull(f.state.bot.draft)
    }

    /** 旧服务仍能读到已有草稿，私有确认和取消均不支持时保留该草稿并允许本机操作。 */
    @Test fun unsupportedRecoveredDraftDoesNotBlockLocalCommands(): Unit = runTest {
        val f = Fixture(this)
        f.restored = BotResult(BotStatus.Draft, accounts, ledger)
        testScheduler.advanceUntilIdle()
        assertEquals(ledger, f.state.bot.draft)
        f.failure = 404
        for (action in listOf(BotAction.Confirm, BotAction.Cancel)) {
            f.bots.event(BotEvent.Write(action))
            testScheduler.advanceUntilIdle()
            assertEquals(ledger, f.state.bot.draft)
            assertFalse(f.state.bot.success)
        }
        assertEquals(listOf(BotAction.Confirm, BotAction.Cancel), f.sent.map { it.action })
        assertTrue(f.state.bot.unsupported)
        f.bots.event(BotEvent.FoldDraft)
        assertTrue(f.state.bot.folded)
        f.state = f.state.copy(online = false)
        for (text in listOf("/购物 牛奶", "/日程 明天 10:00 开会", "/预算 200")) {
            f.text = text
            assertTrue(f.bots.intercept(text))
            assertNotNull(f.state.bot.form)
            f.bots.event(BotEvent.FinishForm(false))
            assertEquals(ledger, f.state.bot.draft)
        }
        f.bots.intercept("/回忆 海边")
        assertEquals(listOf("海边"), f.searches)
        f.bots.event(BotEvent.FoldDraft)
        assertFalse(f.state.bot.folded)
        assertEquals(ledger, f.state.bot.draft)
        assertEquals(2, f.sent.size)
    }

    @Test fun ledgerQueryViaAnotherAssistantStillProtectsLegacyAnswer(): Unit = runTest {
        val f = Fixture(this)
        f.text = "/问 查账 今天"
        f.result = BotResult(BotStatus.Answered, answer = "私人流水")
        assertTrue(f.bots.intercept(f.text))
        testScheduler.advanceUntilIdle()
        assertNotNull(f.sent.single().filter)
        assertTrue(f.state.bot.ledgerAnswer)
    }
}
