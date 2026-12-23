package com.anki.loomi

import android.app.Application
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.mutableStateOf
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.room.Room
import com.anki.loomi.chat.*
import com.anki.loomi.anniversary.CalendarState
import com.anki.loomi.anniversary.LifeHomeState
import com.anki.loomi.anniversary.LifeHomeScreen
import com.anki.loomi.anniversary.TodoState
import com.anki.loomi.database.LoomiDatabase
import com.anki.loomi.database.Snapshot
import com.anki.loomi.designsystem.FluentGlassTheme
import com.anki.loomi.designsystem.LocalMember
import com.anki.loomi.model.*
import com.anki.loomi.sync.*
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import org.robolectric.annotation.SQLiteMode

/** 实际消息气泡与 Room 撤回事务。 */
@SQLiteMode(SQLiteMode.Mode.NATIVE)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w390dp-h844dp")
class ChatCreationTest {
    @get:Rule val ui = createComposeRule()
    private val member = Membership("me", Couple("pair", status = "active", partnerId = "other"))
    private val row = Message("m", "pair", "other", "client", 1, "text", "牛奶")

    @Test fun recallRemovesReferenceOnlyInItsPartition(): Unit = runTest {
        val db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), LoomiDatabase::class.java).build()
        try {
            val dao = db.timeline()
            for (key in listOf(member.key, "other/pair")) {
                dao.receive(key, listOf(row))
                dao.index(Snapshot(key, "chat-create/m", "1"))
                dao.index(Snapshot(key, "todos", "confirmed"))
            }
            dao.markRecalled(member.key, "m", 3)
            assertNull(dao.metadata(member.key, "chat-create/m"))
            assertEquals("confirmed", dao.metadata(member.key, "todos"))
            assertEquals("1", dao.metadata("other/pair", "chat-create/m"))
        } finally { db.close() }
    }

    @Test fun longPressOffersCreation(): Unit {
        val state = State(items = buildChatItems(listOf(row), emptyList(), member.uid))
        val events = mutableListOf<Intent>()
        ui.setContent {
            FluentGlassTheme {
                CompositionLocalProvider(LocalMember provides member) {
                    ChatScreen(state) { events.add(it) }
                }
            }
        }
        ui.onNodeWithTag("message.m", useUnmergedTree = true).performSemanticsAction(SemanticsActions.OnLongClick)
        ui.onNodeWithTag("chat.create.m").performSemanticsAction(SemanticsActions.OnClick)
        ui.runOnIdle { assertTrue(Intent.Create(CreationAction.Open(ChatSource("m", 1))) in events) }
    }

    /** 选择草稿、确认及取消都不发送聊天消息，已关联时直达真实目标。 */
    @Test fun previewThenCancelOrOpenLinkedTask(): Unit {
        val account = Account("bank", "pair", "me", "personal", "银行卡", currency = "CNY")
        val book = CreationBook("牛奶", 1, listOf(account), emptyList(), emptyMap())
        val form = CreationForm(title = "牛奶", account = account, zone = "Asia/Taipei", time = "2027-01-01 09:00:00")
        val state = mutableStateOf(CreationView(ChatSource("m", 1), book, form))
        val actions = mutableListOf<CreationAction>()
        var opened: ChatLifeTarget? = null
        ui.setContent {
            FluentGlassTheme {
                CompositionLocalProvider(LocalMember provides member) {
                    ChatScreen(State(creation = state.value), openLife = { opened = it }) { event ->
                        if (event is Intent.Create) {
                            actions.add(event.action)
                            val edit = event.action as? CreationAction.Edit
                            if (edit != null) state.value = state.value.copy(form = edit.form)
                        }
                    }
                }
            }
        }
        ui.onNodeWithTag("create.Bill").performClick()
        ui.onNodeWithTag("create.amount").performScrollTo().performTextReplacement("2.555")
        ui.onNodeWithTag("create.save").assertIsNotEnabled()
        ui.onNodeWithTag("create.amount").performTextReplacement("2.55")
        ui.onNodeWithTag("create.save").assertIsEnabled()
        ui.onNodeWithText("银行卡（个人账） · 支出 ¥2.55 · 同步后双方可见").assertExists()
        ui.onNodeWithTag("sheet.close").performScrollTo().performClick()
        val task = CreationTarget.Task(TodoItem("task", "me", 0, Todo("确认过的标题")))
        ui.runOnIdle {
            assertTrue(actions.none { it is CreationAction.Apply })
            assertEquals(CreationAction.Close, actions.last())
            state.value = state.value.copy(form = form, book = book.copy(targets = listOf(task),
                links = mapOf(CreationKind.Task to "task")))
        }
        ui.onNodeWithTag("create.detail").assertTextContains("确认过的标题", substring = true)
        ui.onNodeWithTag("create.save").assertDoesNotExist()
        ui.onNodeWithTag("create.life").performScrollTo().performClick()
        ui.runOnIdle { assertEquals(ChatLifeTarget(member.key, CreationKind.Task, "task"), opened) }
        ui.onNodeWithTag("create.menu").performScrollTo().performClick()
        ui.onNodeWithTag("create.unlink").performClick()
        ui.runOnIdle { assertEquals(CreationAction.Apply(CreationChange.Unlink(task)), actions.last()) }
    }

    /** 同名项目必须按编号找回，目标消失或切号时不能误跳到其他条目。 */
    @Test fun opensOriginalLifePanelsByIdOnly(): Unit {
        val wrong = TodoItem("wrong", "me", 0, Todo("牛奶", listOf(TodoStep("无关内容"))))
        val exact = TodoItem("right", "me", 0, Todo("牛奶", listOf(TodoStep("保留子项"))))
        val shop = TodoItem("shop", "me", 0, Todo("牛奶", shopping = Product("超市", "2", "瓶")))
        val plan = Plan("牛奶", "2027-01-01", "09:00", "10:00", "Asia/Taipei")
        val calendar = PersonalPlan(CalendarItem("event", "me", 0, PlanStatus.Private, plan), 10)
        val state = mutableStateOf(LifeHomeState(todos = TodoState(ready = true, rows = listOf(wrong, exact, shop)),
            calendar = CalendarState(ready = true, all = listOf(calendar))))
        val active = mutableStateOf(member)
        val target = mutableStateOf(ChatLifeTarget(member.key, CreationKind.Task, "right"))
        ui.setContent {
            FluentGlassTheme {
                CompositionLocalProvider(LocalMember provides active.value) {
                    LifeHomeScreen(state.value, {}, {}, {}, {}, checkout = { _, _ -> }, linked = target.value)
                }
            }
        }
        ui.onNodeWithTag("todo.detail.menu").performClick()
        ui.onNodeWithTag("todo.edit").assertExists()
        ui.onNodeWithText("保留子项", substring = true).assertExists()
        ui.onNodeWithText("无关内容", substring = true).assertDoesNotExist()
        ui.runOnIdle { state.value = state.value.copy(todos = state.value.todos.copy(rows = listOf(wrong, shop))) }
        ui.onNodeWithTag("life.link.missing").assertExists()
        ui.onNodeWithTag("todo.edit").assertDoesNotExist()
        ui.runOnIdle { target.value = ChatLifeTarget(member.key, CreationKind.Shop, "shop") }
        ui.onNodeWithTag("shop.pick.shop").assertExists()
        ui.runOnIdle { target.value = ChatLifeTarget(member.key, CreationKind.Event, "event") }
        ui.onNodeWithTag("cal.detail.menu").performClick()
        ui.onNodeWithTag("cal.edit").assertExists()
        ui.onNodeWithText("本机提前 10 分钟提醒").assertExists()
        ui.runOnIdle { active.value = member.copy(pair = member.pair.copy(id = "new")) }
        ui.onNodeWithTag("cal.edit").assertDoesNotExist()
        ui.onNodeWithText("本机提前 10 分钟提醒").assertDoesNotExist()
    }
}
