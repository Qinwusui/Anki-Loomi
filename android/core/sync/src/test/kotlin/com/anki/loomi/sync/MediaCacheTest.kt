package com.anki.loomi.sync

import com.anki.loomi.model.MediaUse
import java.io.File
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.async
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

    /** 同一原件并发请求独立暂存，撤回即删除在途副本，其他原件仍可完成。 */
    @Test fun withdrawalDropsAllMatchingPartialsOnly(): Unit = runTest {
        val ready = List(3) { CompletableDeferred<File>() }
        val release = CompletableDeferred<Unit>()
        val downloads = listOf("one", "one", "one-more").mapIndexed { i, id ->
            async {
                try {
                    MediaUse.cached(temporary.root, id) {
                        it.writeText("partial")
                        ready[i].complete(it)
                        release.await()
                    }
                } catch (_: IllegalStateException) { null }
            }
        }
        val files = ready.map { it.await() }
        assertEquals(3, files.distinct().size)
        for (file in files) {
            assertTrue(MediaUse.discardInterrupted(file))
            assertTrue(file.isFile)
        }
        assertTrue(MediaUse.revoke(File(temporary.root, "one.bin")))
        assertFalse(files[0].exists() || files[1].exists())
        assertTrue(files[2].isFile)
        release.complete(Unit)
        assertNull(downloads[0].await())
        assertNull(downloads[1].await())
        assertEquals("partial", downloads[2].await()?.readText())
        assertFalse(File(temporary.root, "one.bin").exists())
    }

    /** 撤回清理若暂时失败也必须拒绝迟到复制，待下次重试清除目录项。 */
    @Test fun recalledCopyCannotReopenStageEvenWhenDeletionNeedsRetry(): Unit = runTest {
        val source = sample("source", 0, 8)
        val target = File(temporary.root, "photo.bin")
        MediaUse.stage(target) { staging ->
            MediaUse.copyToStage(source, staging)
            assertEquals(8L, staging.length())
            assertTrue(staging.delete() && staging.mkdir())
            val blocker = File(staging, "busy").apply { writeText("busy") }
            assertFalse(MediaUse.revoke(target))
            assertTrue(blocker.delete() && staging.delete())
            staging.writeText("unchanged")
            try {
                MediaUse.copyToStage(source, staging)
                fail("撤回后不能重新打开暂存路径")
            } catch (_: IllegalStateException) { }
            assertEquals("unchanged", staging.readText())
            assertTrue(MediaUse.revoke(target))
            assertFalse(staging.exists())
        }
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
