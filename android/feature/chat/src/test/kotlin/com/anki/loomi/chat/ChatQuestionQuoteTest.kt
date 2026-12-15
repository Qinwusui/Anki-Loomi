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
}
