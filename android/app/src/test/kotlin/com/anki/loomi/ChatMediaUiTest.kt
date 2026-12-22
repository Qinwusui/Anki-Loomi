package com.anki.loomi

import android.app.Application
import java.io.File
import androidx.compose.runtime.*
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import com.anki.loomi.chat.*
import com.anki.loomi.chat.State
import com.anki.loomi.sync.ChatSource
import com.anki.loomi.sync.ImageText
import com.anki.loomi.model.ChatAttachment
import com.anki.loomi.designsystem.*
import com.anki.loomi.model.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.RobolectricTestRunner

/** 本地构造独立消息和图文，无账号、无网络、不会读相册或发送真实聊天。 */
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w390dp-h844dp")
class ChatMediaUiTest {
    @get:Rule val ui = createComposeRule()
    private val member = Membership("me", Couple("pair", status = "active", partnerId = "other"))
    private val events = mutableListOf<Intent>()
    private val file = ChatAttachment("raw", "thumb", "file", "旅行清单.pdf", "application/pdf", 19200)
    private var state by mutableStateOf(State())
    private fun node(tag: String) = ui.onNodeWithTag(tag, useUnmergedTree = true)
    private fun open() {
        ui.setContent {
            FluentGlassTheme {
                CompositionLocalProvider(LocalMember provides member) {
                    ChatScreen(state) { events.add(it) }
                }
            }
        }
    }

    private fun received(type: String, meta: ChatAttachment?, text: String = ""): State {
        val row = Message("m", "pair", "other", "client", 1, type, text,
            mediaId = "raw".takeIf { type != "markdown" }, createdAt = now(),
            attachmentsJson = meta?.let { codec.encodeToString(listOf(it)) })
        return State(items = buildChatItems(listOf(row), emptyList(), "me"))
    }

    /** 长按普通文字只展示有署名的入口，不读取模型。 */
    @Test fun translationMenuNeedsExplicitTap(): Unit {
        state = received("markdown", null, "Good evening")
        open()
        node("message.m").performSemanticsAction(SemanticsActions.OnLongClick)
        node("chat.translate.m").assertExists()
        ui.onNodeWithContentDescription("Google Translate", useUnmergedTree = true).assertExists()
        node("translation.sheet").assertDoesNotExist()
        node("chat.translate.m").performSemanticsAction(SemanticsActions.OnClick)
        ui.runOnIdle {
            val target = TranslationTarget(member.key, ChatSource("m", 1))
            assertEquals(Intent.Translate(TranslationAction.Start(target)), events.filterIsInstance<Intent.Translate>().single())
        }
    }

    /** 仅在有本机转写时翻译，面板关闭或失去身份后不展示先前译文。 */
    @Test fun translateVoiceAndReturnWithoutRetranscribing(): Unit {
        val source = ChatSource("m", 1)
        val target = TranslationTarget(member.key, source, "raw")
        val voice = VoiceTextView(ChatVoice(member.key, source, "raw"), VoiceText.Found("晚上好"))
        state = received("voice", null).copy(pageReady = true, voiceText = voice)
        open()
        node("voiceText.translate").performClick()
        val view = TranslationView(target, "晚上好", TranslateDirection.ToEnglish, TranslationResult.NeedsModel)
        ui.runOnIdle {
            assertTrue(Intent.Translate(TranslationAction.Start(target)) in events)
            state = state.copy(translation = view)
        }
        ui.onNodeWithText("30 MB", substring = true).assertExists()
        node("translation.download").performClick()
        val found = view.copy(result = TranslationResult.Found("Good evening"))
        ui.runOnIdle {
            assertTrue(Intent.Translate(TranslationAction.Download(target)) in events)
            state = state.copy(translation = found)
        }
        ui.onNodeWithContentDescription("Google Translate", useUnmergedTree = true).assertExists()
        ui.onNodeWithText("Good evening").assertExists()
        ui.onNodeWithText("晚上好").assertDoesNotExist()
        node("translation.toggle").performClick()
        ui.runOnIdle {
            assertTrue(Intent.Translate(TranslationAction.Toggle(target)) in events)
            state = state.copy(translation = found.copy(showOriginal = true))
        }
        ui.onNodeWithText("晚上好").assertExists()
        ui.onNodeWithText("Good evening").assertDoesNotExist()
        node("translation.menu").performClick()
        node("translation.reverse").performClick()
        node("sheet.close").performClick()
        ui.runOnIdle {
            assertTrue(Intent.Translate(TranslationAction.Reverse(target)) in events)
            assertTrue(Intent.Translate(TranslationAction.Close) in events)
            state = state.copy(translation = null)
        }
        node("voiceText.result").assertExists()
        ui.runOnIdle {
            assertTrue(events.none { it is Intent.Voice || it is Intent.Viewed })
            state = state.copy(translation = found.copy(target = target.copy(owner = "other/pair")))
        }
        ui.onNodeWithText("Good evening").assertDoesNotExist()
    }

    /** 失败时保留聊天原文，重试、取消都由本人操作，面板遮挡时不标已读。 */
    @Test fun failedTranslationKeepsOriginalAndBlocksReadPosition(): Unit {
        val target = TranslationTarget(member.key, ChatSource("m", 1))
        val original = "2*3=6，账号 alice_b\n`x_y`"
        val view = TranslationView(target, original, TranslateDirection.ToEnglish, TranslationResult.Failed)
        state = received("markdown", null, original).copy(pageReady = true, translation = view)
        open()
        node("translation.original").assertTextEquals(original)
        node("translation.retry").performClick()
        ui.runOnIdle {
            assertTrue(Intent.Translate(TranslationAction.Retry(target)) in events)
            assertTrue(events.none { it is Intent.Viewed })
            state = state.copy(translation = view.copy(result = TranslationResult.Translating))
        }
        node("sheet.close").performClick()
        ui.runOnIdle {
            assertTrue(Intent.Translate(TranslationAction.Close) in events)
            state = state.copy(translation = null)
        }
        ui.runOnIdle { assertTrue(Intent.Viewed(1) in events) }
    }

    /** 仅长按已送达语音打开菜单，仍需主动点击才进入本机转写。 */
    @Test fun voiceMenuOffersTranscriptionWithoutOpeningIt(): Unit {
        state = received("voice", null)
        open()
        node("message.m").performSemanticsAction(SemanticsActions.OnLongClick)
        node("chat.voiceText.m").assertExists()
        node("voiceText.sheet").assertDoesNotExist()
    }

    /** 下载、取消与重试各自显式派发。面板遮挡期间不更新已读，不暴露另一会话的结果。 */
    @Test fun voiceActionsAndPrivateResultStayInCurrentChat(): Unit {
        val target = ChatVoice(member.key, ChatSource("m", 1), "raw")
        state = received("voice", null)
        open()
        node("message.m").performSemanticsAction(SemanticsActions.OnLongClick)
        node("chat.voiceText.m").performSemanticsAction(SemanticsActions.OnClick)
        ui.runOnIdle {
            assertEquals(Intent.Voice(VoiceAction.Read(target)), events.filterIsInstance<Intent.Voice>().single())
            state = state.copy(pageReady = true, voiceText = VoiceTextView(target, VoiceText.NeedsModel))
        }
        node("voiceText.download").performClick()
        ui.runOnIdle {
            assertTrue(Intent.Voice(VoiceAction.Download(target)) in events)
            state = state.copy(voiceText = VoiceTextView(target, VoiceText.Downloading))
        }
        node("sheet.close").performClick()
        ui.runOnIdle {
            assertTrue(Intent.Voice(VoiceAction.Close) in events)
            state = state.copy(voiceText = VoiceTextView(target, VoiceText.Engine))
        }
        node("voiceText.retry").performClick()
        ui.runOnIdle {
            assertEquals(2, events.count { it == Intent.Voice(VoiceAction.Read(target)) })
            state = state.copy(voiceText = VoiceTextView(target, VoiceText.Found("语音内容")))
        }
        ui.onNodeWithText("语音内容").assertExists()
        ui.runOnIdle {
            assertTrue(events.none { it is Intent.Viewed || it is Intent.Create || it is Intent.Image })
            state = state.copy(voiceText = VoiceTextView(target.copy(owner = "other/pair"), VoiceText.Found("隐私")))
        }
        ui.onNodeWithText("隐私").assertDoesNotExist()
    }

    /** 引擎不可用时原气泡保留播放控件。关闭面板只恢复阅读，不自动重试或发送。 */
    @Test fun voiceReturningToViewportRevalidatesStaleFile(): Unit {
        state = received("voice", null).copy(pageReady = true, media = mapOf("raw" to File("/removed.bin")))
        open()
        ui.runOnIdle { assertTrue(events.contains(Intent.VisibleThumbnails(listOf("raw")))) }
    }

    @Test fun failedVoiceRecognitionKeepsPlaybackAvailable(): Unit {
        val target = ChatVoice(member.key, ChatSource("m", 1), "raw")
        state = received("voice", null).copy(pageReady = true, media = mapOf("raw" to File("/recording.mp4")),
            voiceText = VoiceTextView(target, VoiceText.Engine))
        open()
        node("sheet.close").performClick()
        ui.runOnIdle {
            assertEquals(listOf(Intent.Voice(VoiceAction.Close)), events.filterIsInstance<Intent.Voice>())
            state = state.copy(voiceText = null)
        }
        ui.onNodeWithContentDescription("播放", useUnmergedTree = true).assertExists()
        ui.runOnIdle { assertTrue(Intent.Viewed(1) in events) }
    }

    /** 点击图片打开原图，长按只弹菜单，不能擅自读取或发起识别。 */
    @Test fun imageLongPressOffersLocalTextOnlyForLiveImages(): Unit {
        state = received("image", null)
        open()
        node("media.raw").performSemanticsAction(SemanticsActions.OnLongClick)
        node("chat.imageText.m").assertExists()
        ui.runOnIdle {
            assertTrue(events.none { it is Intent.OpenAttachment || it is Intent.Create })
            state = received("video", file.copy(kind = "video"))
        }
        node("chat.imageText.m").assertDoesNotExist()
    }

    /** 长按目标不默认选第一张。预览与使用结果分开处理。 */
    @Test fun inlineLongPressReadsOnlySelectedOriginalAndOffersExplicitActions(): Unit {
        val images = listOf(file.copy(kind = "image"), file.copy(mediaId = "second", thumbId = "small", kind = "image"))
        val row = Message("m", "pair", "other", "client", 1, "markdown",
            "![甲](loomi://media/raw) ![乙](loomi://media/second)", attachmentsJson = codec.encodeToString(images))
        val target = ChatImage(member.key, ChatSource("m", 1), "second")
        state = State(items = buildChatItems(listOf(row), emptyList(), "me"))
        open()
        node("inline.second").performSemanticsAction(SemanticsActions.OnLongClick)
        node("chat.imageText.m").performSemanticsAction(SemanticsActions.OnClick)
        ui.runOnIdle {
            assertEquals(listOf(Intent.Image(ImageAction.Read(target))), events.filterIsInstance<Intent.Image>())
            state = state.copy(imageText = ImageTextView(target, ImageText.Found("本机识别", listOf(ScannedPayment(456, "收入")))))
        }
        ui.onNodeWithText("本机识别").assertExists()
        ui.runOnIdle { assertEquals(1, events.filterIsInstance<Intent.Image>().size) }
        node("imageText.copy").performClick()
        node("imageText.bill.0").performClick()
        ui.runOnIdle {
            assertTrue(Intent.Image(ImageAction.Copy(target)) in events)
            assertTrue(Intent.Image(ImageAction.Bill(target, 0)) in events)
            assertTrue(events.none { it is Intent.Create || it is Intent.OpenAttachment })
            state = state.copy(imageText = ImageTextView(target.copy(owner = "other/pair"), ImageText.Found("不应展示", emptyList())))
        }
        ui.onNodeWithText("不应展示").assertDoesNotExist()
    }

    /** 图文的第二张仍是 A，直接长按重复图片只能出现一个操作。 */
    @Test fun repeatedImagesKeepRenderedPositions(): Unit {
        val row = Message("m", "pair", "other", "client", 1, "markdown",
            "![甲](loomi://media/raw) ![乙](loomi://media/raw) ![丙](loomi://media/second)")
        state = State(items = buildChatItems(listOf(row), emptyList(), "me"))
        open()
        node("message.m").performSemanticsAction(SemanticsActions.OnLongClick)
        node("chat.imageText.m.2").performSemanticsAction(SemanticsActions.OnClick)
        val source = ChatSource("m", 1)
        ui.runOnIdle {
            assertEquals(Intent.Image(ImageAction.Read(ChatImage(member.key, source, "raw"))),
                events.filterIsInstance<Intent.Image>().single())
        }
        node("message.m").performSemanticsAction(SemanticsActions.OnLongClick)
        node("chat.imageText.m.3").performSemanticsAction(SemanticsActions.OnClick)
        ui.runOnIdle {
            assertEquals(Intent.Image(ImageAction.Read(ChatImage(member.key, source, "second"))),
                events.filterIsInstance<Intent.Image>().last())
        }
        ui.onAllNodesWithTag("inline.raw", useUnmergedTree = true)[1].performSemanticsAction(SemanticsActions.OnLongClick)
        node("chat.imageText.m").assertExists()
        node("chat.imageText.m.2").assertDoesNotExist()
    }

    /** 识别面板覆盖期间，底下的新消息不能被标记已读。 */
    @Test fun imageTextSheetDoesNotAdvanceReadPosition(): Unit {
        val target = ChatImage(member.key, ChatSource("m", 1), "raw")
        state = received("image", null).copy(pageReady = true, imageText = ImageTextView(target, ImageText.Empty))
        open()
        node("imageText.manual").assertExists()
        ui.runOnIdle {
            assertTrue(events.none { it is Intent.Viewed })
            state = state.copy(imageText = null)
        }
        ui.runOnIdle { assertTrue(Intent.Viewed(1) in events) }
    }

    @Test fun localMarkdownIsRenderedAndNeverRequestsTheOriginalUntilSent() {
        val uri = "file:///sample.bin"
        val draft = MediaPick(uri, "示例.png", "image/png", "image", 100L, token = "[图片1]")
        val task = MediaTransfer(member.key, Outgoing("job", "markdown", "文字 [图片1]"), listOf(MediaPart(draft)), 1L)
        val pending = Pending(task.message, false, 1L, task)
        state = State(items = buildChatItems(emptyList(), listOf(pending), "me"),
            media = mapOf(uri to java.io.File("/sample.bin")))
        open()
        node("inline.local:[图片1]").assertExists()
        node("media.upload.job").assertExists()
        ui.runOnIdle {
            assertTrue(events.none { it is Intent.VisibleThumbnails || it is Intent.OpenAttachment })
        }
    }

    @Test fun filePreviewRequestsOnlyThumbAndTapOpensOriginalOnce() {
        state = received("markdown", file, "[文件] 请升级恋屿查看附件")
        open()
        node("media.raw").assertIsDisplayed()
        ui.onNodeWithText("旅行清单.pdf", useUnmergedTree = true).assertExists()
        ui.runOnIdle {
            assertTrue(events.any { it == Intent.VisibleThumbnails(listOf("thumb")) })
            assertTrue(events.none { it is Intent.OpenAttachment })
        }
        node("media.raw").performClick()
        ui.runOnIdle {
            assertEquals(Intent.OpenAttachment("raw", "file", file.name, file.mime),
                events.filterIsInstance<Intent.OpenAttachment>().single())
            state = state.copy(downloads = mapOf("raw" to 34))
        }
        node("media.download.raw").assertIsDisplayed()
        node("media.raw").assertIsNotEnabled()
    }

    @Test fun videoCoverShowsTimeAndTapRequestsPlayback() {
        val meta = file.copy(name = "旅行.mp4", mime = "video/mp4", kind = "video", durationMs = 65000)
        state = received("video", meta)
        open()
        ui.onNodeWithText("1:05", useUnmergedTree = true).assertExists()
        node("media.raw").performClick()
        ui.runOnIdle {
            assertTrue(events.any { it == Intent.OpenAttachment("raw", "video", meta.name, meta.mime) })
            assertTrue(events.none { it is Intent.VisibleThumbnails && "raw" in it.ids })
        }
    }

    @Test fun inlineAndLegacyImagesCanBeOpenedWithoutPrefetchingTheOriginal() {
        state = received("markdown", file.copy(kind = "image"), "说明 ![照片](loomi://media/raw)")
        open()
        node("inline.raw").performClick()
        ui.runOnIdle {
            assertTrue(events.any { it == Intent.VisibleThumbnails(listOf("thumb")) })
            assertTrue(events.any { it == Intent.OpenAttachment("raw", "image") })
            state = received("image", null)
        }
        node("media.raw").assertIsDisplayed().performClick()
        ui.runOnIdle { assertEquals(2, events.filterIsInstance<Intent.OpenAttachment>().size) }
    }

    @Test fun localPreviewIsPresentedBeforeUploadAndFailedBubbleCanRetryOrCancel() {
        val pick = MediaPick("content://demo", file.name, file.mime, file.kind, file.sizeBytes)
        val prepared = PreparedMedia("private.bin", "", file.name, file.mime, file.kind, file.sizeBytes)
        val task = MediaTransfer(member.key, Outgoing("job", "file"), listOf(MediaPart(pick, prepared)), 1000)
        fun local(phase: TransferPhase): State {
            val pending = Pending(task.message, phase == TransferPhase.Failed, 1, task.copy(phase = phase, progress = 63))
            return State(items = buildChatItems(emptyList(), listOf(pending), "me"))
        }
        state = local(TransferPhase.Preparing)
        open()
        node("media.pending.job").assertIsDisplayed()
        ui.waitForIdle()
        ui.runOnIdle {
            assertTrue(events.contains(Intent.PreviewPresented("job")))
            state = local(TransferPhase.Uploading)
        }
        ui.onNodeWithText("上传中 63%", useUnmergedTree = true).assertIsDisplayed()
        node("media.cancel.job").assertIsDisplayed()
        ui.runOnIdle { state = local(TransferPhase.Failed) }
        node("media.retry.job").performClick()
        node("media.cancel.job").performClick()
        ui.runOnIdle {
            assertTrue(Intent.RetryUpload("job") in events)
            assertTrue(Intent.CancelUpload("job") in events)
        }
    }
}
