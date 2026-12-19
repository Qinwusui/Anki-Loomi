package com.anki.loomi.chat

import com.anki.loomi.model.*
import org.junit.Assert.*
import java.io.File
import kotlinx.coroutines.test.runTest
import org.junit.Test
import org.junit.Rule
import org.junit.rules.TemporaryFolder

/** 实际元数据决定 GIF 分组，撤回、越界、混入其他文件时不得依赖文件名。 */
class GifEditTest {
    @get:Rule val temporary = TemporaryFolder(File("../../../temp").apply { mkdirs() })

    @Test fun groupsUseExactTagsWithinScope(): Unit = runTest {
        val media = ChatAttachment("raw", "thumb", "image", "a.bin", "image/gif", 708)
        val row = Message("m", "pair", "other", "c", 7, "image", attachmentsJson = codec.encodeToString(listOf(media)))
        assertTrue(row.starItem(ChatStar("m", 7, false, ""), null)?.gif == true)
        assertNull(row.copy(recalledAt = 1).starItem(ChatStar("m", 7, false, ""), null))
        val fake = row.copy(attachmentsJson = codec.encodeToString(listOf(media.copy(name = "a.gif", mime = "image/jpeg"))))
        assertFalse(fake.starItem(ChatStar("m", 7, false, ""), null)?.gif == true)
        val star = ChatStar("m", 7, false, "小猫  开心")
        val items = listOf(StarItem(star, "", true), StarItem(star.copy(shared = true), "", true),
            StarItem(star.copy(message = "p"), ""), StarItem(star.copy(message = "q", tags = "小猫咪"), "", true))
        assertEquals(listOf(items.first()), items.gifFolder(false, "小猫"))
        assertEquals(listOf(items[1]), items.gifFolder(true, "开心"))
        assertEquals(2, items.gifFolder(false, null).size)
        assertTrue(items.gifFolder(false, "").isEmpty())
    }

    /** 只从当前配对目录读取对应缩略图，缺失时不自动下载。 */
    @Test fun cachedThumbDisappearsWithOriginal(): Unit = runTest {
        val media = ChatAttachment("g", "thumbnail", "image", "动图.gif", "image/gif", 853)
        val row = Message("m", "pair", "other", "c", 7, "image", attachmentsJson = codec.encodeToString(listOf(media)))
        val star = ChatStar("m", 7, false, "喜欢")
        val dir = temporary.newFolder()
        val thumb = File(dir, "thumbnail.bin").apply { writeBytes(byteArrayOf(1)) }
        assertEquals(thumb, row.starItem(star, dir)?.thumbnail)
        assertNull(row.starItem(star, File(dir, "another"))?.thumbnail)
        assertNull(row.copy(recalledAt = 8).starItem(star, dir))
        assertNull(row.copy(id = "other").starItem(star, dir))
    }

    @Test fun clipSamplesInsideSelectionAndCapsAt32Frames(): Unit {
        val edit = GifEdit(startMs = 2000, lengthMs = 4000)
        val frames = edit.videoTimes(6000)
        assertEquals(32, frames.size)
        assertEquals(2000L, frames.first())
        assertEquals(5875L, frames.last())
        assertThrows(IllegalArgumentException::class.java) { edit.videoTimes(5999) }
        assertThrows(IllegalArgumentException::class.java) { edit.copy(lengthMs = 4001).videoTimes(9000) }
        assertThrows(IllegalArgumentException::class.java) { edit.copy(startMs = -1).videoTimes(9000) }
        assertEquals(1, GifEdit(lengthMs = 50).videoTimes(50).size)
    }

    @Test fun cropZoomAndPositionStayWithinBounds(): Unit {
        assertEquals(GifBounds(100, 0, 300, 200), GifEdit().crop(400, 200))
        assertEquals(GifBounds(300, 100, 400, 200), GifEdit(zoom = 2f, x = 1f, y = 1f).crop(400, 200))
        assertEquals(GifBounds(0, 0, 1, 1), GifEdit(zoom = 3f).crop(1, 1))
        assertThrows(IllegalArgumentException::class.java) { GifEdit(zoom = Float.NaN).crop(1, 1) }
        assertThrows(IllegalArgumentException::class.java) { GifEdit().crop(0, 1) }
    }
}
