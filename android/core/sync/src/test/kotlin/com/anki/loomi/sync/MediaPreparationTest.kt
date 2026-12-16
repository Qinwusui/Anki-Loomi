package com.anki.loomi.sync

import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.io.OutputStream
import java.io.RandomAccessFile
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.CancellationException
import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertSame
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** 覆盖不依赖 Android 编解码器的分流、解压、大小和图片保护策略。 */
class MediaPreparationTest {
    /** 使用独立测试文件模拟稀疏大图和图片头。 */
    @get:Rule val folder: TemporaryFolder = TemporaryFolder()

    @Test fun voiceFilesAndUnsupportedViewersRemainFiles(): Unit {
        assertEquals("file", attachmentKind("audio/mp4"))
        assertEquals("file", attachmentKind("image/svg+xml"))
        assertEquals("file", attachmentKind("application/octet-stream"))
        assertEquals("video", attachmentKind("video/webm"))
        assertEquals("image", attachmentKind("image/heic"))
    }

    @Test fun mimeMatchesServerGrammarAndHasNoParameters(): Unit {
        assertEquals("image/jpeg", attachmentMime("IMAGE/JPG", null))
        assertEquals("text/plain", attachmentMime("text/plain; charset=utf-8", "application/xml"))
        assertEquals("image/webp", attachmentMime("image/*", "image/webp"))
        assertEquals("audio/mp4", attachmentMime("application/octet-stream", "audio/mp4"))
        assertEquals("application/octet-stream", attachmentMime("text/a!b", "text/" + "x".repeat(123)))
    }

    @Test fun actualStreamSizeOverridesUnknownMetadata(): Unit {
        val output = object : OutputStream() {
            var count = 0L
            override fun write(b: Int): Unit = error("应使用缓冲区")
            override fun write(b: ByteArray, off: Int, len: Int): Unit { count += len }
        }
        copyAttachment(syntheticInput(67_108_864), output) {}
        assertEquals(67_108_864L, output.count)
        output.count = 0
        assertThrows(MediaPreparationException::class.java) {
            copyAttachment(syntheticInput(67_108_865), output) {}
        }
        assertEquals(67_108_864L, output.count)
        assertThrows(MediaPreparationException::class.java) {
            copyAttachment(syntheticInput(0), output) {}
        }
    }

    /** 模拟未知长度的流，不为 64 MiB 边界测试分配同等大小的内存。 */
    private fun syntheticInput(length: Int): InputStream = object : InputStream() {
        var left = length
        override fun read(): Int = error("应使用缓冲区")
        override fun read(b: ByteArray, off: Int, len: Int): Int {
            if (left == 0) return -1
            return minOf(left, len).also { left -= it }
        }
    }

    @Test fun cancellationIsNeverConvertedToMissingThumbnailOrSuccess(): Unit {
        val signal = CancellationException("cancel")
        val bytes = ByteArrayOutputStream()
        val actual = assertThrows(CancellationException::class.java) {
            previewOrNull {
                copyAttachment(syntheticInput(70_000), bytes) {
                    if (bytes.size() > 0) throw signal
                }
            }
        }
        assertSame(signal, actual)
        assertEquals(65_536, bytes.size())
    }

    /** 只写检测所需的文件头，文件尾用长度模拟。 */
    private fun sample(header: String, length: Long = 500_000): File {
        val file = folder.newFile()
        RandomAccessFile(file, "rw").use {
            it.write(header.toByteArray(Charsets.ISO_8859_1))
            it.setLength(length)
        }
        return file
    }

    @Test fun preservesOriginalAndSmallImagesButConvertsSmallHeic(): Unit {
        val large = sample("jpeg")
        assertTrue(shouldCompress(large, "image/jpeg", false))
        assertFalse(shouldCompress(large, "image/jpeg", true))
        assertFalse(shouldCompress(sample("jpeg", 409_600), "image/jpeg", false))
        assertTrue(shouldCompress(sample("0000ftypheic", 32), "image/heic", false))
        assertFalse(shouldCompress(sample("0000ftypavis"), "image/avif", false))
    }

    @Test fun animationDetectionIgnoresIncorrectProviderLabels(): Unit {
        assertFalse(shouldCompress(sample("GIF89a"), "image/jpeg", false))
        val webp = "RIFF0000WEBPVP8X0000"
        assertFalse(shouldCompress(sample(webp + "\u0002"), "image/webp", false))
        assertTrue(shouldCompress(sample(webp + "\u0010"), "image/webp", false))
        val png = "\u0089PNG\r\n\u001a\n\u0000\u0000\u0000\u0000IHDR0000\u0000\u0000\u0000\u0000"
        assertFalse(shouldCompress(sample(png + "acTL"), "image/png", false))
        assertTrue(shouldCompress(sample(png + "IDAT"), "image/png", false))
    }

    @Test fun samplingCapsDecodedDimensionsAndRejectsInvalidBounds(): Unit {
        assertEquals(2, imageSample(4032, 3024, 2048))
        assertEquals(4, imageSample(2048, 4097, 2048))
        assertNull(imageSample(30_000, 30_000, 384))
        assertNull(imageSample(-1, 400, 384))
        assertEquals(1 to 384, scaledSize(1, 20_000))
        assertEquals(384 to 192, scaledSize(4000, 2000))
        assertEquals(24 to 48, scaledSize(24, 48))
    }

    /** 构造压缩后很小、解压后大小可控的文档。 */
    private fun document(prefixSize: Int, cover: ByteArray): InputStream {
        val buffer = ByteArrayOutputStream()
        ZipOutputStream(buffer).use {
            it.putNextEntry(ZipEntry("word/document.xml"))
            it.write(ByteArray(prefixSize))
            it.putNextEntry(ZipEntry("docProps/thumbnail.jpeg"))
            it.write(cover)
        }
        return buffer.toByteArray().inputStream()
    }

    @Test fun documentScanHonorsInflatedAndCoverBudgets(): Unit {
        val data = byteArrayOf(1, 2, 3)
        assertArrayEquals(data, officeArtwork(document(50, data)))
        assertNull(officeArtwork(document(2_097_153, data)))
        assertNull(officeArtwork(document(0, ByteArray(524_289))))
    }

    @Test fun textExcerptRejectsBinaryAndKeepsBoundedUtf8Content(): Unit {
        assertNull(textExcerpt(byteArrayOf(0, 7, 50).inputStream()))
        assertEquals("测试", textExcerpt("\uFEFF测试".byteInputStream()))
        assertEquals(1024, textExcerpt("图".repeat(2048).byteInputStream())?.length)
    }
}
