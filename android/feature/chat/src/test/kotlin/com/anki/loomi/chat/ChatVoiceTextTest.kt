package com.anki.loomi.chat

import com.anki.loomi.model.*
import com.anki.loomi.sync.ChatSource
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.file.Files
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

/** 真实控制器只替换网络与系统媒体库，验证明确同意、私密性与失效边界。 */
@OptIn(ExperimentalCoroutinesApi::class)
class ChatVoiceTextTest {
    private val target = ChatVoice("u/p", ChatSource("m", 7), "voice")
    private val msg = Message("m", "p", "other", "client", 7, "voice", "", mediaId = "voice")
    private val member = Membership("u", Couple("p", status = "active", partnerId = "other"))

    @Test fun validatesOriginalAndNeverUsesQuotedOrRecalledMedia(): Unit {
        assertTrue(target.matches(msg, member))
        val attachment = ChatAttachment("voice", "", "voice", "语音", "audio/mp4", 99)
        assertTrue(target.matches(msg.copy(attachmentsJson = codec.encodeToString(listOf(attachment))), member))
        assertFalse(target.matches(msg.copy(attachmentsJson = codec.encodeToString(listOf(attachment.copy(mediaId = "x")))), member))
        assertFalse(target.matches(msg.copy(recalledAt = 1), member))
        assertFalse(target.matches(msg.copy(msgType = "quote"), member))
        assertFalse(target.matches(msg.copy(cycleCard = 1), member))
        assertFalse(target.matches(msg.copy(senderId = "x"), member))
        assertFalse(target.matches(msg.copy(seq = 8), member))
        assertFalse(target.matches(msg, member.copy(uid = "x")))
    }

    @Test fun requiresDownloadConfirmationThenRetriesAndKeepsResultOnlyInView(): Unit = runTest {
        var view: VoiceTextView? = null
        var downloads = 0
        var installed = false
        val reads = mutableListOf<Boolean>()
        val controller = ChatVoiceText({ view }, { view = it }, { _, session -> session == "active" },
            { consent ->
                if (consent && ++downloads == 1) throw IOException()
                installed = installed || consent
                installed
            }, { _, _, retry ->
                reads.add(retry)
                if (retry) VoiceText.Found("你好") else VoiceText.Decode
            }, { launch(block = it) })
        fun act(action: VoiceAction) {
            controller.accept(action, "active")
            advanceUntilIdle()
        }
        act(VoiceAction.Download(target))
        act(VoiceAction.Read(target))
        assertEquals(VoiceText.NeedsModel, view?.result)
        assertEquals(0, downloads)
        assertTrue(reads.isEmpty())
        act(VoiceAction.Download(target.copy(id = "other")))
        assertEquals(0, downloads)
        act(VoiceAction.Download(target))
        assertEquals(VoiceText.DownloadFailed, view?.result)
        assertTrue(reads.isEmpty())
        act(VoiceAction.Download(target))
        assertEquals(VoiceText.Decode, view?.result)
        act(VoiceAction.Read(target))
        assertEquals(listOf(false, true), reads)
        assertEquals(VoiceText.Found("你好"), view?.result)
        assertFalse(view.toString().contains("你好"))
        act(VoiceAction.Close)
        assertNull(view)
    }

    @Test fun recallAndCancellationSuppressLateResultsAndAbortWork(): Unit = runTest {
        for (duringDownload in listOf(true, false)) for (close in listOf(true, false)) {
            var live = true
            var stopped = false
            var view: VoiceTextView? = null
            suspend fun work() {
                try { delay(500) } finally { stopped = true }
            }
            val controller = ChatVoiceText({ view }, { view = it }, { _, _ -> live },
                { consent -> if (consent) work(); !duringDownload || consent },
                { _, _, _ -> if (duringDownload) fail(); work(); VoiceText.Found("旧结果") },
                { launch(block = it) })
            controller.accept(VoiceAction.Read(target), "active")
            runCurrent()
            if (duringDownload) {
                controller.accept(VoiceAction.Download(target), "active")
                runCurrent()
            }
            if (close) {
                controller.clear()
                runCurrent()
                assertTrue(stopped)
            } else live = false
            advanceUntilIdle()
            assertNull(view)
        }
    }

    @Test fun unavailablePermissionCheckAndForbiddenOriginalBothClosePanel(): Unit = runTest {
        for (failedCheck in listOf(true, false)) {
            var view: VoiceTextView? = null
            var checks = 0
            val controller = ChatVoiceText({ view }, { view = it }, { _, _ ->
                if (failedCheck && ++checks == 3) throw IllegalStateException()
                true
            }, { true }, { _, _, _ ->
                if (!failedCheck) throw RequestFailure(403, "无权限")
                VoiceText.Found("旧结果")
            }, { launch(block = it) })
            controller.accept(VoiceAction.Read(target), "active")
            advanceUntilIdle()
            assertNull(view)
        }
    }

    @Test fun engineAndSilenceRemainRetryable(): Unit = runTest {
        var view: VoiceTextView? = null
        var unavailable = true
        val controller = ChatVoiceText({ view }, { view = it }, { _, _ -> true }, { true },
            { _, _, _ -> if (unavailable) throw UnsatisfiedLinkError(); VoiceText.Empty }, { launch(block = it) })
        controller.accept(VoiceAction.Read(target), "active")
        advanceUntilIdle()
        assertEquals(VoiceText.Engine, view?.result)
        unavailable = false
        controller.accept(VoiceAction.Read(target), "active")
        advanceUntilIdle()
        assertEquals(VoiceText.Empty, view?.result)
    }

    @Test fun downloadedVoiceHasOnlyAnAnonymousDescriptor(): Unit = runTest {
        val dir = Files.createTempDirectory("voice").toFile()
        try {
            val fd = readPrivateAttachment(dir, "voice", false, { open ->
                open().use { it.write(byteArrayOf(1, 2, 3)) }
            }) { handle ->
                assertTrue(dir.listFiles()!!.isEmpty())
                assertEquals(1, handle.read())
                assertTrue(handle.fd.valid())
                handle.fd
            }
            assertFalse(fd.valid())
        } finally { dir.deleteRecursively() }
    }

    @Test fun pcmPreservesMonoAndDownmixesOnlyOutputWindowWithoutOverflow(): Unit {
        val stereo = ByteBuffer.allocate(12).order(ByteOrder.LITTLE_ENDIAN)
        for (sample in listOf(1, 32767, 32767, -32768, 32766, 2)) stereo.putShort(sample.toShort())
        val mono = ShortArray(4)
        assertEquals(2, mixPcm(stereo, 2, 8, 2, mono))
        assertArrayEquals(shortArrayOf(32767, -1, 0, 0), mono)
        assertEquals(4, mixPcm(stereo, 2, 8, 1, mono))
        assertArrayEquals(shortArrayOf(32767, 32767, -32768, 32766), mono)
        assertThrows(IllegalArgumentException::class.java) { mixPcm(stereo, 0, 3, 1, mono) }
        assertThrows(IllegalArgumentException::class.java) { mixPcm(stereo, 0, 8, 0, mono) }
    }

    @Test fun combinesAllSpeechSegmentsAndIgnoresSilence(): Unit {
        val text = SpeechSegments()
        text.add("""{"text":"  "}""")
        assertEquals(VoiceText.Empty, text.result())
        text.add("""{"text":"你好 世界"}""")
        text.add("""{"text":"明天见"}""")
        assertEquals(VoiceText.Found("你好 世界\n明天见"), text.result())
    }
}
