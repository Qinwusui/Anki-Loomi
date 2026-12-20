package com.anki.loomi.sync

import com.anki.loomi.model.MediaUse
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** 用真实文件事件检验预览边界与删除前的复核。 */
class MediaCacheTest {
    @get:Rule val temporary = TemporaryFolder(File("../../../temp").apply { mkdirs() })
    private val day = 86_400_000L

    private fun sample(name: String, age: Int, size: Int): File = temporary.newFile("$name.bin").apply {
        writeBytes(ByteArray(size))
        check(setLastModified(day * (40 - age)))
    }

    @Test fun thirtyDaysIsInclusiveAndCapacityEvictsOldestOnly(): Unit {
        val recent = sample("recent", 29, 5)
        val oldest = sample("oldest", 31, 2)
        val boundary = sample("boundary", 30, 4)
        val rows = listOf(recent, oldest, boundary).map { requireNotNull(it.candidate(CacheType.Image, true)) }
        assertTrue(rows.automatic(CacheRule(), 40 * day).isEmpty())
        assertEquals(listOf(oldest, boundary), rows.automatic(CacheRule(CacheMode.Month), 40 * day).map { it.file })
        assertTrue(rows.automatic(CacheRule(CacheMode.Limit, 11), 40 * day).isEmpty())
        assertEquals(listOf(oldest), rows.automatic(CacheRule(CacheMode.Limit, 9), 40 * day).map { it.file })
        assertEquals(listOf(oldest, boundary), rows.automatic(CacheRule(CacheMode.Limit, 8), 40 * day).map { it.file })
        assertThrows(IllegalArgumentException::class.java) { CacheRule(CacheMode.Limit, 0) }
    }

    @Test fun activeReplacedTouchedAndLinkedFilesAreNeverRemovedByStalePreview(): Unit {
        val file = sample("photo", 35, 7)
        val row = requireNotNull(file.candidate(CacheType.Image, true))
        MediaUse.pin(file).use {
            assertNull(file.candidate(CacheType.Image, true))
            assertFalse(row.removeIfUnchanged())
        }
        MediaUse.touch(file)
        assertFalse(row.removeIfUnchanged())
        val other = sample("other", 35, 7)
        Files.move(other.toPath(), file.toPath(), StandardCopyOption.REPLACE_EXISTING)
        assertFalse(row.removeIfUnchanged())
        val staging = File(temporary.root, "upload.bin")
        Files.createLink(staging.toPath(), file.toPath())
        assertNull(file.candidate(CacheType.Image, true))
        val alias = File(temporary.root, "alias.bin")
        Files.createSymbolicLink(alias.toPath(), file.toPath())
        assertNull(alias.candidate(CacheType.Image, true))
        assertTrue(file.isFile)
    }

    @Test fun withdrawalDuringDownloadDoesNotRecreateTheFile(): Unit = runTest {
        val target = File(temporary.root, "photo.bin")
        try {
            MediaUse.cached(temporary.root, "photo") { staging ->
                staging.writeText("partial")
                MediaUse.revoke(target)
            }
            fail("撤回后的下载不能交给展示层")
        } catch (_: IllegalStateException) { }
        assertTrue(temporary.root.list().orEmpty().isEmpty())
    }
}
