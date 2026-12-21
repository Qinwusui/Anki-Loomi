package com.anki.loomi.chat

import com.anki.loomi.model.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test
import java.io.File
import java.io.IOException
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset

/** 注入虚拟时间与内存服务端，覆盖卡片不落盘、不自动发送和撤权边界。 */
@OptIn(ExperimentalCoroutinesApi::class)
class ChatCyclesTest {
    private val member = Membership("me", Couple("pair", status = "active", partnerId = "peer"))
    private val selection = CycleCardSelection("pair", "peer", "2026-12-01", listOf("pain"), 480)
    private val card = CycleCard("peer", selection.date, listOf(CycleCardItem("pain", "2 / 10")), false)
    private val pending = PendingCycleCard(selection, card, "initial")
    private val row = Message(
        id = "m1", coupleId = "pair", senderId = "me", clientMsgId = "key",
        msgType = "quote", contentMd = CYCLE_PLACEHOLDER, cycleCard = 1,
    )

    /** 除原始信封外，测试数据没有数据库或发件箱写入出口。 */
    private inner class Host(scope: CoroutineScope) {
        var state = State(items = buildChatItems(listOf(row), emptyList(), "me"))
        var draft = "原有文字"
        val effects = mutableListOf<String>()
        val sent = mutableListOf<CycleCardSend>()
        val received = mutableListOf<Message>()
        var previews = 0
        var reads = 0
        var receiveDelay = 0L
        var inspect: suspend () -> PendingCycleCard = { pending.copy(token = "new") }
        var read: suspend () -> Map<String, CycleCard> = { mapOf("m1" to card) }
        var reply: suspend (CycleCardSend) -> Message = { request ->
            val text = request.contentMd
            row.copy(clientMsgId = request.clientMsgId, contentMd = if (text.isEmpty()) CYCLE_PLACEHOLDER
                else "$CYCLE_PLACEHOLDER\n$text")
        }
        val cycles = ChatCycles(
            member = member,
            state = { state },
            reduce = { state = state.it() },
            emit = { effects.add(it) },
            launch = { scope.launch(block = it) },
            preview = { input, sid ->
                assertEquals("session", sid)
                assertEquals(selection, input)
                previews++
                inspect()
            },
            fetch = { query, sid ->
                assertEquals("session", sid)
                assertEquals(CycleCardQuery("pair", listOf("m1")), query)
                reads++
                CycleCardBatch(read())
            },
            send = { request, sid ->
                assertEquals("session", sid)
                sent.add(request)
                reply(request)
            },
            receive = { delay(receiveDelay); received.add(it) },
            clearSentText = { if (draft == it) draft = "" },
            clock = Clock.fixed(Instant.parse("2026-12-01T12:00:00Z"), ZoneOffset.UTC),
        )

        init {
            cycles.session("session")
            cycles.connected(true)
            cycles.active(true)
        }
    }

    @Test fun onlyFlaggedMessagesStripOnePrefixAndQuotesStayGeneric(): Unit {
        val messages = listOf(
            row.copy(contentMd = "$CYCLE_PLACEHOLDER\n$CYCLE_PLACEHOLDER\n附言"),
            row.copy(id = "m2", clientMsgId = "plain", cycleCard = 0),
            row.copy(id = "m3", clientMsgId = "gone", recalledAt = 1),
        )
        val items = buildChatItems(messages, emptyList(), "me").filterIsInstance<BubbleItem>()
        assertTrue(items.first().isCycleCard)
        assertEquals("$CYCLE_PLACEHOLDER\n附言", items.first().contentMd)
        assertEquals(CYCLE_PLACEHOLDER to null, summarizeBubbleQuote(items.first()))
        assertEquals(CYCLE_PLACEHOLDER to null, summarizeQuote(messages.first()))
        assertEquals(CYCLE_PLACEHOLDER, items[1].contentMd)
        assertFalse(items[1].isCycleCard)
        assertFalse(items[2].isCycleCard)
        assertEquals("", items[2].contentMd)
    }

    @Test fun leavingChatPreservesTheOriginalReferenceButNeverACard() = runTest {
        val h = Host(backgroundScope)
        val memory = ChatQuoteMemory()
        val original = h.state.items.filterIsInstance<BubbleItem>().single()
        memory.capture(member.key, State(quote = original))
        h.state = memory.restore(member.key, State(items = listOf(original)))
        h.cycles.attach(pending)
        assertEquals(original, h.state.quote)
        assertNull(h.state.pendingCycle)
        memory.capture(member.key, State(pendingCycle = pending, cycleCards = mapOf("m1" to card)))
        assertEquals(State(), memory.restore(member.key, State()))
        memory.capture(member.key, State(quote = original))
        assertNull(memory.restore("other", State()).quote)
    }

    @Test fun attachmentConflictOrInvalidFieldPreservesExistingDraft(): Unit = runTest {
        val h = Host(backgroundScope)
        val image = DraftInlineImage("[图片1]", File("image"))
        val quote = h.state.items.filterIsInstance<BubbleItem>().single()
        for (initial in listOf(State(urgent = true), State(quote = quote), State(draftImages = listOf(image)))) {
            h.state = initial
            h.cycles.attach(pending)
            assertEquals(initial, h.state)
        }
        h.cycles.attach(pending.copy(selection = selection.copy(fields = listOf("note"))))
        assertNull(h.state.pendingCycle)
        assertEquals(4, h.effects.size)
        assertEquals("原有文字", h.draft)
        assertTrue(Intent.Send().conflictsWithCycle())
        assertTrue(Intent.Send("贴纸").conflictsWithCycle())
        assertTrue(Intent.Quote(quote).conflictsWithCycle())
        assertTrue(Intent.Pierce.conflictsWithCycle())
        assertTrue(h.sent.isEmpty())
    }

    @Test fun onlineManualRetryUsesSameIdAndOriginalTokenWithoutDuplicateSend(): Unit = runTest {
        val h = Host(backgroundScope)
        val success = h.reply
        h.reply = { throw IOException() }
        h.cycles.attach(pending)
        runCurrent()
        assertTrue(h.state.cycleReady)
        h.cycles.submit("wrong", h.draft)
        assertTrue(h.sent.isEmpty())
        h.cycles.submit(pending.token, h.draft)
        h.cycles.submit(pending.token, h.draft)
        runCurrent()
        assertEquals(1, h.sent.size)
        assertEquals("原有文字", h.draft)
        assertEquals(pending, h.state.pendingCycle)
        h.cycles.connected(false)
        h.cycles.submit(pending.token, h.draft)
        assertFalse(h.state.cycleReady)
        h.reply = success
        h.cycles.connected(true)
        runCurrent()
        assertEquals(1, h.sent.size)
        h.cycles.submit(pending.token, h.draft)
        runCurrent()
        assertEquals(2, h.sent.size)
        assertEquals(h.sent.first(), h.sent.last())
        assertEquals("initial", h.sent.first().token)
        assertEquals("原有文字", h.sent.first().contentMd)
        assertEquals(1, h.received.size)
        assertNull(h.state.pendingCycle)
        assertEquals("", h.draft)
    }

    @Test fun onlineCardOnlyAndLateAcknowledgementDoNotClearNewText(): Unit = runTest {
        val h = Host(backgroundScope)
        h.draft = ""
        h.cycles.attach(pending)
        runCurrent()
        h.cycles.submit(pending.token, h.draft)
        h.draft = "新内容"
        runCurrent()
        assertEquals("", h.sent.single().contentMd)
        assertEquals(CYCLE_PLACEHOLDER, h.received.single().contentMd)
        assertEquals("新内容", h.draft)
        assertNull(h.state.pendingCycle)
    }

    @Test fun changedOrRevokedPreviewAndSendConflictRequireReselection(): Unit = runTest {
        val h = Host(backgroundScope)
        h.cycles.attach(pending)
        runCurrent()
        h.inspect = { pending.copy(card = card.copy(items = listOf(CycleCardItem("pain", "3 / 10")))) }
        h.cycles.invalidate()
        assertFalse(h.state.cycleReady)
        runCurrent()
        assertNull(h.state.pendingCycle)
        h.cycles.submit(pending.token, h.draft)
        assertTrue(h.sent.isEmpty())
        h.inspect = { throw RequestFailure(403, "失效") }
        h.cycles.attach(pending)
        runCurrent()
        assertNull(h.state.pendingCycle)
        h.inspect = { pending }
        h.reply = { throw RequestFailure(409, "变化") }
        h.cycles.attach(pending)
        runCurrent()
        h.cycles.submit(pending.token, h.draft)
        runCurrent()
        assertNull(h.state.pendingCycle)
        assertEquals(3, h.effects.size)
        assertEquals("原有文字", h.draft)
    }

    @Test fun onlyVisibleCardsSurviveUntilPauseOfflineRevocationOrRecall(): Unit = runTest {
        val h = Host(backgroundScope)
        h.read = { mapOf("m1" to card, "other" to card) }
        h.cycles.visible(listOf("other", "m1", "m1"))
        runCurrent()
        assertEquals(mapOf("m1" to card), h.state.cycleCards)
        h.cycles.active(false)
        assertTrue(h.state.cycleCards.isEmpty())
        h.cycles.active(true)
        runCurrent()
        assertEquals(2, h.reads)
        h.cycles.connected(false)
        assertTrue(h.state.cycleCards.isEmpty())
        h.cycles.connected(true)
        runCurrent()
        assertEquals(card, h.state.cycleCards["m1"])
        h.read = { emptyMap() }
        advanceTimeBy(30_001)
        assertTrue(h.state.cycleCards.isEmpty())
        h.read = { mapOf("m1" to card) }
        h.cycles.invalidate()
        runCurrent()
        assertEquals(card, h.state.cycleCards["m1"])
        h.cycles.reconcile(buildChatItems(listOf(row.copy(recalledAt = 2)), emptyList(), "me"))
        assertTrue(h.state.cycleCards.isEmpty())
        assertFalse(h.state.cycleLoading)
    }

    @Test fun leavingAfterAcknowledgementDoesNotCancelEnvelopePersistence(): Unit = runTest {
        val h = Host(backgroundScope)
        h.receiveDelay = 100
        h.cycles.attach(pending)
        runCurrent()
        h.cycles.submit(pending.token, h.draft)
        runCurrent()
        assertNull(h.state.pendingCycle)
        assertTrue(h.received.isEmpty())
        h.cycles.active(false)
        h.cycles.clear()
        advanceTimeBy(101)
        assertEquals(h.sent.single().clientMsgId, h.received.single().clientMsgId)
    }

    @Test fun realtimeConfirmationAfterLostResponsePreventsAccidentalResend(): Unit = runTest {
        val h = Host(backgroundScope)
        h.reply = { throw IOException() }
        h.cycles.attach(pending)
        runCurrent()
        h.cycles.submit(pending.token, h.draft)
        runCurrent()
        val saved = row.copy(clientMsgId = h.sent.single().clientMsgId, contentMd = "$CYCLE_PLACEHOLDER\n原有文字")
        h.cycles.reconcile(buildChatItems(listOf(saved), emptyList(), "me"))
        assertNull(h.state.pendingCycle)
        assertEquals("", h.draft)
        h.cycles.submit(pending.token, "另一条消息")
        runCurrent()
        assertEquals(1, h.sent.size)
    }

    @Test fun sessionChangeCancelsPendingReadsAndLeavesNoSensitiveState(): Unit = runTest {
        val h = Host(backgroundScope)
        h.read = { withContext(NonCancellable) { delay(100) }; mapOf("m1" to card) }
        h.cycles.visible(listOf("m1"))
        h.cycles.attach(pending)
        runCurrent()
        h.cycles.session(null)
        advanceTimeBy(101)
        assertTrue(h.state.cycleCards.isEmpty())
        assertNull(h.state.pendingCycle)
        assertFalse(h.state.cycleReady)
        assertFalse(h.state.cycleLoading)
        assertEquals("原有文字", h.draft)
    }

    /** 先附卡或先写指令都不能把本人输入附到对方可见的卡片上。 */
    @Test fun commandNeverBecomesACycleCaption(): Unit = runTest {
        for (first in listOf(false, true)) {
            val h = Host(backgroundScope)
            val command = if (first) "/问 私人问题" else "／记账 咖啡 12元"
            if (first) h.draft = command
            h.cycles.attach(pending)
            runCurrent()
            if (!first) h.draft = command
            h.cycles.submit(pending.token, h.draft)
            runCurrent()
            assertTrue(h.sent.isEmpty())
            assertEquals(command, h.draft)
            assertEquals(pending, h.state.pendingCycle)
            assertFalse(h.state.cycleSending)
            assertTrue(h.effects.isNotEmpty())
            h.draft = "普通附言"
            h.cycles.submit(pending.token, h.draft)
            runCurrent()
            assertEquals("普通附言", h.sent.single().contentMd)
        }
    }
}
