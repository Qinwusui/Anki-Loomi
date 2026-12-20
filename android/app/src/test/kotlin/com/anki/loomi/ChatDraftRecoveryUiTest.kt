package com.anki.loomi

import android.app.Application
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import com.anki.loomi.chat.ChatScreen
import com.anki.loomi.chat.Intent
import com.anki.loomi.chat.State
import com.anki.loomi.designsystem.FluentGlassTheme
import com.anki.loomi.designsystem.LocalMember
import com.anki.loomi.model.Couple
import com.anki.loomi.model.Membership
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** 读取失败不直接丢弃本机草稿。清除必须再确认。 */
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w390dp-h844dp")
class ChatDraftRecoveryUiTest {
    @get:Rule val ui = createComposeRule()

    @Test fun retryAndExplicitDiscard(): Unit {
        val member = Membership("me", Couple("pair", status = "active", partnerId = "other"))
        val events = mutableListOf<Boolean>()
        ui.setContent {
            FluentGlassTheme {
                CompositionLocalProvider(LocalMember provides member) {
                    ChatScreen(State(draftUnavailable = true)) { event ->
                        if (event is Intent.ReloadDraft) events.add(event.discard)
                    }
                }
            }
        }
        ui.onNodeWithTag("draft.reload").performClick()
        ui.onNodeWithTag("draft.discard").performClick()
        ui.onNodeWithTag("draft.discard.cancel").performClick()
        ui.runOnIdle { assertEquals(listOf(false), events) }
        ui.onNodeWithTag("draft.discard").performClick()
        ui.onNodeWithTag("draft.discard.confirm").performClick()
        ui.runOnIdle { assertEquals(listOf(false, true), events) }
    }
}
