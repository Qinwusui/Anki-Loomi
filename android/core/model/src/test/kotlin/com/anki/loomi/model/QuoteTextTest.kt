package com.anki.loomi.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test

class QuoteTextTest {
    @Test fun markdownExcerptMatchesServerRules() {
        val input = "# 周末\n\n**一起**去看海 [攻略](https://example.org)\n![图](loomi://media/pic-1)\n---\n> 记得带伞"
        assertEquals("周末 一起去看海 攻略 记得带伞", plainPostExcerpt(input))
        assertEquals("普通文本，保留标点。", plainPostExcerpt("普通文本，**保留**标点。"))
        assertEquals("字".repeat(80) + "…", plainPostExcerpt("字".repeat(81)))
        assertEquals("", plainPostExcerpt("   "))
    }

    @Test fun firstPostMediaIdPrefersGridAndFallsBackToInlineImage() {
        assertEquals("grid-1", firstPostMediaId("""["grid-1","grid-2"]""", "![图](loomi://media/inline-1)"))
        assertEquals("inline-1", firstPostMediaId("", "![图](loomi://media/inline-1)"))
        assertEquals("", firstPostMediaId("[]", "no media"))
    }

    @Test fun quoteSnapshotsParseOnlyWithIds() {
        val post = quotedPost("p1", "me", "标题", "摘要", "m1")!!
        assertEquals("p1", post.id)
        assertEquals("m1", post.mediaId)
        assertNull(quotedPost("", "me", "标题", "摘要", "m1"))
        val tx = quotedTransaction(
            "t1", "expense", "餐饮", 1234L, "CNY", "零花钱", "", "me",
            "火锅", 1_797_385_000L, "receipt-1",
        )!!
        assertEquals(1234L, tx.amountCents)
        assertEquals("-CNY 12.34", transactionAmountLabel(tx))
        assertEquals("支出", transactionTypeLabel(tx.txType))
        assertEquals("+CNY 0.50", transactionAmountLabel(tx.copy(txType = "income", amountCents = 50)))
        assertEquals("转账", transactionTypeLabel("transfer"))
        assertNull(quotedTransaction("", "expense"))
    }
}
