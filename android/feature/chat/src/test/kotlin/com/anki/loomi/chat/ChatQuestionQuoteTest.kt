package com.anki.loomi.chat

import com.anki.loomi.model.Message
import com.anki.loomi.model.Outgoing
import com.anki.loomi.model.QuotedAnswer
import com.anki.loomi.model.encodeQuotedAnswers
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneOffset

class ChatQuestionQuoteTest {
    private val zone = ZoneOffset.UTC
    private val today = LocalDate.of(2026, 12, 15)
    private val answersJson = encodeQuotedAnswers(listOf(QuotedAnswer("me", "一直想你"), QuotedAnswer("ta", "想你了")))

    @Test fun pendingOutgoingRetainsQuestionSnapshot() {
        val cid = "01941234-0000-7000-8000-000000000099"
        val outgoing = Outgoing(
            cid, "quote", "我也想你",
            quoteQuestionId = "q1",
            quoteQuestionTitle = "今天最想说什么？",
            quoteQuestionAnswersJson = answersJson,
        )
        val bubble = buildChatItems(emptyList(), listOf(Pending(outgoing, false, 1797336000L)), "me", "", zone, today)
            .filterIsInstance<BubbleItem>().single()
        assertEquals("q1", bubble.quoteQuestion?.id)
        assertEquals("今天最想说什么？", bubble.quoteQuestion?.title)
        assertEquals(2, bubble.quoteQuestion?.answers?.size)
        assertTrue(bubble.quoteQuestion?.answers?.any { it.content == "想你了" } == true)
    }

    @Test fun persistedQuestionQuoteSurvivesTimelineRebuild() {
        val row = Message(
            id = "m1", senderId = "ta", clientMsgId = "c1", seq = 1, msgType = "quote",
            contentMd = "我也想你", createdAt = 1797336000L,
            quoteQuestionId = "q1", quoteQuestionTitle = "今天最想说什么？",
            quoteQuestionAnswersJson = answersJson,
        )
        val bubble = buildChatItems(listOf(row), emptyList(), "me", "", zone, today)
            .filterIsInstance<BubbleItem>().single()
        assertEquals("q1", bubble.quoteQuestion?.id)
        assertEquals("想你了", bubble.quoteQuestion?.answers?.last()?.content)
    }

    @Test fun pendingPostAndTransactionSnapshotsSurviveTimeline() {
        val post = Outgoing(
            "01941234-0000-7000-8000-000000000101", "quote", "好呀",
            quotePostId = "p1", quotePostAuthorId = "ta", quotePostTitle = "周末计划",
            quotePostExcerpt = "一起去看海", quotePostMediaId = "media-1",
        )
        val tx = Outgoing(
            "01941234-0000-7000-8000-000000000102", "quote", "记下了",
            quoteTxId = "t1", quoteTxType = "expense", quoteTxCategory = "餐饮",
            quoteTxAmountCents = 1234, quoteTxCurrency = "CNY", quoteTxAccountName = "零花钱",
            quoteTxOperatorId = "ta", quoteTxNote = "火锅", quoteTxOccurredAt = 1797385000,
            quoteTxReceiptMediaId = "receipt-1",
        )
        val items = buildChatItems(
            emptyList(),
            listOf(Pending(post, false, 1797336000L), Pending(tx, false, 1797336001L)),
            "me", "", zone, today,
        ).filterIsInstance<BubbleItem>()
        val postBubble = items.first { it.contentMd == "好呀" }
        assertEquals("p1", postBubble.quotePost?.id)
        assertEquals("周末计划", postBubble.quotePost?.title)
        assertEquals("media-1", postBubble.quotePost?.mediaId)
        val txBubble = items.first { it.contentMd == "记下了" }
        assertEquals("t1", txBubble.quoteTx?.id)
        assertEquals(1234L, txBubble.quoteTx?.amountCents)
        assertEquals("receipt-1", txBubble.quoteTx?.receiptMediaId)
    }

    @Test fun persistedPostAndTransactionQuotesSurviveTimelineRebuild() {
        val postRow = Message(
            id = "m1", senderId = "ta", clientMsgId = "c1", seq = 1, msgType = "quote",
            contentMd = "好呀", createdAt = 1797336000L,
            quotePostId = "p1", quotePostAuthorId = "ta", quotePostTitle = "周末计划",
            quotePostExcerpt = "一起去看海", quotePostMediaId = "media-1",
        )
        val txRow = Message(
            id = "m2", senderId = "me", clientMsgId = "c2", seq = 2, msgType = "quote",
            contentMd = "记下了", createdAt = 1797336001L,
            quoteTxId = "t1", quoteTxType = "income", quoteTxCategory = "工资",
            quoteTxAmountCents = 5000, quoteTxCurrency = "CNY", quoteTxAccountName = "储蓄",
            quoteTxOperatorId = "me", quoteTxNote = "本月", quoteTxOccurredAt = 1797385000,
            quoteTxReceiptMediaId = "receipt-1",
        )
        val items = buildChatItems(listOf(postRow, txRow), emptyList(), "me", "", zone, today)
            .filterIsInstance<BubbleItem>()
        val postBubble = items.first { it.contentMd == "好呀" }
        assertEquals("周末计划", postBubble.quotePost?.title)
        val txBubble = items.first { it.contentMd == "记下了" }
        assertEquals("income", txBubble.quoteTx?.txType)
        assertEquals(5000L, txBubble.quoteTx?.amountCents)
    }
}
