package com.anki.loomi.chat

import com.anki.loomi.model.ChatAttachment
import com.anki.loomi.model.MediaPick
import com.anki.loomi.model.Message
import com.anki.loomi.model.Outgoing
import com.anki.loomi.model.PreparedMedia
import com.anki.loomi.model.TransferPhase
import com.anki.loomi.model.codec
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder
import java.io.File
import java.io.IOException

/** 不接触系统相册和真实会话，只验证队列交接、展示投影和原子缓存。 */
class ChatMediaTest {
    @get:Rule val temporary = TemporaryFolder()
    private val owner = "me/pair"
    private val photo = MediaPick("content://one", "晚霞.jpg", "image/jpeg", "image", original = true)
    private val audio = MediaPick("content://two", "音乐.mp3", "audio/mpeg", "file")
    private val attachment = ChatAttachment("full", "small", "image", "晚霞.jpg", "image/jpeg", 256)
    private val sent = Message(
        id = "msg", clientMsgId = "key", senderId = "me", msgType = "image", mediaId = "full",
        attachmentsJson = codec.encodeToString(listOf(attachment)),
    )

    /** 手动加载期间的撤回应阻止原件重新发布。 */
    @Test fun manualDownloadChecksAccessAfterFetch(): Unit = runTest {
        val target = temporary.newFile("voice.bin")
        var visible = true
        val result = loadManualMedia({ visible }, {
            target.writeText("temporary")
            visible = false
            target
        }) { file ->
            if (!visible) file.delete()
            visible
        }
        assertNull(result)
        assertFalse(target.exists())
        assertNull(loadManualMedia({ false }, { error("已撤回") }) { true })
    }

    /** 同一批可以分别取消，文件音频保持文件类型，并且拒绝越界和日历冲突。 */
    @Test fun batchCreatesIndividualJobsAndLimitsSelection(): Unit {
        val jobs = standaloneTransfers(owner, listOf(photo, audio), 1000)
        assertEquals(listOf("image", "file"), jobs.map { it.message.msgType })
        assertNotEquals(jobs[0].id, jobs[1].id)
        assertTrue(jobs[0].parts.single().pick.original)
        assertEquals(9, standaloneTransfers(owner, List(9) { photo }, 2000).map { it.id }.distinct().size)
        assertTrue(runCatching { standaloneTransfers(owner, List(10) { photo }, 2000) }.isFailure)
        assertTrue(runCatching { standaloneTransfers(owner, listOf(photo.copy(sizeBytes = 67_108_865)), 5) }.isFailure)
        assertTrue(Intent.SendAttachments(listOf(audio)).conflictsWithCycle())
        assertTrue(Intent.InsertImages(listOf(photo)).conflictsWithCycle())
    }

    /** 本地草稿和旧链接混排时，只上传本地图片并保留原引用和原图选项。 */
    @Test fun mixedDraftTransfersOnceWithItsOriginalQuote(): Unit {
        val old = DraftInlineImage("[图片1]", File("old"), "old-id")
        val files = (2..3).map { index ->
            val pick = photo.copy(uri = "file:///local$index", token = "[图片$index]")
            DraftInlineImage(pick.token, File("/local$index"), pick = pick)
        }
        val blocks = files + old
        val text = expandDraftBlocks("晚霞 [图片1] [图片2] [图片3]", blocks)
        val outgoing = Outgoing("id", "quote", text, quoteMsgId = "original")
        val task = requireNotNull(inlineTransfer(owner, outgoing, blocks, 5000))
        assertEquals(outgoing, task.message)
        assertTrue("loomi://media/old-id" in text && "[图片2]" in text && "[图片3]" in text)
        assertEquals(files.map { it.pick }, task.parts.map { it.pick })
        assertTrue(task.parts.all { it.pick.original })
        assertNull(inlineTransfer(owner, outgoing, listOf(old), 5000))
        assertTrue(runCatching { inlineTransfer(owner, outgoing.copy(contentMd = ""), blocks, 5000) }.isFailure)
        val items = buildChatItems(emptyList(), mergePending(owner, emptyList(), listOf(task)), "me")
        assertEquals(File("/local2"), pendingPreviews(items)["file:///local2"])
    }

    /** 进度变化只更新对应气泡，合并 WS 回执时保留 clientMsgId 并移除本地预览。 */
    @Test fun pendingPhotoUsesPreviewThenIsReplacedByDelivery(): Unit {
        val initial = standaloneTransfers(owner, listOf(photo), 1100).single()
        val prepared = PreparedMedia("full.bin", "preview.jpg", photo.name, photo.mime, "image", 256)
        val job = initial.copy(parts = listOf(initial.parts.single().copy(prepared = prepared)), phase = TransferPhase.Uploading)
        val outbox = listOf(Pending(Outgoing("text", "markdown", "嗨"), false, 1))
        val pending = mergePending(owner, outbox, listOf(job, job.copy(owner = "other/pair")))
        val items = buildChatItems(emptyList(), pending, "me").withProgress(listOf(job.copy(progress = 69)))
        val bubbles = items.filterIsInstance<BubbleItem>()
        assertEquals(listOf(job.id, "text"), bubbles.map { it.stableKey })
        assertEquals(69, bubbles.first().transfer?.progress)
        assertEquals(File("preview.jpg"), pendingPreviews(items)[photo.uri])
        val delivered = buildChatItems(listOf(sent.copy(clientMsgId = job.id)), pending, "me")
        val confirmed = delivered.filterIsInstance<BubbleItem>().single { it.stableKey == job.id }
        assertEquals(MsgStatus.Sent, confirmed.status)
        assertNull(confirmed.transfer)
        assertTrue(pendingPreviews(delivered).isEmpty())
        assertEquals(listOf(attachment), confirmed.attachments)
        val failed = mergePending(owner, emptyList(), listOf(job.copy(phase = TransferPhase.Failed)))
        assertEquals(MsgStatus.Failed, buildChatItems(emptyList(), failed, "me").filterIsInstance<BubbleItem>().single().status)
    }

    /** 新版还原文件气泡，旧图只保留原 ID 供本地查找，内联引用优先选择缩略图。 */
    @Test fun projectionsHandleFilesQuotesAndRecalledMessages(): Unit {
        val file = attachment.copy(kind = "file", name = audio.name, mime = audio.mime, thumbId = "")
        val row = sent.copy(msgType = "markdown", contentMd = "兼容文案", mediaId = null, attachmentsJson = codec.encodeToString(listOf(file)))
        val bubble = buildChatItems(listOf(row), emptyList(), "me", "音乐").filterIsInstance<BubbleItem>().single()
        assertEquals("file", bubble.msgType)
        assertEquals("", bubble.contentMd)
        assertEquals(file.mediaId, bubble.mediaId)
        assertEquals("[文件] 音乐.mp3" to null, summarizeBubbleQuote(bubble))
        val inline = sent.copy(msgType = "markdown", contentMd = "![照片](loomi://media/full)", mediaId = null)
        assertEquals("small", summarizeQuote(inline).second)
        assertEquals("small", summarizeQuote(sent).second)
        assertEquals("full", summarizeQuote(sent.copy(attachmentsJson = null)).second)
        assertTrue(buildChatItems(listOf(inline), emptyList(), "me").containsAttachment("full"))
        val recalled = buildChatItems(listOf(inline.copy(recalledAt = 2)), emptyList(), "me")
        assertFalse(recalled.containsAttachment("full"))
        assertTrue(recalled.filterIsInstance<BubbleItem>().single().attachments.isEmpty())
    }

    /** 无可用缩略图时不触网。失败和取消不污染缓存，重复打开复用已完成文件。 */
    @Test fun cachePublishesOnlyCompleteFiles(): Unit = runTest {
        val cache = temporary.newFolder()
        assertNull(cachedAttachment(cache, "full", null))
        for (failure in listOf(IOException(), CancellationException())) {
            try {
                cachedAttachment(cache, "full") { tmp ->
                    tmp.writeText("partial")
                    throw failure
                }
                throw AssertionError("预期失败")
            } catch (caught: Exception) {
                assertTrue(caught === failure)
            }
            assertTrue(cache.listFiles().orEmpty().isEmpty())
        }
        val file = cachedAttachment(cache, "full") { it.writeText("complete") }
        assertEquals("complete", file?.readText())
        // 命中已存在原件也必须更新上次使用记录，不能按首次下载时间提前淘汰。
        requireNotNull(file).setLastModified(1000)
        assertEquals(file, cachedAttachment(cache, "full") { throw AssertionError("重复下载") })
        assertTrue(file.lastModified() > 1000L)
        assertEquals(file, cachedAttachment(cache, "full", null))
        assertFalse(attachmentId.matches("../file"))
    }
}
