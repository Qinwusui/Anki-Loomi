package com.anki.loomi

import android.app.Application
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performSemanticsAction
import com.anki.loomi.chat.ChatScreen
import com.anki.loomi.chat.Intent
import com.anki.loomi.chat.State
import com.anki.loomi.chat.buildChatItems
import com.anki.loomi.designsystem.*
import com.anki.loomi.model.Couple
import com.anki.loomi.model.Membership
import com.anki.loomi.model.Message
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** 长按只传当前消息标识，不传正文、其他消息或当前输入内容。 */
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w390dp-h844dp")
class LifeChatUiTest {
    @get:Rule val ui = createComposeRule()

    @Test fun onlySelectedIdGoesToAssistant(): Unit {
        val member = Membership("me", Couple("pair", status = "active", partnerId = "other"))
        val row = Message(id = "m", senderId = "other", clientMsgId = "client", seq = 1,
            msgType = "markdown", contentMd = "午饭 33 元", createdAt = 1)
        val chat = State(items = buildChatItems(listOf(row), emptyList(), member.uid))
        val calls = mutableListOf<Triple<String,String,List<String>>>()
        val launcher = LifeAILauncher { feature, text, ids -> calls += Triple(feature, text, ids) }
        ui.setContent {
            FluentGlassTheme {
                CompositionLocalProvider(LocalMember provides member, LocalLifeAI provides launcher) {
                    ChatScreen(chat, draft = "原草稿") { assertFalse(it is Intent.Send) }
                }
            }
        }
        fun open(tag: String): Unit {
            ui.onNodeWithTag("message.m", useUnmergedTree = true).performSemanticsAction(SemanticsActions.OnLongClick)
            ui.onNodeWithTag(tag).performSemanticsAction(SemanticsActions.OnClick)
        }
        open("chat.ai.m")
        open("chat.receipt.m")
        ui.runOnIdle { assertEquals(listOf(Triple("chat", "", listOf("m")), Triple("receipt", "", listOf("m"))), calls) }
    }
}
