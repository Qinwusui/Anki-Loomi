package com.anki.loomi.chat

import com.anki.loomi.model.*
import org.junit.Assert.*
import org.junit.Test

/** 验证真实协议到时间线的显示与累计已读资格，禁止从兼容文字猜测卡片。 */
class ChatCardTest {
    private val row = Message(id = "m", clientMsgId = "c", senderId = "partner", seq = 83, msgType = "text",
        contentMd = "我们决定好啦 · 周末  野餐", createdAt = 1797336000)
    private fun bubble(message: Message, search: String = ""): BubbleItem =
        buildChatItems(listOf(message), emptyList(), "me", search).filterIsInstance<BubbleItem>().single()

    @Test fun legacyOrMalformedTextCannotBecomeSystemResult() {
        assertNull(bubble(row).chatCard)
        assertNull(bubble(row.copy(botCard = "not json")).chatCard)
    }

    @Test fun resultAndCommentKeepTheSameUnreadSequence() {
        val card = ChatCard(BotIdentity.Xuan, "decision", "周末", selected = "野餐", unselected = listOf("看展"), pending = true)
        val message = row.copy(botCard = codec.encodeToString(card))
        val first = bubble(message, "看展")
        val completed = bubble(message.copy(botCard = codec.encodeToString(card.copy(body = "记得防晒", pending = false))), "防晒")
        assertEquals(first.stableKey, completed.stableKey)
        assertEquals(83L, completed.readableSequence())
        assertFalse(completed.mine)
        assertNull(bubble(message.copy(recalledAt = 7)).chatCard)
    }
}
