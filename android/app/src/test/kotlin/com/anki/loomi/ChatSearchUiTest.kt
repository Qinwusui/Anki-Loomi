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
import com.anki.loomi.designsystem.LocalLock
import com.anki.loomi.designsystem.LocalUnlock
import com.anki.loomi.model.LockArea
import com.anki.loomi.model.LockOptions
import com.anki.loomi.model.LockSession
import com.anki.loomi.model.Couple
import com.anki.loomi.model.Membership
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** 使用实际聊天页验证组合输入、继续修改、结果点击和关闭。 */
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w390dp-h844dp")
class ChatSearchUiTest {
    @get:Rule val ui = createComposeRule()

    @Test fun menuFiltersResultAndClose(): Unit {
        val member = Membership("me", Couple("pair", status = "active", partnerId = "other"))
        val state = mutableStateOf(State())
        val events = mutableListOf<Intent>()
        ui.setContent {
            FluentGlassTheme {
                CompositionLocalProvider(LocalMember provides member) {
                    ChatScreen(state.value, draft = "draft") { event ->
                        events.add(event)
                        val old = state.value
                        if (event is Intent.Search) state.value = old.copy(searching = event.open,
                            search = SearchView(old.search.filters.copy(keyword = event.query)))
                        if (event is Intent.FilterSearch) state.value = old.copy(search = SearchView(event.filters))
                    }
                }
            }
        }
        ui.onNodeWithTag("chat.more").performClick()
        ui.onNodeWithTag("chat.search.open").performSemanticsAction(SemanticsActions.OnClick)
        ui.onNodeWithTag("chat.searchInput").performTextReplacement("tea")
        ui.onNodeWithTag("chat.search.sender.Partner").performClick()
        ui.onNodeWithTag("chat.search.type.Card").performScrollTo().performClick()
        ui.onNodeWithTag("chat.search.more").performScrollTo().performClick()
        ui.onNodeWithTag("chat.search.from").performScrollTo().performTextReplacement("2024-05-12")
        ui.onNodeWithTag("chat.search.amount").performScrollTo().performTextReplacement("12.34")
        ui.onNodeWithTag("chat.search.currency").performScrollTo().performTextReplacement("USD")
        ui.runOnIdle {
            val current = state.value.search
            assertEquals(SearchFilters("tea", SearchSender.Partner, SearchType.Card, "2024-05-12",
                amount = "12.34", currency = "USD"), current.filters)
            state.value = state.value.copy(search = current.copy(page = SearchPage(listOf(SearchHit("m1", 1, "对方", "tea")))))
        }
        ui.onNodeWithTag("chat.search.hit.m1").performScrollTo().performClick()
        ui.onNodeWithTag("chat.search.menu").performScrollTo().performClick()
        ui.onNodeWithTag("chat.search.reset").performClick()
        ui.onNodeWithTag("sheet.close").performScrollTo().performClick()
        ui.runOnIdle {
            assertTrue(events.contains(Intent.SearchResult("m1")))
            assertTrue(events.contains(Intent.FilterSearch(SearchFilters())))
            assertTrue(events.contains(Intent.Search(false)))
            assertTrue(events.none { it is Intent.Send || it is Intent.Viewed })
        }
    }

    /** 授权入口不会随是否命中而出现或消失。失权同帧隐藏旧页及其页码。 */
    @Test fun searchOffersUnlockWithoutRevealingOldHitsOrMorePages() {
        val member = Membership("me", Couple("pair", status = "active", partnerId = "other"))
        val lock = mutableStateOf(LockSession(LockOptions(ledger = true)))
        val page = SearchPage(listOf(SearchHit("tx", 14, "金额", "备注", LockArea.Ledger)), 1)
        val search = mutableStateOf(SearchView(access = SearchAccess(ledger = false)))
        ui.setContent {
            FluentGlassTheme {
                CompositionLocalProvider(LocalMember provides member, LocalLock provides lock.value, LocalUnlock provides {
                    lock.value = lock.value.grant(it, lock.value.epoch)
                }) {
                    ChatScreen(State(searching = true, search = search.value)) {}
                }
            }
        }
        ui.onNodeWithTag("lock.unlock.Ledger").performScrollTo().performClick()
        ui.runOnIdle { search.value = SearchView(page = page) }
        ui.onNodeWithTag("chat.search.hit.tx").performScrollTo().assertIsDisplayed()
        ui.runOnIdle { lock.value = lock.value.invalidate() }
        ui.onNodeWithTag("chat.search.hit.tx").assertDoesNotExist()
        ui.onNodeWithTag("chat.search.older").assertDoesNotExist()
        ui.onNodeWithTag("lock.unlock.Ledger").assertExists()
    }
}
