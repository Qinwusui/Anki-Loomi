package com.anki.loomi.chat

import com.anki.loomi.model.Message
import com.anki.loomi.model.Outgoing
import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneOffset

class ChatTimelineTest {
    private val zone = ZoneOffset.UTC

    @Test fun nudgeBoundaryAndSearchUseOriginalSequences() {
        val rows = (5L downTo 1).map { Message(id = "m$it", seq = it, senderId = "other", contentMd = NUDGE_SENTINEL) }
        val items = buildChatItems(rows, emptyList(), "me", unreadBoundary = 3)
        val groups = items.filterIsInstance<NudgeBannerItem>()
        assertEquals(listOf(3, 2), groups.map { it.count })
        assertEquals(5L, groups.first().readableSequence())
        assertTrue(groups.first().covers(3L))
        assertEquals("unread_3", items[1].stableKey)
        val hits = buildChatItems(rows, emptyList(), "me", "想你", unreadBoundary = 3)
        assertFalse(hits.any { it.stableKey.startsWith("unread_") })
        assertEquals(5L, hits.maxOf { it.readableSequence() })
    }

    @Test fun onlyVisiblePartnerMessagesAreReadable() {
        val base = Message(id = "p", senderId = "other", seq = 1)
        val rows = listOf(base.copy(id = "mine", senderId = "me", seq = 4),
            base.copy(id = "recall", recalledAt = 5, seq = 3), base.copy(id = "system", msgType = "system", seq = 2), base)
        val items = buildChatItems(rows, emptyList(), "me")
        assertEquals(1L, items.maxOf { it.readableSequence() })
    }
    private val today = LocalDate.of(2026, 12, 15)

    @Test
    fun optimisticPendingAndPersistedShareStableKeyWithoutDuplication() {
        val cid = "01941234-0000-7000-8000-000000000001"
        val pending = listOf(Pending(Outgoing(cid, "markdown", "在干嘛"), failed = false, queuedAtSec = 1797336000L))
        val itemsBefore = buildChatItems(emptyList(), pending, "me", "", zone, today)
        val bubbleBefore = itemsBefore.filterIsInstance<BubbleItem>().single()
        assertEquals(cid, bubbleBefore.stableKey)
        assertEquals(MsgStatus.Sending, bubbleBefore.status)

        val persisted = listOf(
            Message(id = "m1", senderId = "me", clientMsgId = cid, seq = 1, msgType = "markdown", contentMd = "在干嘛", createdAt = 1797336002L),
        )
        val itemsAfter = buildChatItems(persisted, pending, "me", "", zone, today)
        val bubblesAfter = itemsAfter.filterIsInstance<BubbleItem>()
        assertEquals(1, bubblesAfter.size)
        assertEquals(cid, bubblesAfter.single().stableKey)
        assertEquals(MsgStatus.Sent, bubblesAfter.single().status)
    }

    @Test
    fun dateDividersCompactSpacingAndQuotePreviewWorkCorrectly() {
        val tToday = today.atTime(10, 0).toEpochSecond(zone)
        val tYesterday = today.minusDays(1).atTime(20, 0).toEpochSecond(zone)
        val rows = listOf(
            Message(id = "m3", senderId = "me", clientMsgId = "c3", seq = 3, msgType = "quote", contentMd = "好呀", quoteMsgId = "m1", createdAt = tToday + 60),
            Message(id = "m2", senderId = "me", clientMsgId = "c2", seq = 2, msgType = "markdown", contentMd = "第二条", createdAt = tToday),
            Message(id = "m1", senderId = "partner", clientMsgId = "c1", seq = 1, msgType = "markdown", contentMd = "昨晚的约定", createdAt = tYesterday),
        )
        val items = buildChatItems(rows, emptyList(), "me", "", zone, today)
        assertTrue(items[0] is BubbleItem && (items[0] as BubbleItem).compactWithPrev)
        assertEquals("昨晚的约定", (items[0] as BubbleItem).quotePreview)
        assertTrue(items[2] is DateDividerItem && (items[2] as DateDividerItem).label == "今天")
        assertTrue(items[4] is DateDividerItem && (items[4] as DateDividerItem).label == "昨天")
    }
}
