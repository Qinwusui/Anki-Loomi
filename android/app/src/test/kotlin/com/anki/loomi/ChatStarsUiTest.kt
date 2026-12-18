package com.anki.loomi

import android.app.Application
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import com.anki.loomi.chat.*
import com.anki.loomi.designsystem.FluentGlassTheme
import com.anki.loomi.designsystem.LocalMember
import com.anki.loomi.model.ChatStar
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

/** 使用实际气泡、更多菜单和收藏夹验证长按、范围隔离、迁移预览和定位意图。 */
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w390dp-h844dp")
class ChatStarsUiTest {
    @get:Rule val ui = createComposeRule()

    @Test fun scopeMigrationAndOriginal(): Unit {
        val member = Membership("me", Couple("pair", status = "active", partnerId = "other"))
        val message = Message("m", "pair", "other", "client", 1, "text", "original")
        val mine = ChatStar("m", 1, false, "private")
        val shared = ChatStar("m", 1, true, "both", "rev")
        val rows = listOf(mine, shared).map { StarItem(it, "original") }
        val state = mutableStateOf(State(items = buildChatItems(listOf(message), emptyList(), member.uid)))
        val events = mutableListOf<Intent>()
        ui.setContent {
            FluentGlassTheme {
                CompositionLocalProvider(LocalMember provides member) {
                    ChatScreen(state.value, draft = "draft") { event ->
                        events.add(event)
                        if (event is Intent.Stars) when (val action = event.action) {
                            is StarAction.Open -> state.value = state.value.copy(stars =
                                StarView(true, action.target, rows, StarAccess.Online))
                            StarAction.Close -> state.value = state.value.copy(stars = StarView())
                            is StarAction.Change, is StarAction.Edit, StarAction.Refresh -> Unit
                        }
                    }
                }
            }
        }
        ui.onNodeWithTag("message.m", useUnmergedTree = true).performSemanticsAction(SemanticsActions.OnLongClick)
        ui.onNodeWithTag("chat.star.m").performSemanticsAction(SemanticsActions.OnClick)
        ui.onNodeWithTag("chat.stars.publish").performScrollTo().assertExists()
        ui.onNodeWithTag("chat.stars.scope.true").performScrollTo().performClick()
        ui.onNodeWithTag("chat.stars.publish").assertDoesNotExist()
        ui.onNodeWithTag("chat.stars.save").performScrollTo().performClick()
        ui.runOnIdle {
            assertTrue(events.contains(Intent.Stars(StarAction.Change(shared, shared))))
            assertTrue(events.none { it is Intent.Send })
            state.value = state.value.copy(stars = StarView())
        }
        ui.onNodeWithTag("chat.more").performClick()
        ui.onNodeWithTag("chat.stars.open").performSemanticsAction(SemanticsActions.OnClick)
        ui.onNodeWithTag("chat.stars.locate.${mine.key}").performScrollTo().performClick()
        ui.runOnIdle { assertTrue(events.contains(Intent.JumpToQuote("m"))) }
    }
}
