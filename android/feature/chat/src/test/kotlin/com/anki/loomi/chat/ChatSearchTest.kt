package com.anki.loomi.chat

import com.anki.loomi.model.*
import com.anki.loomi.database.StoredMessage
import java.time.ZoneId
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

/** 组合筛选只使用本机已投递的、当前可见的消息快照。 */
class ChatSearchTest {
    private val tx = Message("m", "pair", "partner", "c", 17, "text", "报销",
        quoteTxId = "t", quoteTxCategory = "餐饮", quoteTxNote = "Milk Tea",
        quoteTxCurrency = "USD", quoteTxAmountCents = 1234, createdAt = 1710054000)

    @Test fun keywordIncludesOriginalBillNoteButExcludesRecall(): Unit {
        val rows = listOf(tx, tx.copy(id = "gone", seq = 18, recalledAt = 19))
        val hits = buildChatItems(rows, emptyList(), "me", "milk").filterIsInstance<BubbleItem>()
        assertEquals(listOf("m"), hits.map { it.messageId })
    }

    private val member = Membership("me", Couple("pair", status = "active", partnerId = "partner"))
    private val zone = ZoneId.of("America/New_York")

    @Test fun ordinaryQuoteMatchesOnlyReplyTextBeforeAndAfterParentRecall(): Unit {
        val reply = Message("reply", "pair", "me", "client", 25, "quote", "明天见", quoteMsgId = "parent")
        val text = SearchFilters("明天", type = SearchType.Text).compile(zone)
        assertEquals("明天见", text.hit(reply, member)?.preview)
        assertEquals("明天见", text.hit(reply.copy(quoteMsgId = null), member)?.preview)
        assertNull(text.hit(reply.copy(recalledAt = 99), member))
        assertNull(text.hit(reply.copy(quoteQuestionId = "q"), member))
        assertNull(text.hit(reply.copy(quotePostId = "p"), member))
        assertNull(text.hit(reply.copy(quoteTxId = "t"), member))
        assertNull(SearchFilters("parent", type = SearchType.Text).compile(zone).hit(reply, member))
    }

    @Test fun springForwardDayUsesLocalMidnightsAndExactMinorUnits(): Unit {
        val filters = SearchFilters("milk", SearchSender.Partner, SearchType.Card,
            from = "2024-03-10", until = "2024-03-10", amount = "12.34", currency = "usd")
        val query = filters.compile(zone)
        fun found(row: Message) = query.hit(row, member) != null
        assertTrue(found(tx.copy(createdAt = 1710046800)))
        assertFalse(found(tx.copy(createdAt = 1710046799)))
        assertTrue(found(tx.copy(createdAt = 1710129599)))
        assertFalse(found(tx.copy(createdAt = 1710129600)))
        assertFalse(found(tx.copy(senderId = "me")))
        assertFalse(found(tx.copy(senderId = "other")))
        assertFalse(found(tx.copy(coupleId = "other")))
        assertFalse(found(tx.copy(quoteTxAmountCents = 1233)))
        assertFalse(found(tx.copy(quoteTxCurrency = "CNY")))
        assertFalse(found(tx.copy(quoteTxNote = null)))
        assertFalse(found(tx.copy(quoteTxId = null, contentMd = "milk USD 12.34")))
        assertFalse(found(tx.copy(recalledAt = 42)))
        assertNull(filters.copy(type = SearchType.Image).compile(zone).hit(tx, member))
        assertNotNull(filters.copy(sender = SearchSender.Mine).compile(zone).hit(tx.copy(senderId = "me"), member))
        assertNotNull(filters.copy(amount = "90071992547409.93").compile(zone)
            .hit(tx.copy(quoteTxAmountCents = 9007199254740993L), member))
    }

    @Test fun invalidConditionsDoNotSilentlyBroadenSearch(): Unit {
        for (bad in listOf("1e2", "1.001", "-2", "99999999999999999.99"))
            assertThrows(IllegalArgumentException::class.java) { SearchFilters(amount = bad).compile(zone) }
        assertThrows(IllegalArgumentException::class.java) { SearchFilters(currency = "ab").compile(zone) }
        assertThrows(IllegalArgumentException::class.java) { SearchFilters(from = "2025-02-29").compile(zone) }
        assertThrows(IllegalArgumentException::class.java) {
            SearchFilters(from = "2024-03-12", until = "2024-03-10").compile(zone)
        }
    }

    @Test fun attachmentsAndVisibleCardsNeverIndexRestrictedFields(): Unit {
        val row = Message("m", "pair", "me", "c", 1, "markdown", "pic ![](loomi://media/key)")
        fun find(type: SearchType, text: String, message: Message) =
            SearchFilters(text, type = type).compile(zone).hit(message, member)
        val image = ChatAttachment("key", kind = "image", name = "Beach.jpg", mime = "image/jpeg", sizeBytes = 40)
        val file = image.copy(kind = "file", name = "Report.pdf", mime = "application/pdf")
        assertNotNull(find(SearchType.Image, "pic", row))
        assertNotNull(find(SearchType.Image, "beach", row.copy(attachmentsJson = codec.encodeToString(listOf(image)))))
        assertNotNull(find(SearchType.File, "REPORT", row.copy(attachmentsJson = codec.encodeToString(listOf(file)))))
        val card = ChatCard(BotIdentity.Xuan, "reference", "外出", "secret", sourceId = "internal")
        val reference = row.copy(botCard = codec.encodeToString(card), contentMd = "secret")
        assertEquals("外出", find(SearchType.Card, "外出", reference)?.preview)
        assertNull(find(SearchType.Card, "secret", reference))
        assertNull(find(SearchType.Card, "internal", reference))
        assertNull(find(SearchType.Text, "secret", reference))
        assertNotNull(find(SearchType.Card, "公园", row.copy(botCard = codec.encodeToString(card.copy(kind = "decision", selected = "公园")))))
        assertNotNull(find(SearchType.Card, "日历", row.copy(cycleCard = 1, contentMd = CYCLE_PLACEHOLDER)))
    }

    @Test fun sparseHistoryUsesBoundedDescendingPagesAndNoDuplicateHits(): Unit = runTest {
        val source = (5000L downTo 1L).map { id ->
            val row = tx.copy(seq = id, id = "m$id", contentMd = if (id % 182 == 0L) "match" else "")
            StoredMessage(member.key, id, codec.encodeToString(row))
        }
        val query = SearchFilters("match").compile(zone)
        val ids = mutableListOf<Long>()
        var cursor: Long? = Long.MAX_VALUE
        while (cursor != null) {
            val page = query.page(member, cursor) { through, limit ->
                assertTrue(limit in 1..256)
                source.filter { it.seq <= through }.take(limit)
            }
            ids.addAll(page.hits.map { it.seq })
            cursor = page.next
        }
        assertEquals((4914L downTo 182L step 182).toList(), ids)
    }

    @Test fun privateSearchHitsCarryTheirSourceProtection() {
        val query = SearchFilters().compile(zone)
        assertEquals(LockArea.Ledger, query.hit(tx, member)?.area)
        val ordinary = Message("r", "pair", "partner", "n", 18, "text", "晚安", createdAt = 1710054000)
        val card = ChatCard(BotIdentity.Ji, "reference", "合影", source = "photo")
        assertEquals(LockArea.Album, query.hit(ordinary.copy(botCard = codec.encodeToString(card)), member)?.area)
        assertNull(requireNotNull(query.hit(ordinary, member)).area)
    }

    /** 隐藏命中也会泄露金额、币种和备注，必须在统计命中和分页之前排除。 */
    @Test fun deniedSourcesCannotChangeFiltersOrPagination(): Unit = runTest {
        val denied = LockSession(LockOptions(ledger = true, album = true)).searchAccess()
        val granted = LockSession().searchAccess()
        for (filters in listOf(SearchFilters(amount = "12.34"), SearchFilters(currency = "USD"),
            SearchFilters(keyword = "milk"))) {
            assertNull(filters.compile(zone, denied).hit(tx, member))
            assertNotNull(filters.compile(zone, granted).hit(tx, member))
        }
        val plain = Message("r", "pair", "partner", "n", 1, "text", "晚安", createdAt = 1710054000)
        val album = ChatCard(BotIdentity.Ji, "reference", "合影", source = "photo")
        val card = plain.copy(seq = 2, id = "photo", botCard = codec.encodeToString(album))
        val rows = (25L downTo 3L).map { tx.copy(id = "tx$it", seq = it) } + card + plain
        val source = rows.map { StoredMessage(member.key, it.seq, codec.encodeToString(it)) }
        val hidden = SearchFilters().compile(zone, denied).page(member, Long.MAX_VALUE) { _, _ -> source }
        assertEquals(listOf("r"), hidden.hits.map { it.id })
        assertNull(hidden.next)
        val after = SearchFilters().compile(zone, granted).page(member, Long.MAX_VALUE) { _, _ -> source }
        assertEquals(12, after.hits.size)
        assertEquals(13L, after.next)
    }
}
