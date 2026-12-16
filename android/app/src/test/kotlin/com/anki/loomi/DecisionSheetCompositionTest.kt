package com.anki.loomi

import android.app.Application
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertTextContains
import androidx.compose.ui.test.click
import androidx.compose.ui.test.isDialog
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onAllNodesWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTouchInput
import com.anki.loomi.chat.ChatScreen
import com.anki.loomi.chat.State as ChatState
import com.anki.loomi.chat.buildChatItems
import com.anki.loomi.decision.DecisionBindings
import com.anki.loomi.decision.DecisionHost
import com.anki.loomi.designsystem.FluentGlassTheme
import com.anki.loomi.designsystem.LocalDecisions
import com.anki.loomi.designsystem.LocalMember
import com.anki.loomi.model.Couple
import com.anki.loomi.model.DecisionRound
import com.anki.loomi.model.DecisionSnapshot
import com.anki.loomi.model.DecisionVote
import com.anki.loomi.model.Membership
import com.anki.loomi.model.Message
import com.anki.loomi.model.Session
import com.anki.loomi.model.User
import com.anki.loomi.model.Vault
import com.anki.loomi.model.codec
import com.anki.loomi.network.Api
import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respondOk
import io.ktor.http.HttpMethod
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.serialization.encodeToString
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.koin.compose.KoinApplication
import org.koin.dsl.module
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Uses synthetic messages and the real decision host; never connects to an account or phone. */
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w390dp-h844dp")
class DecisionSheetCompositionTest {
    @get:Rule val ui = createComposeRule()

    /** Local drawer navigation must not invalidate the background decision subscription. */
    @Test fun waitingSheetKeepsBackgroundCompositionAndBubbleBounds(): Unit {
        val member = Membership("me", Couple("pair", status = "active", partnerId = "other"))
        val round = DecisionRound("round", 1, "晚餐", listOf("面", "饭"), "invite", -1,
            false, false, false, "", 1, mine = DecisionVote(listOf(1, 2)))
        val response = codec.encodeToString(DecisionSnapshot(round, available = true))
        val revised = codec.encodeToString(DecisionSnapshot(round.copy(version = 2, mine = null), available = true))
        val vault = object : Vault {
            override val session = MutableStateFlow<Session?>(Session(User("me"), "session", "access", "refresh", Long.MAX_VALUE))
            override suspend fun save(session: Session?): Unit { this.session.value = session }
            override suspend fun deviceId(): String = "test-device"
            override suspend fun passphrase(): ByteArray = ByteArray(32)
        }
        val messages = listOf(
            Message(id = "invite", senderId = "me", clientMsgId = "client-invite", seq = 2,
                msgType = "markdown", contentMd = "邀请你一起决定", createdAt = 2),
            Message(id = "plain", senderId = "other", clientMsgId = "client-plain", seq = 1,
                msgType = "markdown", contentMd = "这是一条较长的普通消息，用于检查抽屉展开和收起时气泡宽度是否保持一致。", createdAt = 1),
        )
        val chat = ChatState(items = buildChatItems(messages, emptyList(), "me"))
        var revisionWrites = 0
        HttpClient(MockEngine { request ->
            respondOk(if (request.method == HttpMethod.Post) { revisionWrites++; revised } else response)
        }).use { client ->
            val api = Api(vault, Dispatchers.Unconfined, client, base = "https://test.invalid")
            var backgroundPasses = 0
            ui.setContent {
                KoinApplication(application = { modules(module { single { api } }, DecisionBindings().bindings) }) {
                    FluentGlassTheme {
                        CompositionLocalProvider(LocalMember provides member) {
                            DecisionHost("session", member, hidden = false) {
                                LocalDecisions.current
                                SideEffect { backgroundPasses++ }
                                ChatScreen(chat) {}
                            }
                        }
                    }
                }
            }
            ui.waitUntil(5_000) { ui.onAllNodesWithTag("decision.join").fetchSemanticsNodes().isNotEmpty() }
            ui.onNodeWithTag("decision.join").assertTextContains("等待对方填写")
            fun bounds() = listOf("plain", "invite").map {
                ui.onNodeWithTag("message.$it", useUnmergedTree = true).fetchSemanticsNode().boundsInRoot
            }
            val before = bounds()
            var baselinePasses = 0
            ui.runOnIdle { baselinePasses = backgroundPasses }

            ui.onNodeWithTag("decision.join").assertIsDisplayed().performClick()
            ui.onNodeWithTag("decision.panel").assertIsDisplayed()
            val opened = bounds()
            // Match the reported path: dismiss through the scrim, without pressing close.
            ui.onNode(isDialog()).performTouchInput { click(Offset(10f, 10f)) }
            ui.onNodeWithTag("decision.panel").assertDoesNotExist()
            val closed = bounds()

            ui.runOnIdle {
                assertEquals("Background passes $baselinePasses -> $backgroundPasses; bubble $before -> $opened -> $closed",
                    baselinePasses, backgroundPasses)
                assertEquals(before, opened)
                assertEquals(before, closed)
            }

            // Caching drawer navigation must still allow real server snapshots to refresh the card.
            ui.onNodeWithTag("decision.join").performClick()
            ui.onNodeWithTag("decision.modify").performClick()
            ui.onNodeWithTag("decision.submit").assertIsDisplayed()
            ui.onNode(isDialog()).performTouchInput { click(Offset(10f, 10f)) }
            ui.onNodeWithTag("decision.join").assertTextContains("参与决定")
            ui.runOnIdle {
                assertEquals(1, revisionWrites)
                assertTrue(backgroundPasses > baselinePasses)
            }
        }
    }
}
