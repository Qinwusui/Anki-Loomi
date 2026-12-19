package com.anki.loomi.chat

import java.io.ByteArrayOutputStream
import java.nio.file.Files
import java.security.MessageDigest
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.*
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

/** 小型压缩包覆盖下载校验、目录限制、原子安装及并发取消。 */
class VoiceModelTest {
    private fun archive(path: String = "am/a"): ByteArray {
        val bytes = ByteArrayOutputStream()
        ZipOutputStream(bytes).use {
            it.putNextEntry(ZipEntry("model/$path"))
            it.write("abc".encodeToByteArray())
            it.closeEntry()
        }
        return bytes.toByteArray()
    }

    private fun hash(bytes: ByteArray): String = MessageDigest.getInstance("SHA-256").digest(bytes).toHexString()
    private fun spec(bytes: ByteArray): ModelPackage =
        ModelPackage("model", bytes.size.toLong(), hash(bytes), 3, hash("am/a:3\nabc".encodeToByteArray()))

    @Test fun concurrentRequestsDownloadOnceAndCorruptionRequiresConsentAgain(): Unit = runTest {
        val root = Files.createTempDirectory("models").toFile()
        try {
            val bytes = archive()
            var gets = 0
            val model = VoiceModel(root, spec(bytes)) { file, _ -> gets++; delay(10); file.writeBytes(bytes) }
            assertFalse(model.prepare(false))
            assertEquals(0, gets)
            awaitAll(async { model.prepare(true) }, async { model.prepare(true) }).forEach { assertTrue(it) }
            assertTrue(model.prepare(false))
            val data = root.resolve("model/am/a")
            assertEquals("abc", data.readText())
            assertEquals(1, gets)
            data.writeText("bad")
            assertFalse(model.prepare(false))
            assertEquals(1, gets)
            assertTrue(model.prepare(true))
            assertEquals(2, gets)
            assertEquals("abc", data.readText())
            assertEquals(listOf("model"), root.list()!!.toList())
        } finally { root.deleteRecursively() }
    }

    @Test fun invalidAndCancelledDownloadsLeaveNoPartialModel(): Unit = runTest {
        val root = Files.createTempDirectory("models").toFile()
        try {
            val bytes = archive()
            val ok = spec(bytes)
            val escape = archive("../../escaped")
            for ((pkg, content) in listOf(
                ok to bytes.copyOf(bytes.size - 1), ok to bytes.plus(1.toByte()), ok to ByteArray(bytes.size),
                ok.copy(expanded = 2) to bytes, ok.copy(treeHash = "bad") to bytes, spec(escape) to escape,
            )) {
                val model = VoiceModel(root, pkg) { file, _ -> file.writeBytes(content) }
                try { model.prepare(true); fail() }
                catch (e: CancellationException) { throw e }
                catch (_: Exception) { assertTrue(root.list()!!.isEmpty()) }
            }
            val started = CompletableDeferred<Unit>()
            val model = VoiceModel(root, ok) { file, _ ->
                file.writeBytes(bytes)
                started.complete(Unit)
                awaitCancellation()
            }
            val job = launch { model.prepare(true) }
            started.await()
            job.cancelAndJoin()
            assertTrue(root.list()!!.isEmpty())
        } finally { root.deleteRecursively() }
    }
}
