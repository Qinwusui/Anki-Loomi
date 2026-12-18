package com.anki.loomi.chat

import com.anki.loomi.sync.ImageText
import java.nio.file.Files
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

/** 使用实际文件系统验证匿名下载，可重复开流且取消后无残留。 */
class ImageTextSourceTest {
    @Test fun downloadNeverHasANamedCopyAndReadsFromStart(): Unit = runTest {
        val dir = Files.createTempDirectory("image-read").toFile()
        try {
            val bytes = ByteArray(64 * 1024) { it.toByte() }
            val result = readImageSource(dir, "raw", false, { open ->
                open().use { output ->
                    repeat(1024) { output.write(bytes) }
                    assertTrue(dir.listFiles()!!.isEmpty())
                }
            }) { open ->
                repeat(3) {
                    open().use { input ->
                        assertArrayEquals(bytes, input.readNBytes(bytes.size))
                        assertEquals(67_108_864L - bytes.size, input.skip(67_108_864L - bytes.size))
                        assertEquals(-1, input.read())
                    }
                }
                ImageText.Empty
            }
            assertEquals(ImageText.Empty, result)
            assertTrue(dir.listFiles()!!.isEmpty())
            try {
                readImageSource(dir, "raw", false, { open ->
                    open().use { it.write(1) }
                    throw CancellationException()
                }) { fail(); ImageText.Empty }
                fail()
            } catch (_: CancellationException) {
                assertTrue(dir.listFiles()!!.isEmpty())
            }
        } finally { dir.deleteRecursively() }
    }

    @Test fun explicitRetrySkipsDamagedCacheWithoutReplacingIt(): Unit = runTest {
        val dir = Files.createTempDirectory("image-retry").toFile()
        try {
            val cache = dir.resolve("raw.bin").apply { writeText("old") }
            var requests = 0
            suspend fun read(retry: Boolean): ImageText = readImageSource(dir, "raw", retry, { open ->
                requests++
                open().use { it.write("new".encodeToByteArray()) }
            }) { open ->
                if (open().bufferedReader().use { it.readText() } == "new") ImageText.Empty else ImageText.Decode
            }
            assertEquals(ImageText.Decode, read(false))
            assertEquals(0, requests)
            assertEquals(ImageText.Empty, read(true))
            assertEquals(1, requests)
            assertEquals("old", cache.readText())
        } finally { dir.deleteRecursively() }
    }
}
