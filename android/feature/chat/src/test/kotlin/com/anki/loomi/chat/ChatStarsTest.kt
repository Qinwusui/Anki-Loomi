package com.anki.loomi.chat

import com.anki.loomi.model.ChatStar
import com.anki.loomi.model.Message
import org.junit.Assert.*
import org.junit.Test

/** 用户切换范围不得把个人标签带入共同收藏，冲突显示本机与线上两个版本。 */
class ChatStarsTest {
    @Test fun scopesAndConflicts(): Unit {
        val mine = ChatStar("mid", 9, false, "私人")
        val theirs = mine.copy(shared = true, tags = "一起", revision = "one")
        val copy = theirs.copy(tags = "待核对", revision = "")
        val rows = listOf(mine, theirs, copy).map { StarItem(it, "摘要") }
        assertEquals(listOf(theirs, copy), rows.inFolder(true, "").map { it.star })
        assertEquals(listOf(mine), rows.inFolder(false, "私").map { it.star })
        assertTrue(rows.inFolder(true, "私人").isEmpty())
        assertNull(rows.conflict(mine))
        assertEquals(theirs, rows.conflict(copy))
        assertNull(rows.conflict(theirs))
    }

    @Test fun previewsAndRestoration(): Unit {
        val original = Message("mid", "pair", "author", "key", 9, "text", "secret")
        assertNull(original.copy(recalledAt = 1).starPreview())
        assertEquals(CYCLE_PLACEHOLDER, original.copy(cycleCard = 1).starPreview())
        val memory = ChatQuoteMemory()
        val bubble = buildChatItems(listOf(original), emptyList(), "me").filterIsInstance<BubbleItem>().single()
        memory.capture("me/pair", State(quote = bubble))
        assertNull(memory.restore("me/pair", State()).quote)
        memory.capture("me/pair", State(quote = bubble))
        assertNull(memory.restore("me/pair", State(items = listOf(bubble.copy(recalled = true)))).quote)
        memory.capture("me/pair", State(quote = bubble))
        assertEquals("updated", memory.restore("me/pair", State(items = listOf(bubble.copy(contentMd = "updated")))).quote?.contentMd)
    }
}
