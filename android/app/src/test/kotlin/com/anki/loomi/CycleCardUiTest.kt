package com.anki.loomi

import android.app.Application
import androidx.compose.runtime.*
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import com.anki.loomi.chat.ChatScreen
import com.anki.loomi.chat.Intent as ChatIntent
import com.anki.loomi.chat.State as ChatState
import com.anki.loomi.chat.buildChatItems
import com.anki.loomi.designsystem.*
import com.anki.loomi.model.*
import com.anki.loomi.settings.MyIntent
import com.anki.loomi.settings.MyScreen
import com.anki.loomi.settings.MyState
import java.time.LocalDate
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** 使用固定样例日期和假会话验证入口、预览和失效行为，不请求网络或操作真实记录。 */
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w390dp-h844dp")
class CycleCardUiTest {
    @get:Rule val ui = createComposeRule()
    private val today = LocalDate.of(2026, 5, 10)
    private val member = Membership("owner", Couple(id = "pair", status = "active", partnerId = "other"))
    private val owner = User("owner", gender = "female")
    private val day = CycleDay(today.toString(), pain = 0, note = "私人内容不可发送")
    private val selection = CycleCardSelection("pair", "owner", day.date, listOf("pain"), 480)
    private val card = CycleCard("owner", day.date, listOf(CycleCardItem("pain", "0 / 10")), true)
    private val pending = PendingCycleCard(selection, card, "fake-preview")
    private fun node(tag: String) = ui.onNodeWithTag(tag)
    private fun page(content: @Composable () -> Unit) {
        ui.setContent {
            FluentGlassTheme { CompositionLocalProvider(LocalMember provides member) { content() } }
        }
    }

    @Test fun ownerChoosesOnlyPainAndGoesToPreviewWithoutChangingConsent() {
        val state = MyState(book = CycleBook(days = listOf(day)), loading = false, today = today, cardOnline = true)
        val actions = mutableListOf<MyIntent>()
        page { MyScreen(owner, state, {}, null) { actions.add(it) } }
        node("cycle.today.menu").performClick()
        node("cycle.card.today").assertIsDisplayed().performClick()
        node("cycle.card.field.note").assertDoesNotExist()
        ui.onNodeWithText(day.note).assertDoesNotExist()
        node("cycle.card.next").assertIsNotEnabled()
        node("cycle.card.field.pain").assertIsOff().performClick()
        node("cycle.card.next").performScrollTo().performClick()
        ui.runOnIdle {
            val request = (actions.single() as MyIntent.PrepareCard).selection
            assertEquals(selection.copy(offsetMinutes = request.offsetMinutes), request)
            assertFalse(state.book!!.sharing)
        }
    }

    @Test fun disconnectClosesThePickerButLeavesTheOwnersCalendarAvailable() {
        var online by mutableStateOf(true)
        page {
            MyScreen(owner, MyState(book = CycleBook(days = listOf(day)), loading = false,
                today = today, cardOnline = online), {}, null) { fail("No send") }
        }
        node("cycle.today.menu").performClick()
        node("cycle.card.today").performClick()
        node("cycle.card.field.pain").assertExists()
        ui.runOnIdle { online = false }
        node("cycle.card.sheet").assertDoesNotExist()
        node("cycle.today.menu").performClick()
        node("cycle.card.today").assertIsNotEnabled()
        node("cycle.log.today").assertIsEnabled()
    }

    @Test fun calendarDraftExpandsForTextAndKeepsOriginalDraftWhenCanceled() {
        val actions = mutableListOf<ChatIntent>()
        page {
            ChatScreen(ChatState(online = true, pendingCycle = pending, cycleReady = true),
                draft = "未发送的文字") { actions.add(it) }
        }
        node("chat.expand").performClick()
        node("fullscreen.cycle").assertExists()
        node("fullscreen.send").assertIsEnabled()
        node("fullscreen.cycle.cancel").performClick()
        ui.runOnIdle {
            assertTrue(ChatIntent.ClearCycle in actions)
            assertFalse(actions.any { it == ChatIntent.ClearDraft || it is ChatIntent.Send || it is ChatIntent.SendCycle })
        }
    }

    @Test fun partnerOnlySeesCurrentGrantAndLosesPickerOnRevoke() {
        var partner by mutableStateOf<PartnerCycle?>(PartnerCycle(true,
            fields = listOf(CycleField.Note, CycleField.Pain), days = listOf(day)))
        page {
            MyScreen(owner.copy(gender = "male"), MyState(partner = partner, loading = false, today = today, cardOnline = true),
                {}, null) { fail("No action expected") }
        }
        node("cycle.partner.day.menu").performScrollTo().performClick()
        node("cycle.card.partner.day").performClick()
        node("cycle.card.field.pain").assertExists()
        node("cycle.card.field.note").assertDoesNotExist()
        node("cycle.card.field.average_cycle").assertDoesNotExist()
        ui.runOnIdle { partner = null }
        node("cycle.card.sheet").assertDoesNotExist()
        node("cycle.card.partner.day").assertDoesNotExist()
    }

    @Test fun noteOnlyDateAndUnpairedUsersCannotCreateCard() {
        var paired by mutableStateOf(true)
        page {
            CompositionLocalProvider(LocalMember provides if (paired) member else Membership("owner")) {
                MyScreen(owner, MyState(book = CycleBook(days = listOf(day.copy(pain = null))),
                    loading = false, today = today, cardOnline = true), {}, null) { fail("No action expected") }
            }
        }
        node("cycle.today.menu").performClick()
        node("cycle.card.today").assertIsNotEnabled()
        ui.runOnIdle { paired = false }
        node("cycle.today.menu").performClick()
        node("cycle.card.today").assertDoesNotExist()
    }

    @Test fun onlyExplicitSendCanSendCardAndOfflineHidesDraft() {
        val actions = mutableListOf<ChatIntent>()
        var online by mutableStateOf(true)
        page {
            ChatScreen(ChatState(online = online, pendingCycle = pending, cycleReady = true)) { actions.add(it) }
        }
        node("composer.cycle.pain").assertIsDisplayed()
        ui.runOnIdle { assertTrue(actions.none { it is ChatIntent.SendCycle }) }
        node("chat.send").assertIsEnabled().performClick()
        ui.runOnIdle {
            assertEquals(1, actions.count { it is ChatIntent.SendCycle })
            assertTrue(actions.none { it is ChatIntent.Send })
            online = false
        }
        node("composer.cycle.pain").assertDoesNotExist()
        node("chat.send").assertIsNotEnabled()
        node("composer.cycle.cancel").performClick()
        ui.runOnIdle { assertTrue(ChatIntent.ClearCycle in actions) }
    }

    @Test fun visibleBubbleExpandsAndLosesDetailsWhenAccessChanges() {
        val msg = Message(id = "m", clientMsgId = "c", seq = 1, senderId = "other", coupleId = "pair",
            msgType = "quote", contentMd = "[日历卡片]", cycleCard = 1, createdAt = now())
        val items = buildChatItems(listOf(msg), emptyList(), "owner")
        val actions = mutableListOf<ChatIntent>()
        var cards by mutableStateOf(mapOf("m" to card.copy(snapshot = false)))
        page { ChatScreen(ChatState(online = true, items = items, cycleCards = cards)) { actions.add(it) } }
        node("msg.cycle.m").assertIsDisplayed().performClick()
        node("chat.cycle.detail.pain").assertIsDisplayed()
        ui.runOnIdle {
            assertTrue(actions.any { it is ChatIntent.VisibleCycles && it.ids == listOf("m") })
            cards = emptyMap()
        }
        node("chat.cycle.detail").assertDoesNotExist()
        ui.onNodeWithText("内容已不可查看").assertIsDisplayed()
    }
}
