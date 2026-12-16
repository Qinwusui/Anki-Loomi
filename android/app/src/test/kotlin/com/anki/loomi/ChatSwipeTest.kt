package com.anki.loomi

import android.app.Application
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import com.anki.loomi.chat.ChatScreen
import com.anki.loomi.chat.Intent
import com.anki.loomi.chat.State
import com.anki.loomi.chat.buildChatItems
import com.anki.loomi.designsystem.FluentGlassTheme
import com.anki.loomi.designsystem.LocalMember
import com.anki.loomi.model.Couple
import com.anki.loomi.model.Membership
import com.anki.loomi.model.Message
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** 在虚拟时钟下分帧拖动真实消息行，验证滑动、引用和回弹。 */
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w390dp-h844dp")
class ChatSwipeTest {
    @get:Rule val ui = createComposeRule()

    /** 超过阈值后展示引用栏，消息允许上移但不能变窄。 */
    @Test fun outgoingSwipeKeepsWidthWhenQuoteAppears(): Unit = swipe("me", 6, true)

    /** 收到的消息短滑后回弹，不能误触发引用。 */
    @Test fun incomingShortSwipeKeepsWidthWithoutQuoting(): Unit = swipe("other", 2, false)

    private fun swipe(sender: String, steps: Int, quote: Boolean) {
        val member = Membership("me", Couple("pair", status = "active", partnerId = "other"))
        val row = Message(id = "m", senderId = sender, clientMsgId = "client", seq = 1,
            msgType = "markdown", contentMd = "这是一条 **富文本** 消息。", createdAt = 1)
        val chat = mutableStateOf(State(items = buildChatItems(listOf(row), emptyList(), member.uid)))
        val quotes = mutableListOf<String?>()
        ui.setContent {
            FluentGlassTheme {
                CompositionLocalProvider(LocalMember provides member) {
                    ChatScreen(chat.value) { event ->
                        if (event is Intent.Quote) {
                            quotes.add(event.row?.messageId)
                            chat.value = chat.value.copy(quote = event.row)
                        }
                    }
                }
            }
        }
        val bubble = ui.onNodeWithTag("message.m", useUnmergedTree = true)
        val list = ui.onNodeWithTag("messages")
        fun bounds() = bubble.fetchSemanticsNode().boundsInRoot
        ui.waitUntil(5_000) { bounds().width > 100f }
        val before = bounds()
        val start = before.center - list.fetchSemanticsNode().boundsInRoot.topLeft
        // 左侧气泡可能移出可见区域，测量实际布局宽度，排除屏幕裁剪。
        fun width() = bubble.fetchSemanticsNode().size.width
        val widths = mutableListOf(width())
        var distance = 0f
        ui.mainClock.autoAdvance = false
        list.performTouchInput { down(start) }
        repeat(steps) {
            list.performTouchInput { moveBy(Offset(-15f, 0f)) }
            ui.mainClock.advanceTimeByFrame()
            widths.add(width())
            distance = maxOf(distance, before.right - bounds().right)
        }
        list.performTouchInput { up() }
        repeat(30) {
            ui.mainClock.advanceTimeByFrame()
            widths.add(width())
        }
        ui.mainClock.autoAdvance = true
        ui.waitForIdle()
        assertTrue(distance > 0f)
        assertEquals(if (quote) listOf("m") else emptyList(), quotes)
        if (quote) ui.onNodeWithTag("quote.cancel").assertIsDisplayed()
        else ui.onNodeWithTag("quote.cancel").assertDoesNotExist()
        assertEquals(before.left, bounds().left, 0f)
        assertEquals("Frame widths: $widths", listOf(widths.first()), widths.distinct())
    }
}
