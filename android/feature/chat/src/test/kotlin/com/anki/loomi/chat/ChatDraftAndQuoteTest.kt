package com.anki.loomi.chat

import com.anki.loomi.model.Message
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Test
import java.io.File

class ChatDraftAndQuoteTest {
    @Test
    fun summarizeQuoteHidesUrlsAndExtractsThumbnail() {
        val pureImg = Message(id = "m1", msgType = "image", mediaId = "med-1", contentMd = "")
        val (s1, t1) = summarizeQuote(pureImg)
        assertEquals("[图片]", s1)
        assertEquals("med-1", t1)

        val mixed = Message(
            id = "m2",
            msgType = "markdown",
            contentMd = "今天晚霞真好看\n![照片](loomi://media/abc-123)\n想你",
        )
        val (s2, t2) = summarizeQuote(mixed)
        assertFalse(s2.contains("loomi://"))
        assertEquals("今天晚霞真好看 [图片] 想你", s2)
        assertEquals("abc-123", t2)

        val recalled = Message(id = "m3", msgType = "markdown", contentMd = "秘密", recalledAt = 100L)
        val (s3, t3) = summarizeQuote(recalled)
        assertEquals("引用消息", s3)
        assertNull(t3)
    }

    @Test
    fun reconcileDraftBlocksDeletesWholeBlockOnBackspace() {
        val b1 = DraftInlineImage("[图片1]", File("a.jpg"), mediaId = "id1", uploading = false)
        val b2 = DraftInlineImage("[图片2]", File("b.jpg"), mediaId = "id2", uploading = false)
        val oldText = "看看 [图片1] 还有 [图片2] 吧"

        // 在非图片区域输入文字，图片块完整保留
        val (tKeep, kBlocks) = reconcileDraftBlocks(oldText, "看看 [图片1] 还有 [图片2] 吧！", listOf(b1, b2))
        assertEquals("看看 [图片1] 还有 [图片2] 吧！", tKeep)
        assertEquals(2, kBlocks.size)

        // 退格删除 [图片1] 的最后一个字符 `]`，整块 [图片1] 与 DraftInlineImage 一起删除
        val broken = "看看 [图片1 还有 [图片2] 吧"
        val (tDel, dBlocks) = reconcileDraftBlocks(oldText, broken, listOf(b1, b2))
        assertEquals("看看  还有 [图片2] 吧", tDel)
        assertEquals(listOf(b2), dBlocks)

        // 发送时把剩余 [图片2] 展开为标准 Markdown 图文混排
        val expanded = expandDraftBlocks(tDel, dBlocks)
        assertEquals("看看  还有 \n![照片](loomi://media/id2)\n 吧".trim(), expanded)

        // 全屏预览支持未上传完的本地图片占位
        val pending = DraftInlineImage("[图片3]", File("c.jpg"), mediaId = null, uploading = true)
        val preview = previewDraftMarkdown("写点字 [图片3]", listOf(pending))
        assertEquals("写点字 \n![照片](loomi://media/local:[图片3])", preview)
    }

    @Test
    fun buildChatItemsCollapsesConsecutiveNudgesIntoBanner() {
        val t = 1_797_300_000L
        // rows 按 seq 倒序排列：3 条我发的想你了 -> 1 条普通消息 -> 1 条对方发的想你了
        val rows = listOf(
            Message(id = "n3", senderId = "me", clientMsgId = "c5", seq = 5, msgType = "text", contentMd = NUDGE_SENTINEL, createdAt = t + 30),
            Message(id = "n2", senderId = "me", clientMsgId = "c4", seq = 4, msgType = "text", contentMd = NUDGE_SENTINEL, createdAt = t + 20),
            Message(id = "n1", senderId = "me", clientMsgId = "c3", seq = 3, msgType = "text", contentMd = NUDGE_SENTINEL, createdAt = t + 10),
            Message(id = "m1", senderId = "ta", clientMsgId = "c2", seq = 2, msgType = "text", contentMd = "在干嘛", createdAt = t + 5),
            Message(id = "n0", senderId = "ta", clientMsgId = "c1", seq = 1, msgType = "text", contentMd = NUDGE_SENTINEL, createdAt = t),
        )
        val items = buildChatItems(rows, emptyList(), myUid = "me")
        val banners = items.filterIsInstance<NudgeBannerItem>()
        assertEquals(2, banners.size)
        assertEquals(3, banners[0].count)
        assertEquals(true, banners[0].mine)
        assertEquals(1, banners[1].count)
        assertEquals(false, banners[1].mine)
    }
}
