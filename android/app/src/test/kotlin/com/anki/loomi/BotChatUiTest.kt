package com.anki.loomi

import android.app.Application
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.performSemanticsAction
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import androidx.compose.ui.test.performTextInput
import com.anki.loomi.chat.buildChatItems
import com.anki.loomi.anniversary.CalendarIntent
import com.anki.loomi.anniversary.CalendarState
import com.anki.loomi.anniversary.LifeCommandSheet
import com.anki.loomi.anniversary.LifeAction
import com.anki.loomi.anniversary.LifeHomeState
import com.anki.loomi.anniversary.TodoState
import com.anki.loomi.anniversary.TodoIntent
import com.anki.loomi.chat.BotEvent
import com.anki.loomi.chat.BotUi
import com.anki.loomi.chat.BotPage
import com.anki.loomi.chat.ChatScreen
import com.anki.loomi.chat.Intent
import com.anki.loomi.chat.State
import com.anki.loomi.designsystem.FluentGlassTheme
import com.anki.loomi.designsystem.LocalMember
import com.anki.loomi.model.*
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** 验证真实聊天输入区的补全和写入卡片，不依赖网络、不调用真实账号。 */
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w390dp-h844dp")
class BotChatUiTest {
    @get:Rule val ui = createComposeRule()
    private val member = Membership("me", Couple("pair", status = "active", partnerId = "other"))

    @Test fun commandCompletionMovesCursorAfterTheInsertedPrefix() {
        val text = mutableStateOf("/")
        ui.setContent {
            FluentGlassTheme {
                CompositionLocalProvider(LocalMember provides member) {
                    ChatScreen(State(), draft = text.value) { event ->
                        if (event is Intent.Bot) (event.event as? BotEvent.Complete)?.let { text.value = it.text }
                        if (event is Intent.Type) text.value = event.text
                    }
                }
            }
        }
        ui.onNodeWithTag("bot.command.Ledger").performClick()
        ui.onNodeWithTag("chat.input").performTextInput("午餐 18")
        ui.runOnIdle { assertEquals("/记账 午餐 18", text.value) }
    }

    @Test fun suggestionsDoNotAutoSendAndOrdinaryTextHidesThePanel() {
        val text = mutableStateOf("/")
        val events = mutableListOf<Intent>()
        ui.setContent {
            FluentGlassTheme {
                CompositionLocalProvider(LocalMember provides member) {
                    ChatScreen(State(), draft = text.value) { events.add(it) }
                }
            }
        }
        ui.onNodeWithTag("bot.command.Ledger").performClick()
        ui.runOnIdle {
            assertTrue(Intent.Bot(BotEvent.Complete("/记账 ")) in events)
            assertTrue(events.none { it is Intent.Send })
            text.value = "@"
        }
        ui.onNodeWithTag("bot.choose.Ji").performScrollTo().performClick()
        ui.runOnIdle {
            assertTrue(Intent.Bot(BotEvent.Complete("@小记 ", BotIdentity.Ji)) in events)
            assertTrue(events.none { it is Intent.Send })
            text.value = "contact@example.org"
        }
        ui.onNodeWithTag("bot.menu").assertDoesNotExist()
    }

    /** 不记命令也能打开和预填，进入菜单不会发送请求。 */
    @Test fun privatePanelOpensFromMore(): Unit {
        val events = mutableListOf<Intent>()
        val state = mutableStateOf(State())
        ui.setContent {
            FluentGlassTheme {
                CompositionLocalProvider(LocalMember provides member) {
                    ChatScreen(state.value) { event ->
                        events.add(event)
                        val open = (event as? Intent.Bot)?.event as? BotEvent.Open
                        if (open != null) state.value = State(bot = BotUi(page = open.page))
                    }
                }
            }
        }
        ui.onNodeWithTag("chat.more").performClick()
        ui.onNodeWithTag("chat.commands").performClick()
        ui.onNodeWithTag("bot.help.Shopping").performScrollTo().performClick()
        ui.runOnIdle {
            assertTrue(Intent.Bot(BotEvent.Complete("/购物 ")) in events)
            assertTrue(events.none { it is Intent.Send })
        }
    }

    /** 日历打开时只预填，不替本人保存。关闭准点提醒不改变活动时间。 */
    @Test fun reminderCanBeDisabledBeforeSaving(): Unit {
        val events = mutableListOf<LifeAction>()
        val plan = Plan("取件","2027-12-21","09:00","10:00","Asia/Taipei")
        ui.setContent {
            FluentGlassTheme {
                CompositionLocalProvider(LocalMember provides member) {
                    LifeCommandSheet(CommandForm.Calendar(plan, true),
                        LifeHomeState(calendar = CalendarState(ready = true)), {}, { events.add(it) })
                }
            }
        }
        ui.onNodeWithText("09:00").assertExists()
        ui.onNodeWithTag("cal.minutes").assertDoesNotExist()
        ui.onNodeWithTag("cal.atStart").performScrollTo().performClick()
        ui.onNodeWithTag("cal.minutes").assertExists()
        ui.runOnIdle { assertTrue(events.isEmpty()) }
        ui.onNodeWithTag("cal.save").performScrollTo().performClick()
        ui.runOnIdle {
            val saved = (events.single() as LifeAction.Calendar).intent as CalendarIntent.Save
            assertEquals(plan, saved.plan)
            assertTrue(!saved.atStart && saved.minutes == 0)
        }
    }

    /** 购物核对表单确认后才派发本人本机保存。 */
    @Test fun shoppingPreviewIsNotAnAssignment(): Unit {
        val events = mutableListOf<LifeAction>()
        ui.setContent {
            FluentGlassTheme {
                CompositionLocalProvider(LocalMember provides member) {
                    LifeCommandSheet(CommandForm.Product("牛奶", "2", "瓶"),
                        LifeHomeState(todos = TodoState(ready = true)), {}, { events.add(it) })
                }
            }
        }
        ui.onNodeWithTag("shop.title").assertExists()
        ui.runOnIdle { assertTrue(events.isEmpty()) }
        ui.onNodeWithTag("shop.save").performScrollTo().performClick()
        ui.runOnIdle {
            val saved = (events.single() as LifeAction.Tasks).intent as TodoIntent.Save
            assertEquals(TodoIntent.Save(null, Todo("牛奶", shopping = Product("购物清单","2","瓶")), 0), saved)
        }
    }

    @Test fun systemDecisionExpandsWithoutOpeningAnotherRound() {
        val snapshot = ChatCard(BotIdentity.Xuan, "decision", "周末计划", "记得带水。", "徒步", listOf("看展", "听歌", "游泳"))
        val row = Message(id = "result", clientMsgId = "result", seq = 3, senderId = "other", msgType = "text",
            botCard = codec.encodeToString(snapshot), createdAt = 1797336000L)
        val items = buildChatItems(listOf(row), emptyList(), "me")
        ui.setContent {
            FluentGlassTheme {
                CompositionLocalProvider(LocalMember provides member) {
                    ChatScreen(State(items = items, pageReady = true)) {}
                }
            }
        }
        ui.onNodeWithText("一起决定 · 双方已确认").assertExists()
        ui.onNodeWithText("已选　徒步").assertExists()
        ui.onNodeWithText("记得带水。").assertExists()
        ui.onNodeWithText("游泳", substring = true).assertDoesNotExist()
        ui.onNodeWithTag("chat.card.result").performClick()
        ui.onNodeWithText("游泳", substring = true).assertExists()
    }

    /** 未指定可写账户或仍有待核对的金额时不能直接确认。 */
    @Test fun incompleteLedgerRequiresEditingBeforeConfirmation() {
        val entry = BotEntry("a", 6800, "expense", "餐饮", "", 1797000000L)
        val draft = BotDraft("d", 1, BotKind.Ledger, listOf(entry))
        val rows = mutableStateOf(listOf(entry.copy(accountId = "")))
        ui.setContent {
            FluentGlassTheme {
                CompositionLocalProvider(LocalMember provides member) {
                    val bot = BotUi(draft = draft.copy(entries = rows.value),
                        accounts = listOf(BotAccount("a", "现金", "personal")))
                    ChatScreen(State(bot = bot)) {}
                }
            }
        }
        ui.onNodeWithTag("bot.confirm").assertIsNotEnabled()
        ui.runOnIdle { rows.value = listOf(entry, entry.copy(amountCents = 0)) }
        ui.onNodeWithTag("bot.confirm").assertIsNotEnabled()
        ui.runOnIdle { rows.value = listOf(entry, entry.copy(amountCents = 3400)) }
        ui.onNodeWithTag("bot.confirm").assertIsEnabled()
    }

    @Test fun disabledDuringWriteAndShowsReceiptAfterConfirmation() {
        val entry = BotEntry("a", 3900, "expense", "餐饮", "晚餐", 1797000000L)
        val draft = BotDraft("d", 1, BotKind.Ledger, listOf(entry))
        val card = BotUi(draft = draft, accounts = listOf(BotAccount("a", "现金", "personal")))
        val state = mutableStateOf(card)
        val actions = mutableListOf<BotEvent>()
        ui.setContent {
            FluentGlassTheme {
                CompositionLocalProvider(LocalMember provides member) {
                    ChatScreen(State(bot = state.value)) { event ->
                        if (event is Intent.Bot) actions.add(event.event)
                    }
                }
            }
        }
        ui.onNodeWithTag("bot.confirm").performClick()
        ui.runOnIdle {
            assertEquals(BotEvent.Write(BotAction.Confirm), actions.single())
            state.value = card.copy(busy = BotAction.Confirm)
        }
        ui.onNodeWithTag("bot.confirm").assertIsNotEnabled()
        ui.onNodeWithTag("bot.draft.menu").performClick()
        ui.onNodeWithTag("bot.cancel").assertIsNotEnabled()
        ui.runOnIdle { state.value = card.copy(success = true) }
        ui.onNodeWithText("记账成功").assertExists()
        ui.onNodeWithText("现金 · 支出 39.00 CNY").assertExists()
        ui.onNodeWithTag("bot.confirm").assertDoesNotExist()
        ui.onNodeWithTag("bot.done").performClick()
        ui.runOnIdle { assertEquals(BotEvent.DismissSuccess, actions.last()) }
    }

    /** 系统相机和相册同属记账指令面板，满四张不能继续添加。 */
    @Test fun receiptCameraAppearsOnlyForLedger(): Unit {
        val count = mutableStateOf(0)
        ui.setContent {
            FluentGlassTheme {
                CompositionLocalProvider(LocalMember provides member) {
                    ChatScreen(State(bot = BotUi(receiptCount = count.value)), draft = "/记账 ") {}
                }
            }
        }
        ui.onNodeWithTag("bot.scan").assertIsEnabled()
        ui.onNodeWithTag("bot.receipt").assertIsEnabled()
        ui.runOnIdle { count.value = 4 }
        ui.onNodeWithTag("bot.scan").assertIsNotEnabled()
        ui.onNodeWithTag("bot.receipt").assertIsNotEnabled()
        ui.onNodeWithTag("bot.receipt.menu").performClick()
        ui.onNodeWithTag("bot.receipt.clear").assertIsEnabled()
    }

    /** 跳过时隐藏输入字段，恢复后仍可编辑，整批跳过时不能提交空账单。 */
    @Test fun skipAndRestoreScannedPayments(): Unit {
        val first = BotEntry("a", 1800, "expense", "餐饮", "午餐", 1797000000L)
        val second = first.copy(note = "晚餐")
        val bot = BotUi(page = BotPage.Edit,
            draft = BotDraft("scan", 1, BotKind.Ledger, listOf(first, second)),
            accounts = listOf(BotAccount("a", "现金", "personal")))
        val edits = mutableListOf<BotDraft>()
        ui.setContent {
            FluentGlassTheme {
                CompositionLocalProvider(LocalMember provides member) {
                    ChatScreen(State(bot = bot)) { action ->
                        if (action is Intent.Bot) (action.event as? BotEvent.Update)?.let { edits.add(it.draft) }
                    }
                }
            }
        }
        fun click(tag: String) {
            ui.onNodeWithTag(tag).performSemanticsAction(SemanticsActions.OnClick)
        }
        click("bot.skip.0")
        ui.onNodeWithTag("bot.amount.0").assertDoesNotExist()
        click("bot.skip.1")
        ui.onNodeWithTag("bot.update").assertIsNotEnabled()
        click("bot.skip.0")
        ui.onNodeWithTag("bot.amount.0").assertExists()
        click("bot.update")
        ui.runOnIdle { assertEquals(listOf(first), edits.single().entries) }
    }

    /** 本机收起、恢复仅隐藏草稿，不触发旧服务确认或取消。 */
    @Test fun legacyDraftCanYieldTheCommandPanel(): Unit {
        val seed = BotDraft("id", 1, BotKind.Decision, title = "晚饭", options = listOf("米饭", "面条"))
        val state = mutableStateOf(BotUi(draft = seed, unsupported = true))
        val text = mutableStateOf("")
        val events = mutableListOf<BotEvent>()
        ui.setContent {
            FluentGlassTheme {
                CompositionLocalProvider(LocalMember provides member) {
                    ChatScreen(State(bot = state.value), draft = text.value) { event ->
                        if (event is Intent.Bot) {
                            events.add(event.event)
                            if (event.event == BotEvent.FoldDraft) state.value = state.value.copy(folded = !state.value.folded)
                        }
                    }
                }
            }
        }
        ui.onNodeWithTag("bot.draft.menu").performClick()
        ui.onNodeWithTag("bot.fold").performClick()
        ui.runOnIdle { text.value = "/" }
        ui.onNodeWithTag("bot.command.Shopping").performScrollTo().assertExists()
        ui.runOnIdle { text.value = "" }
        ui.onNodeWithTag("bot.unfold").performClick()
        ui.onNodeWithTag("bot.draft").assertExists()
        ui.runOnIdle { assertEquals(listOf(BotEvent.FoldDraft, BotEvent.FoldDraft), events) }
    }
}
