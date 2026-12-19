package com.anki.loomi.chat

import com.anki.loomi.model.*
import com.anki.loomi.sync.ChatSource
import com.google.android.gms.tasks.TaskCompletionSource
import java.io.IOException
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

/** 仅替换系统模型，实际走消息解析、会话控制和结果切换。 */
@OptIn(ExperimentalCoroutinesApi::class)
class ChatTranslationTest {
    private val target = TranslationTarget("u/p", ChatSource("m", 7))
    private val msg = Message("m", "p", "other", "client", 7, "markdown", "Good evening")
    private val member = Membership("u", Couple("p", status = "active", partnerId = "other"))
    private fun items(row: Message) = buildChatItems(listOf(row), emptyList(), "u")

    /** ML Kit 下载成功回传 Void，不能把 null 当超时；取消后晚到的 SDK 结果也不再使用。 */
    @Test fun acceptsEmptyDownloadSuccessButRejectsTimeoutAndIgnoresLateResult(): Unit = runTest {
        val complete = TaskCompletionSource<Void?>()
        complete.setResult(null)
        assertNull(complete.task.awaitLocal())
        val timedOut = TaskCompletionSource<Boolean>()
        assertTrue(runCatching { timedOut.task.awaitLocal() }.exceptionOrNull() is IOException)
        val late = TaskCompletionSource<String>()
        val work = launch { late.task.awaitLocal(); fail("已关闭的翻译不应恢复") }
        runCurrent()
        work.cancelAndJoin()
        late.setResult("译文")
        advanceUntilIdle()
    }

    @Test fun onlyVisibleDeliveredBodyExcludingCardsPreviewsAndAttachments(): Unit {
        val row = msg.copy(contentMd = "**早安** ![照片](loomi://media/photo) [朋友](https://example.org)",
            quotePostId = "other", quotePostExcerpt = "秘密")
        assertEquals("早安 朋友", target.original(items(row), null))
        assertTrue(target.matches(row, member, "早安 朋友"))
        assertFalse(target.matches(row.copy(senderId = "visitor"), member, "早安 朋友"))
        assertFalse(target.matches(row.copy(contentMd = "替换"), member, "早安 朋友"))
        assertFalse(target.matches(row.copy(botCard = "unknown"), member, "早安 朋友"))
        assertFalse(target.matches(row.copy(coupleId = "other"), member, "早安 朋友"))
        assertFalse(target.matches(row.copy(recalledAt = 42), member, "早安 朋友"))
        assertFalse(target.matches(row.copy(seq = 1), member, "早安 朋友"))
        for (bad in listOf(msg.copy(msgType = "system"), msg.copy(cycleCard = 1), msg.copy(recalledAt = 42),
            msg.copy(msgType = "file"), msg.copy(contentMd = "![照片](loomi://media/photo)"), msg.copy(seq = 0))) {
            assertNull(target.original(items(bad), null))
        }
        // 不认识的服务端专有卡片会降级为摘要显示，但不能把摘要当作可翻译聊天。
        assertNull(target.original(items(msg.copy(botCard = "unknown")), null))
        val bubble = items(msg).filterIsInstance<BubbleItem>().single()
        assertNull(bubble.copy(status = MsgStatus.Failed).translationBody())
        assertNull(bubble.copy(status = MsgStatus.Sending).translationBody())
    }

    @Test fun downloadRequiresConsentRechecksAvailabilityAndKeepsOriginalOnFailure(): Unit = runTest {
        var state = State(items = items(msg))
        var attempts = 0
        val translated = mutableListOf<Pair<TranslateDirection, String>>()
        val controller = ChatTranslation({ state }, { state = state.copy(translation = it) },
            { _, _, session -> session == "active" }, {
                if (it && ++attempts == 1) throw IOException()
                attempts >= 3
            }, { direction, original ->
                translated.add(direction to original)
                if (translated.size == 1) "" else "晚上好"
            }, { launch(block = it) })
        fun act(action: TranslationAction) {
            controller.accept(action, "active")
            advanceUntilIdle()
        }
        act(TranslationAction.Download(target))
        act(TranslationAction.Start(target))
        assertEquals(TranslationResult.NeedsModel, state.translation?.result)
        act(TranslationAction.Download(target.copy(owner = "x")))
        assertEquals(0, attempts)
        act(TranslationAction.Download(target))
        assertEquals(TranslationResult.DownloadFailed, state.translation?.result)
        assertEquals("Good evening", state.translation?.original)
        act(TranslationAction.Download(target))
        assertEquals(TranslationResult.DownloadFailed, state.translation?.result)
        assertTrue(translated.isEmpty())
        act(TranslationAction.Download(target))
        assertEquals(TranslationResult.Failed, state.translation?.result)
        act(TranslationAction.Retry(target))
        assertEquals(TranslationResult.Found("晚上好"), state.translation?.result)
        assertEquals(TranslateDirection.ToChinese to "Good evening", translated.last())
        act(TranslationAction.Toggle(target))
        assertTrue(state.translation!!.showOriginal)
        act(TranslationAction.Toggle(target))
        assertFalse(state.translation!!.showOriginal)
        assertEquals(2, translated.size)
        assertFalse(state.translation.toString().contains("晚上好"))
        assertFalse(state.translation.toString().contains("Good evening"))
        act(TranslationAction.Reverse(target))
        assertEquals(TranslateDirection.ToEnglish to "Good evening", translated.last())
        act(TranslationAction.Close)
        assertNull(state.translation)
    }

    @Test fun voiceRequiresMatchingTranscriptAndRetainsItAfterSwitchAndClose(): Unit = runTest {
        val voice = ChatVoice("u/p", target.source, "audio")
        val source = target.copy(voiceId = voice.id)
        val row = msg.copy(msgType = "voice", mediaId = voice.id, contentMd = "")
        val transcript = VoiceTextView(voice, VoiceText.Found("晚上好"))
        var state = State(items = items(row), voiceText = transcript)
        assertNull(source.original(state.items, transcript.copy(target = voice.copy(owner = "x"))))
        assertNull(source.original(state.items, transcript.copy(result = VoiceText.Engine)))
        assertNull(source.original(state.items, null))
        assertTrue(source.matches(row, member, "晚上好"))
        assertFalse(source.matches(row.copy(mediaId = "other"), member, "晚上好"))
        val controller = ChatTranslation({ state }, { state = state.copy(translation = it) },
            { _, _, _ -> true }, { consent -> assertFalse(consent); true },
            { direction, text ->
                assertEquals(TranslateDirection.ToEnglish, direction)
                assertEquals("晚上好", text)
                "Good evening"
            }, { launch(block = it) })
        controller.accept(TranslationAction.Start(source), "active")
        advanceUntilIdle()
        assertEquals(TranslationResult.Found("Good evening"), state.translation?.result)
        controller.accept(TranslationAction.Toggle(source), "active")
        advanceUntilIdle()
        assertEquals("晚上好", state.translation?.original)
        controller.clear()
        assertNull(state.translation)
        assertSame(transcript, state.voiceText)
    }

    /** 宿主暂停会取消下载，不能被随后到达的点击重新打开。 */
    @Test fun pausedHostCancelsDownloadAndRejectsQueuedStart(): Unit = runTest {
        var state = State(items = items(msg))
        var stopped = false
        val controller = ChatTranslation({ state }, { state = state.copy(translation = it) },
            { _, _, _ -> true }, { consent ->
                if (consent) try { awaitCancellation() } finally { stopped = true }
                false
            }, { _, _ -> error("未安装模型") }, { launch(block = it) })
        controller.accept(TranslationAction.Start(target), "active")
        runCurrent()
        controller.accept(TranslationAction.Download(target), "active")
        runCurrent()
        assertEquals(TranslationResult.Downloading, state.translation?.result)
        controller.setVisible(false)
        controller.accept(TranslationAction.Start(target), "active")
        advanceUntilIdle()
        assertTrue(stopped)
        assertNull(state.translation)
        controller.setVisible(true)
        controller.accept(TranslationAction.Start(target), "active")
        runCurrent()
        assertEquals(TranslationResult.NeedsModel, state.translation?.result)
    }

    @Test fun lateWorkCannotReplaceNewMessageOrSurviveLostAccess(): Unit = runTest {
        val another = target.copy(source = ChatSource("b", 8))
        val rows = listOf(msg, msg.copy(id = "b", seq = 8, clientMsgId = "b", contentMd = "晚安"))
        var state = State(items = buildChatItems(rows, emptyList(), "u"))
        var revoked = false
        val controller = ChatTranslation({ state }, { state = state.copy(translation = it) },
            { _, _, _ -> if (revoked) throw IOException() else true }, { true },
            { direction, _ ->
                withContext(NonCancellable) { delay(100) }
                if (direction == TranslateDirection.ToChinese) "旧结果" else "Good night"
            }, { launch(block = it) })
        controller.accept(TranslationAction.Start(target), "active")
        runCurrent()
        controller.accept(TranslationAction.Start(another), "active")
        advanceUntilIdle()
        assertEquals(TranslationResult.Found("Good night"), state.translation?.result)
        controller.accept(TranslationAction.Start(target), "active")
        runCurrent()
        revoked = true
        advanceUntilIdle()
        assertNull(state.translation)
        revoked = false
        controller.accept(TranslationAction.Start(target), "active")
        runCurrent()
        controller.clear()
        advanceUntilIdle()
        assertNull(state.translation)
    }
}
