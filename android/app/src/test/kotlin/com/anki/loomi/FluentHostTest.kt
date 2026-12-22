package com.anki.loomi

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.autofill.AutofillManager
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asAndroidBitmap
import androidx.compose.ui.platform.LocalAutofillManager
import androidx.compose.ui.platform.LocalTextToolbar
import androidx.compose.ui.platform.TextToolbar
import androidx.compose.ui.semantics.SemanticsActions
import androidx.compose.ui.semantics.SemanticsProperties
import androidx.compose.ui.unit.dp
import androidx.compose.ui.input.key.Key
import androidx.compose.ui.unit.Density
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.test.*
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.test.junit4.v2.createComposeRule
import android.app.Application
import android.content.Intent as ActivityIntent
import org.robolectric.annotation.GraphicsMode
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import androidx.compose.ui.platform.LocalInspectionMode
import com.anki.loomi.anniversary.AnniversaryScreen
import com.anki.loomi.anniversary.DateCard
import com.anki.loomi.anniversary.Intent as DateIntent
import com.anki.loomi.anniversary.LifeHomeScreen
import com.anki.loomi.anniversary.LifeHomeState
import com.anki.loomi.anniversary.LineIntent
import com.anki.loomi.anniversary.LineState
import com.anki.loomi.anniversary.QuizIntent
import com.anki.loomi.anniversary.QuizState
import com.anki.loomi.anniversary.CalendarState
import com.anki.loomi.anniversary.CalendarIntent
import com.anki.loomi.network.DriveService
import com.anki.loomi.anniversary.FavoriteState
import com.anki.loomi.anniversary.FavoriteIntent
import com.anki.loomi.anniversary.FavoritePhoto
import com.anki.loomi.anniversary.TravelState
import com.anki.loomi.anniversary.TravelIntent
import com.anki.loomi.anniversary.HabitState
import com.anki.loomi.anniversary.HabitIntent
import com.anki.loomi.anniversary.ChoreState
import com.anki.loomi.anniversary.ChoreIntent
import com.anki.loomi.anniversary.TodoIntent
import com.anki.loomi.anniversary.TodoState
import java.time.LocalDate
import java.time.Instant
import java.time.ZoneOffset
import com.anki.loomi.anniversary.LifeAction
import com.anki.loomi.anniversary.LifePreferences
import com.anki.loomi.sync.*
import com.anki.loomi.sync.dateIntent
import org.robolectric.RuntimeEnvironment
import com.anki.loomi.anniversary.State as Dates
import com.anki.loomi.auth.AuthScreen
import com.anki.loomi.auth.State as Auth
import com.anki.loomi.auth.Intent as AuthIntent
import com.anki.loomi.chat.ChatScreen
import com.anki.loomi.chat.buildChatItems
import com.anki.loomi.chat.ReceiptDetail
import com.anki.loomi.chat.State as Chat
import com.anki.loomi.chat.Intent as ChatIntent
import com.anki.loomi.designsystem.*
import com.anki.loomi.finance.FinanceScreen
import com.anki.loomi.finance.State as Finance
import com.anki.loomi.finance.Intent as FinanceIntent
import com.anki.loomi.home.HomeScreen
import com.anki.loomi.home.Intent as HomeIntent
import com.anki.loomi.home.State as Home
import com.anki.loomi.model.*
import com.anki.loomi.webrtc.Call
import com.anki.loomi.webrtc.Phase
import com.anki.loomi.plaza.PlazaScreen
import com.anki.loomi.plaza.PlazaTab
import java.io.File
import com.anki.loomi.plaza.State as Plaza
import com.anki.loomi.plaza.Intent as PlazaIntent
import com.anki.loomi.plaza.Thread as PostThread
import com.anki.loomi.settings.SettingsScreen
import com.anki.loomi.settings.Intent as SettingsIntent
import com.anki.loomi.settings.MyScreen
import com.anki.loomi.settings.MyState
import com.anki.loomi.settings.State as Settings
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito

/** 只驱动展示层，不需要真实配对、摄像头权限或网络会话。 */
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w390dp-h844dp")
class FluentHostTest {
    /** 重试另一项时，当前冲突编辑器必须保留本人尚未提交的新输入。 */
    @Test fun retryOtherRowKeepsConflictTyping(): Unit {
        val base = TodoItem("a", "other", 1, Todo("原始"))
        val change = taskEdit(base, Todo("我的修改"), base.task.title.changesTo("我的修改"), null)
        val edit = LifeEdit(change, 0, state = EditState.Conflict)
        val latest = base.copy(revision = 2, task = Todo("更新"))
        val other = edit.copy(token = "other", state = EditState.Failed)
        var view by mutableStateOf(LifeHomeState(preferences = LifePreferences(), edits = listOf(edit, other),
            editsOwner = member.key, todos = TodoState(ready = true, online = true, rows = listOf(latest))))
        paired { LifeHomeScreen(view, { view = view.copy(resolving = setOf(other.token)) }, {}, {}, {}) }
        node("life.pending").performClick()
        node("edit.review.${edit.token}").performScrollTo().performClick()
        node("todo.title").performScrollTo().performTextReplacement("再编辑")
        node("edit.retry.other").performScrollTo().performClick()
        node("todo.title").assertTextContains("再编辑")
        node("edit.retry.other").assertIsNotEnabled()
    }
    /** 旧勾选不能套在移动后的行上，待处理重新点选才生成新版本提交。 */
    @Test fun reselectTaskConflictAgainstCurrentRevision(): Unit {
        val base = TodoItem("a", "other", 1, Todo("原始", listOf(TodoStep("旧内容"))))
        val marked = base.task.copy(steps = listOf(TodoStep("旧内容", true)))
        val edit = LifeEdit(taskEdit(base, marked, null, null), 0, state = EditState.Conflict)
        val latest = base.copy(revision = 2, task = Todo("更新", listOf(TodoStep("新项"), TodoStep("旧内容"))))
        val sent = mutableListOf<LifeAction>()
        val view = LifeHomeState(preferences = LifePreferences(), edits = listOf(edit), editsOwner = member.key,
            todos = TodoState(ready = true, online = true, rows = listOf(latest)))
        paired { LifeHomeScreen(view, { sent.add(it) }, {}, {}, {}) }
        node("life.pending").performClick()
        node("edit.review.${edit.token}").performScrollTo().performClick()
        node("edit.step.${edit.token}.1").performScrollTo().performClick()
        ui.runOnIdle {
            val action = (sent.single() as LifeAction.Tasks).intent as TodoIntent.Queue
            assertEquals(edit.token, action.replacing)
            val next = (action.edit.body as TaskEdit).apply(latest)!!
            assertEquals(listOf(TodoStep("新项"), TodoStep("旧内容", true)), next.steps)
        }
    }
    /** 共享内容隐藏后只允许提交已验证的本人输入。 */
    @Test fun submitWhileDisconnectedKeepsOnlyTaskChange(): Unit {
        val row = TodoItem("a", "other", 1, Todo("原始", listOf(TodoStep("旧内容"))))
        val sent = mutableListOf<LifeAction>()
        var tasks by mutableStateOf(TodoState(ready = true, online = true, rows = listOf(row)))
        paired { LifeHomeScreen(LifeHomeState(preferences = LifePreferences(listOf("Todo")), todos = tasks),
            { sent.add(it) }, {}, {}, {}) }
        node("life.quick.Todo").performClick()
        node("todo.open.a").performClick()
        menu("todo.detail.menu", "todo.edit").performClick()
        node("todo.title").performTextReplacement("我的输入")
        ui.runOnIdle { tasks = TodoState(ready = true) }
        node("todo.title").assertDoesNotExist()
        node("todo.steps").assertDoesNotExist()
        node("todo.queue").performClick()
        ui.runOnIdle {
            val item = ((sent.single() as LifeAction.Tasks).intent as TodoIntent.Queue).edit
            assertEquals(row.task.copy(title = "我的输入"), (item.body as TaskEdit).apply(row))
        }
    }

    /** 待处理只重试明确选择的过期修改。 */
    @Test fun reviewExpiredEventFromLife(): Unit {
        val sent = mutableListOf<LifeAction>()
        val before = CalendarItem("event", "me", 1, PlanStatus.Private, Plan("原日程", "2026-12-18", "10:00", "11:00", "UTC"))
        val edit = LifeEdit(EventEdit(before, before.plan.copy(title = "修改")), 0, state = EditState.Expired)
        val state = LifeHomeState(preferences = LifePreferences(), edits = listOf(edit), editsOwner = member.key,
            calendar = CalendarState(ready = true, online = true, all = listOf(PersonalPlan(before))))
        paired { LifeHomeScreen(state, { sent.add(it) }, {}, {}, {}) }
        node("life.pending").performClick()
        node("edit.retry.${edit.token}").performScrollTo().performClick()
        ui.runOnIdle { assertEquals(LifeAction.Resolve(edit, EditChoice.Retry), sent.single()) }
    }
    /** 手填地点期间到达的第一个定位不能清空输入，采用该点后撤回来源须丢弃坐标。 */
    @Test fun meetingManualDraftSurvivesFirstFixAndDropsLostSource() {
        val fix = Presence(userId = "mine", coupleId = "ab", locationMode = "precise", locationRevision = 5,
            sampledAt = now(), latitude = 30.0, longitude = 110.0, locationAccuracy = 10.0)
        var point by mutableStateOf<Presence?>(null)
        paired {
            CompositionLocalProvider(LocalInspectionMode provides true) {
                HomeScreen(Home(meeting = MeetingState("ab", "mine", "v"), memberKey = "mine/ab",
                    locationShared = true, finePermission = true, sharing = SharingMode.Precise,
                    revision = 5, myPresence = point), onOpenChat = {}) {}
            }
        }
        node("meeting.open").performScrollTo().performClick()
        node("meeting.edit").performScrollTo().performClick()
        node("meeting.name").performScrollTo().performTextInput("车站")
        node("meeting.manual").performScrollTo().performClick()
        node("meeting.latitude").performScrollTo().performTextInput("31")
        node("meeting.longitude").performScrollTo().performTextInput("121")
        node("meeting.propose").assertIsEnabled()
        ui.runOnIdle { point = fix }
        node("meeting.name").assertTextContains("车站")
        node("meeting.latitude").assertTextContains("31")
        node("meeting.longitude").assertTextContains("121")
        node("meeting.propose").assertIsEnabled()
        node("meeting.fill").performScrollTo().performClick()
        node("meeting.latitude").assertTextContains("30.0")
        ui.runOnIdle { point = null }
        node("meeting.propose").assertIsNotEnabled()
        ui.runOnIdle { point = fix }
        node("meeting.propose").assertIsNotEnabled()
    }

    /** 归档不可撤销，进入确认状态后才显示未补传笔画清理及导出提示。 */
    @Test fun unbindExplainsBoardDraftLossAndCanBeCancelled() {
        var confirm by mutableStateOf(false)
        paired {
            SettingsScreen(Settings(confirm = confirm), {}) {
                if (it == SettingsIntent.Unbind) confirm = true
                if (it == SettingsIntent.Dismiss) confirm = false
            }
        }
        node("settings.list").performScrollToNode(hasTestTag("unbind"))
        node("unbind.board").assertDoesNotExist()
        node("unbind").performScrollTo().performClick()
        node("unbind.board").performScrollTo().assertIsDisplayed()
        // 提示展开后按钮行落到首屏以下，须滚动外层列表而非按钮行的横向容器。
        node("settings.list").performTouchInput { swipeUp() }
        node("dismiss").assertIsDisplayed().performClick()
        ui.runOnIdle { assertFalse(confirm) }
        node("unbind.board").assertDoesNotExist()
    }

    /** 设置页使用下拉组件的无障碍刷新动作，进行中禁止重复提交。 */
    @Test fun settingsRefreshDispatchesReloadAndHidesActionWhileBusy() {
        var refreshing by mutableStateOf(false)
        val events = mutableListOf<SettingsIntent>()
        paired { SettingsScreen(Settings(refreshing = refreshing), {}, events::add) }
        val refresh = node("settings.refresh")
        val action = refresh.fetchSemanticsNode().config[SemanticsActions.CustomActions].single()
        ui.runOnIdle {
            assertTrue(action.action())
            assertEquals(listOf(SettingsIntent.Reload), events)
            refreshing = true
        }
        assertFalse(refresh.fetchSemanticsNode().config.contains(SemanticsActions.CustomActions))
        node("devices.reload").assertDoesNotExist()
    }

    /** 主动关闭、降级、手动重试均须确认清除，取消不触发授权或请求。 */
    @Test fun trendSharingChangesRequireConfirmation() {
        val sent = mutableListOf<SharingMode>()
        var privacy by mutableStateOf(Privacy(sharing = SharingMode.Precise))
        paired {
            SettingsScreen(Settings(privacy = privacy), {}) {
                if (it is SettingsIntent.LocationMode) sent.add(it.mode)
            }
        }
        node("settings.list").performScrollToNode(hasTestTag("privacy"))
        for (tag in listOf("location.city", "location.off")) {
            node(tag).performScrollTo().performClick()
            node("location.keep").performClick()
            ui.runOnIdle { assertTrue(sent.isEmpty()) }
        }
        node("location.off").performClick()
        node("location.erase").performClick()
        ui.runOnIdle {
            assertEquals(listOf(SharingMode.Off), sent)
            privacy = Privacy(pendingRevoke = true)
        }
        node("location.retry").performScrollTo().performClick()
        node("location.keep").performClick()
        ui.runOnIdle { assertEquals(1, sent.size) }
    }
    /** 预填后撤销精确权限，不能继续提交上一授权下的坐标。 */
    @Test fun meetingDraftDropsPreviousFixWhenPermissionIsRevoked() {
        val point = Presence(userId = "mine", coupleId = "ab", locationMode = "precise", locationRevision = 5,
            sampledAt = now(), latitude = 30.0, longitude = 110.0, locationAccuracy = 10.0)
        var fine by mutableStateOf(true)
        paired {
            CompositionLocalProvider(LocalInspectionMode provides true) {
                HomeScreen(Home(meeting = MeetingState("ab", "mine", "v"), memberKey = "mine/ab",
                    locationShared = true, finePermission = fine, sharing = SharingMode.Precise,
                    revision = 5, myPresence = point), onOpenChat = {}) {}
            }
        }
        node("meeting.open").performScrollTo().performClick()
        node("meeting.edit").performScrollTo().performClick()
        node("meeting.fill").performScrollTo().performClick()
        node("meeting.name").performScrollTo().performTextInput("车站")
        node("meeting.propose").assertIsEnabled()
        ui.runOnIdle { fine = false }
        node("meeting.fill").assertDoesNotExist()
        node("meeting.propose").assertIsNotEnabled()
    }

    /** 地点确认不能隐式打开趋势，关闭由单独的本人指令完成。 */
    @Test fun meetingConsentCommandsAreIndependent() {
        val pending = MeetingState("ab", "mine", "v1", MeetingPlace("站台", 31.1, 121.0, 100))
        var shared by mutableStateOf(pending)
        val commands = mutableListOf<MeetingRequest>()
        paired {
            HomeScreen(Home(meeting = shared, memberKey = "mine/ab", finePermission = true,
                sharing = SharingMode.Precise, locationShared = true), onOpenChat = {}) {
                if (it is HomeIntent.MeetingChange) it.request?.let(commands::add)
            }
        }
        node("meeting.open").performScrollTo().performClick()
        node("meeting.confirm").performClick()
        ui.runOnIdle {
            assertEquals(listOf(pending.command(MeetingAction.Confirm)), commands)
            shared = pending.copy(version = "v2", confirmed = true)
        }
        node("meeting.enable").performScrollTo().performClick()
        ui.runOnIdle {
            assertEquals(shared.command(MeetingAction.Enable), commands.last())
            shared = shared.copy(version = "v3", trendMine = true, trendPeer = true, trend = true, round = "r1")
        }
        node("meeting.disable").performScrollTo().performClick()
        ui.runOnIdle { assertEquals(2, commands.size) }
        node("meeting.keep").performScrollTo().performClick()
        ui.runOnIdle { assertEquals(2, commands.size) }
        node("meeting.disable").performScrollTo().performClick()
        node("meeting.erase").performScrollTo().performClick()
        ui.runOnIdle {
            assertEquals(shared.command(MeetingAction.Disable), commands.last())
            assertEquals(3, commands.size)
        }
    }

    @get:Rule val ui = createComposeRule()
    private val member = Membership("mine", Couple(status = "active", loveStartDate = "2025-07-05", memoirAvailable = true))
    private fun node(tag: String) = ui.onNodeWithTag(tag)

    /** 菜单项沿用原业务索引，先打开对应的操作菜单。 */
    private fun menu(tag: String, entry: String): SemanticsNodeInteraction {
        val opener = node(tag)
        if (!opener.isDisplayed()) opener.performScrollTo()
        opener.performClick()
        return node(entry)
    }
    private fun paired(content: @Composable () -> Unit) {
        ui.setContent {
            FluentGlassTheme {
                CompositionLocalProvider(LocalMember provides member) { content() }
            }
        }
    }

    @Test fun openingUnreadHistoryDoesNotReadTheTemporaryBottom() {
        val rows = (500L downTo 1).map { Message(id = "p$it", senderId = "partner",
            seq = it, contentMd = "新消息 $it", createdAt = 1_800_000_000) }
        val chat = Chat(items = buildChatItems(rows, emptyList(), "mine", unreadBoundary = 1),
            pageReady = true, unreadCount = 500, firstUnread = 1, initialUnread = 1)
        val seen = mutableListOf<Long>()
        var covered by mutableStateOf(true)
        paired {
            CompositionLocalProvider(LocalChatCovered provides covered) {
                ChatScreen(chat) { if (it is ChatIntent.Viewed) seen.add(it.seq) }
            }
        }
        node("chat.unread.divider").assertIsDisplayed()
        node("message.p1").assertIsDisplayed()
        ui.runOnIdle {
            assertTrue(seen.isEmpty())
            covered = false
        }
        ui.waitForIdle()
        assertTrue("实际曝光 $seen", seen.isNotEmpty() && seen.all { it in 1..30 })
    }

    @Test fun receiptClickDoesNotOpenBubbleMenu() {
        val sent = Message(id = "sent", seq = 12, senderId = "mine", contentMd = "你好",
            createdAt = 1_800_000_000, readAt = 1_800_000_001)
        var chat by mutableStateOf(Chat(items = buildChatItems(listOf(sent), emptyList(), "mine")))
        paired {
            ChatScreen(chat) {
                if (it is ChatIntent.Receipt) chat = chat.copy(receipt =
                    it.item?.let { row -> ReceiptDetail(row.createdAt, true) })
            }
        }
        node("chat.receipt.sent").performClick()
        node("chat.receipt.detail").assertIsDisplayed()
        ui.onNodeWithText("已读时间待同步").assertIsDisplayed()
        node("chat.receipt.close").performClick()
        node("chat.receipt.detail").assertDoesNotExist()
        node("message.sent").performClick()
        node("chat.receipt.detail").assertDoesNotExist()
        node("quote.sent").assertIsDisplayed()
    }

    @Test fun unreadBadgeAndHomeDotShareOneCount() {
        var count by mutableIntStateOf(103)
        paired {
            CompositionLocalProvider(LocalChatUnread provides count) {
                Dashboard { tab, _, _, _, links ->
                    if (tab == Tab.Home) HomeScreen(Home(), onOpenChat = links.openChat) {}
                }
            }
        }
        node("home.chat.unread").assertIsDisplayed()
        ui.onNodeWithText("99+").assertIsDisplayed()
        node("nav.home.unread").assertDoesNotExist()
        node("nav.Plaza").performClick()
        ui.onNodeWithTag("nav.home.unread", useUnmergedTree = true).assertIsDisplayed()
        ui.runOnIdle { count = 0 }
        ui.onNodeWithTag("nav.home.unread", useUnmergedTree = true).assertDoesNotExist()
    }

    @Test fun verificationAndReset() {
        var state by mutableStateOf(Auth())
        ui.setContent {
            FluentGlassTheme {
                AuthScreen(state, {}) { if (it is AuthIntent.Edit) state = it.change(state) }
            }
        }
        node("code").assertDoesNotExist()
        node("auth.Register").performClick().assertIsSelected()
        node("code").performTextInput("1234567")
        ui.runOnIdle { assertEquals("123456", state.code) }
        node("auth.sendCode").assertIsEnabled()
        node("auth.Reset").performClick().assertIsSelected()
        node("nickname").assertDoesNotExist()
        ui.runOnIdle { assertEquals("", state.code) }
    }

    @Composable
    private fun personalPage() {
        MyScreen(User("mine", gender = "male"), MyState(loading = false), LocalOpenSettings.current, null) {}
    }

    /** 冷启动消费提醒一次，旧配对点击不改变当前页，已打开时可重新跳入。 */
    @Test fun anniversaryJumpRespectsOwnerAndReturnsToLife() {
        val app = RuntimeEnvironment.getApplication()
        val intent = dateIntent(ActivityIntent(app, MainActivity::class.java), member.key)
        var target by mutableStateOf(intent.getStringExtra(DATE_TARGET))
        paired {
            Dashboard(dateTarget = target, onDateHandled = { target = null }) { tab, back, _, _, links ->
                when (tab) {
                    Tab.Anniversary -> Action("返回", "dates.return", onClick = back)
                    Tab.Life -> LifeHomeScreen(LifeHomeState(preferences = LifePreferences()), {}, links.openAnniversary, links.openChat, links.openFinance)
                    Tab.Home, Tab.Chat, Tab.Settings, Tab.Me, Tab.Finance, Tab.Plaza -> FluentTopBar(tab.label, "")
                }
            }
        }
        node("dates.return").performClick()
        node("nav.Life").assertIsSelected()
        node("life.today").assertIsDisplayed()
        ui.runOnIdle { assertNull(target); target = "other/pair" }
        node("life.today").assertIsDisplayed()
        ui.runOnIdle { assertNull(target); target = member.key }
        node("dates.return").assertIsDisplayed()
    }

    /** 系统同步必须主动打开说明，返回不会请求权限或修改数据。 */
    @Test fun deviceCalendarOptIn(): Unit {
        val sent = mutableListOf<LifeAction>()
        val state = LifeHomeState(today = LocalDate.of(2026, 12, 18), preferences = LifePreferences(),
            calendar = CalendarState(ready = true))
        paired { LifeHomeScreen(state, { sent.add(it) }, {}, {}, {}) }
        node("life.quick.Calendar").performClick()
        menu("cal.menu", "cal.device").performClick()
        node("device.preview").assertExists()
        node("device.back").performClick()
        node("cal.add").assertExists()
        ui.runOnIdle { assertTrue(sent.isEmpty()) }
    }

    /** 删除必须另点确认，取消和预览不派发写入。 */
    @Test fun deviceCalendarConflictingDeletionRequiresConfirmation(): Unit {
        val sent = mutableListOf<LifeAction>()
        val today = LocalDate.of(2026, 12, 18)
        val slot = DeviceSlot("系统修改", 1797584400000, 1797588000000, "UTC")
        val row = DeviceEvent(2, "test", slot)
        val link = DeviceLink("one", "", 2, "test", slot.copy(title = "曾经"))
        val change = DeviceChange("one", "", "token", null, null, row, link, DeviceDifference.Conflict)
        val state = LifeHomeState(today = today, preferences = LifePreferences(),
            calendar = CalendarState(ready = true, device = listOf(change), deviceUnsupported = 3))
        paired { LifeHomeScreen(state, { sent.add(it) }, {}, {}, {}) }
        node("life.pending").performScrollTo().performClick()
        node("life.device").performScrollTo().performClick()
        node("device.unsupported").performScrollTo().assertTextContains("3", substring = true)
        node("device.toSystem.token").performScrollTo().performClick()
        ui.runOnIdle { assertTrue(sent.isEmpty()) }
        node("device.cancel.token").performScrollTo().performClick()
        node("device.toSystem.token").performScrollTo().performClick()
        node("device.confirm.token").performScrollTo().performClick()
        ui.runOnIdle {
            val event = (sent.single() as LifeAction.Calendar).intent as CalendarIntent.Device
            assertEquals(DeviceChoice(change, DeviceDirection.ToSystem), event.choice)
        }
    }

    /** 旧服务只允许本机购物，跨入口不得把私人草稿作为共享商品认领。 */
    @Test fun shoppingUsesUserSelectionAndRechecksAfterChanges(): Unit {
        val task = Todo("牛奶", shopping = Product("早餐", "2", "瓶"))
        val item = TodoItem("a", member.uid, 0, task)
        var tasks by mutableStateOf(TodoState(ready = true, online = true, rows = listOf(item)))
        val sent = mutableListOf<LifeAction>()
        paired {
            LifeHomeScreen(LifeHomeState(preferences = LifePreferences(listOf("Shopping")), todos = tasks),
                { sent.add(it) }, {}, {}, {}, checkout = { selected, back ->
                    Action("核对", "review.cart", selected == listOf(item), back)
                })
        }
        node("life.quick.Shopping").performClick()
        menu("shop.item.menu.a", "shop.sync.a").assertIsNotEnabled()
        ui.onNode(isPopup()).performKeyInput { pressKey(Key.Back) }
        node("shop.pick.a").performScrollTo().performClick()
        node("shop.checkout").performScrollTo().performClick()
        node("review.cart").assertIsEnabled()
        ui.runOnIdle { tasks = tasks.copy(rows = emptyList()) }
        node("review.cart").assertIsNotEnabled()
        ui.runOnIdle { assertTrue(sent.isEmpty()) }
    }

    /** 只保存手填清单，不提交账单或隐式认领。 */
    @Test fun shoppingFormCreatesLocalItemWithExactPrice(): Unit {
        val sent = mutableListOf<LifeAction>()
        paired {
            LifeHomeScreen(LifeHomeState(preferences = LifePreferences(listOf("Shopping")), todos = TodoState(ready = true)),
                { sent.add(it) }, {}, {}, {}, checkout = { _, _ -> })
        }
        node("life.quick.Shopping").performClick()
        node("shop.add").performClick()
        node("shop.title").performTextReplacement("米")
        node("shop.list").performTextReplacement("早市")
        node("shop.unit").performTextReplacement("斤")
        node("shop.quantity").performTextReplacement("1.25")
        node("shop.estimate").performTextReplacement("5.006")
        node("shop.save").assertIsNotEnabled()
        node("shop.estimate").performTextReplacement("5.06")
        node("shop.save").performScrollTo().performClick()
        ui.runOnIdle {
            val action = (sent.single() as LifeAction.Tasks).intent as TodoIntent.Save
            assertNull(action.before)
            assertEquals(Product("早市", "1.25", "斤", 506), action.task.shopping)
        }
    }

    /** 重编冲突标题须保留已改过的截止、时间、时区、重复、提醒。 */
    @Test fun todoConflictRecheckPreservesDeadlineAndRhythm(): Unit {
        val remote = Todo("新标题", date = "2027-02-01", time = "10:00", zone = "UTC", repeat = Rhythm.Monthly)
        val mine = remote.copy(date = "2027-02-11", time = "18:15", zone = "Asia/Shanghai", repeat = Rhythm.Weekly)
        val row = TodoItem("a", "other", 2, remote)
        var tasks by mutableStateOf(TodoState(ready = true, online = true, rows = listOf(row),
            unresolved = "标题修改需重新核对", conflict = TodoIntent.Save(row, mine, 30)))
        val sent = mutableListOf<LifeAction>()
        paired { LifeHomeScreen(LifeHomeState(preferences = LifePreferences(listOf("Todo")), todos = tasks),
            {
                if (it == LifeAction.Tasks(TodoIntent.Dismiss)) tasks = tasks.copy(conflict = null, unresolved = "")
                else sent.add(it)
            }, {}, {}, {}) }
        node("life.quick.Todo").performClick()
        node("todo.recheck").performScrollTo().performClick()
        node("todo.title").performTextReplacement("重新核对")
        node("todo.date").assertTextContains(mine.date)
        node("todo.time").assertTextContains(mine.time)
        node("todo.zone").assertTextContains(mine.zone)
        node("todo.Weekly").assertIsNotEnabled()
        node("todo.save").performScrollTo().performClick()
        ui.runOnIdle {
            val save = (sent.single() as LifeAction.Tasks).intent as TodoIntent.Save
            assertEquals(mine.copy(title = "重新核对"), save.task)
            assertEquals(30, save.minutes)
        }
    }

    /** 对方插入新项后，只有在最新版本上重新点选的子任务才能提交。 */
    @Test fun todoConflictRequiresExplicitStepChoice(): Unit {
        val task = Todo("行李", listOf(TodoStep("新增"), TodoStep("旧项")))
        val row = TodoItem("a", "other", 2, task)
        val tasks = TodoState(ready = true, online = true, rows = listOf(row), reselect = true,
            conflict = TodoIntent.Save(row, task, 0))
        val sent = mutableListOf<LifeAction>()
        paired { LifeHomeScreen(LifeHomeState(preferences = LifePreferences(listOf("Todo")), todos = tasks),
            { sent.add(it) }, {}, {}, {}) }
        node("life.quick.Todo").performClick()
        node("todo.overwrite").performScrollTo().assertIsNotEnabled()
        node("todo.reselect.1").performScrollTo().performClick()
        node("todo.overwrite").performScrollTo().performClick()
        ui.runOnIdle {
            val save = (sent.single() as LifeAction.Tasks).intent as TodoIntent.Save
            assertEquals(listOf(TodoStep("新增"), TodoStep("旧项", true)), save.task.steps)
            assertEquals(row, save.before)
        }
    }

    /** 系统通知授权框触发暂停和恢复，不应销毁同一登录中的本机新增表单。 */
    @Test fun notificationPermissionPausePreservesPrivateTodoForm(): Unit {
        var tasks by mutableStateOf(TodoState(ready = true, scope = 1))
        val sent = mutableListOf<LifeAction>()
        paired { LifeHomeScreen(LifeHomeState(preferences = LifePreferences(listOf("Todo")), todos = tasks),
            { sent.add(it) }, {}, {}, {}) }
        node("life.quick.Todo").performClick()
        node("todo.add").performClick()
        node("todo.title").performTextInput("我的待办")
        node("todo.due").performScrollTo().performClick()
        node("todo.minutes").performScrollTo().performTextReplacement("15")
        ui.runOnIdle { tasks = TodoState(scope = 2) }
        ui.waitForIdle()
        ui.runOnIdle { tasks = TodoState(ready = true, scope = 3) }
        node("todo.title").assertTextContains("我的待办")
        node("todo.minutes").assertTextContains("15")
        node("todo.save").performScrollTo().performClick()
        ui.runOnIdle {
            val save = (sent.single() as LifeAction.Tasks).intent as TodoIntent.Save
            assertEquals(15, save.minutes)
            assertEquals("我的待办", save.task.title)
        }
    }

    /** 在途编辑断线立即隐藏，授权恢复后仅重放本人输入，已删除项不再恢复。 */
    @Test fun todoReconnectRestoresOnlyTypedChanges(): Unit {
        val row = TodoItem("a", "other", 1, Todo("原始", listOf(TodoStep("旧内容"))))
        var tasks by mutableStateOf(TodoState(ready = true, online = true, rows = listOf(row)))
        paired { LifeHomeScreen(LifeHomeState(preferences = LifePreferences(listOf("Todo")), todos = tasks), {}, {}, {}, {}) }
        node("life.quick.Todo").performClick()
        node("todo.open.a").performClick()
        menu("todo.detail.menu", "todo.edit").performClick()
        node("todo.title").performTextReplacement("我的输入")
        ui.runOnIdle { tasks = TodoState(ready = true) }
        node("todo.title").assertDoesNotExist()
        node("todo.steps").assertDoesNotExist()
        ui.runOnIdle {
            tasks = TodoState(ready = true, online = true, rows = listOf(row.copy(revision = 2,
                task = Todo("已更新", listOf(TodoStep("新内容"))))))
        }
        node("todo.title").assertTextContains("我的输入")
        node("todo.steps").assertTextContains("新内容")
        ui.runOnIdle { tasks = tasks.copy(rows = emptyList()) }
        node("todo.title").assertDoesNotExist()
        ui.runOnIdle { tasks = tasks.copy(rows = listOf(row)) }
        node("todo.title").assertDoesNotExist()
    }

    /** 二月末可见同名事项各自的原始循环日。 */
    @Test fun exchangeShowsMonthlyAnchor(): Unit {
        val february = Todo("月末", date = "2027-02-28", time = "12:00", zone = "UTC", repeat = Rhythm.Monthly)
        val preview = Exchange(listOf(february.copy(anchor = 31), february), emptyList())
        val state = LifeHomeState(preferences = LifePreferences(listOf("Todo")),
            todos = TodoState(ready = true, preview = preview), calendar = CalendarState(ready = true))
        paired { LifeHomeScreen(state, {}, {}, {}, {}) }
        node("life.quick.Todo").performClick()
        menu("todo.menu", "todo.exchange").performClick()
        node("exchange.task.0.rule").assertTextContains("每月 31 日", substring = true)
        node("exchange.task.1.rule").assertTextContains("每月 28 日", substring = true)
    }

    /** 交换预览须逐条选择，完全重复的日程不能再次导入。 */
    @Test fun encryptedExchangeRequiresExplicitSelections(): Unit {
        val sent = mutableListOf<LifeAction>()
        val duplicate = Plan("值班", "2026-12-18", "21:00", "08:00", "UTC")
        val local = PersonalPlan(CalendarItem("local", "mine", 0, PlanStatus.Private, duplicate))
        val change = duplicate.copy(start = "22:00")
        val task = Todo("准备")
        val state = LifeHomeState(preferences = LifePreferences(listOf("Todo")),
            todos = TodoState(ready = true, preview = Exchange(listOf(task), listOf(duplicate, change))),
            calendar = CalendarState(ready = true, all = listOf(local)))
        paired { LifeHomeScreen(state, { sent.add(it) }, {}, {}, {}) }
        node("life.quick.Todo").performClick()
        menu("todo.menu", "todo.exchange").performClick()
        node("exchange.import").performScrollTo().assertIsNotEnabled()
        node("exchange.plan.0").performScrollTo().assertIsNotEnabled()
        node("exchange.plan.1").performScrollTo().performClick()
        node("exchange.import").performScrollTo().performClick()
        ui.runOnIdle {
            val action = (sent.single() as LifeAction.Tasks).intent as TodoIntent.Import
            assertEquals(Exchange(emptyList(), listOf(change)), action.selected)
        }
    }

    /** 待处理先展示指派，再确认接受。本机添加不会触发指派。 */
    @Test fun todoConsentAndDraft(): Unit {
        val sent = mutableListOf<LifeAction>()
        val item = TodoItem("one", "other", 1, Todo("周末"), requestedBy = "other")
        val state = LifeHomeState(preferences = LifePreferences(listOf("Todo")),
            todos = TodoState(ready = true, online = true, rows = listOf(item)))
        paired { LifeHomeScreen(state, { sent.add(it) }, {}, {}, {}) }
        node("life.pending").performClick()
        node("todo.accept.one").performScrollTo().performClick()
        ui.runOnIdle { assertEquals(LifeAction.Tasks(TodoIntent.Change(item, TodoAction.Accept)), sent.single()) }
        node("sheet.close").performClick()
        node("life.quick.Todo").performClick()
        node("todo.add").performClick()
        node("todo.title").performTextInput("出门")
        node("todo.steps").performScrollTo().performTextInput("带伞")
        node("todo.save").performScrollTo().performClick()
        ui.runOnIdle {
            val action = (sent.last() as LifeAction.Tasks).intent as TodoIntent.Save
            assertEquals(Todo("出门", listOf(TodoStep("带伞"))), action.task)
            assertNull(action.before)
        }
    }

    /** 日历模式、私有新增、受邀者预览与明确接受。 */
    @Test fun calendarModesAndConsent(): Unit {
        val sent = mutableListOf<LifeAction>()
        val today = LocalDate.of(2026, 12, 18)
        val item = CalendarItem("one", "other", 1, PlanStatus.Pending,
            Plan("夜班", today.toString(), "22:00", "07:00", "UTC"))
        val state = LifeHomeState(today = today, preferences = LifePreferences(),
            calendar = CalendarState(ready = true, online = true, inbox = listOf(item)))
        paired { LifeHomeScreen(state, { sent.add(it) }, {}, {}, {}) }
        node("life.quick.Calendar").performClick()
        node("cal.Week").performClick()
        node("cal.List").performClick()
        node("cal.add").performScrollTo().performClick()
        node("cal.title").performTextInput("排班")
        node("cal.Shift").performScrollTo().performClick()
        node("cal.more").performScrollTo().performClick()
        node("cal.Rotation").performScrollTo().performClick()
        node("cal.rotation.3on1off").performScrollTo().performClick()
        node("cal.rotation.day.2").performScrollTo().performClick()
        node("cal.save").performScrollTo().performClick()
        ui.runOnIdle {
            val save = sent.filterIsInstance<LifeAction.Calendar>().map { it.intent }
                .filterIsInstance<CalendarIntent.Save>().single()
            assertEquals("1010", save.plan.rotation)
            assertEquals(PlanKind.Shift, save.plan.kind)
        }
        node("sheet.close").performClick()
        node("life.pending").performClick()
        node("cal.accept.one").performScrollTo().performClick()
        ui.runOnIdle { assertTrue(sent.contains(LifeAction.Calendar(CalendarIntent.Remote(item, PlanAction.Accept)))) }
    }

    /** 已邀请及已加入的本人日程都可离线关闭提醒，无须先撤回。 */
    @Test fun calendarInviterCanMutePendingAndAcceptedWithoutWithdrawing(): Unit {
        val sent = mutableListOf<LifeAction>()
        val today = LocalDate.of(2026, 12, 18)
        val item = CalendarItem("one", "mine", 1, PlanStatus.Pending,
            Plan("夜班", today.toString(), "22:00", "07:00", "UTC"))
        var row by mutableStateOf(PersonalPlan(item, 30))
        paired {
            LifeHomeScreen(LifeHomeState(today = today, preferences = LifePreferences(),
                calendar = CalendarState(ready = true, all = listOf(row))), { sent.add(it) }, {}, {}, {})
        }
        node("life.quick.Calendar").performClick()
        menu("cal.menu", "cal.manage").performClick()
        node("cal.manage.one").performScrollTo().performClick()
        menu("cal.detail.menu", "cal.mute").performClick()
        ui.runOnIdle { row = row.copy(item = item.copy(status = PlanStatus.Accepted, revision = 2)) }
        menu("cal.detail.menu", "cal.mute").performClick()
        ui.runOnIdle {
            assertEquals(listOf(item, row.item).map { LifeAction.Calendar(CalendarIntent.Save(it, it.plan, 0, it.id)) }, sent)
        }
    }

    /** 调整排序、跳过示例、进入日历与待处理走相同真实回调。 */
    @Test fun lifeControlsAreActionable() {
        var s by mutableStateOf(LifeHomeState(preferences = LifePreferences(), failedMessages = 2, datesFailed = true))
        var chat = 0
        var retried = false
        paired {
            LifeHomeScreen(s, { action ->
                if (action == LifeAction.Refresh) retried = true
                else s = s.copy(preferences = s.preferences!!.applyAction(action))
            }, {}, { chat++ }, {})
        }
        node("life.skip").performScrollTo().performClick()
        node("life.skip").assertDoesNotExist()
        node("life.all").performClick()
        node("life.up.Chat").assertDoesNotExist()
        node("life.down.Calendar").assertDoesNotExist()
        node("life.pin.Finance").assertDoesNotExist()
        node("life.order.edit").performClick()
        node("life.up.Chat").performClick()
        node("life.order.edit").performClick()
        node("life.up.Chat").assertDoesNotExist()
        ui.runOnIdle { assertEquals("Chat", s.preferences!!.order.first()) }
        node("life.open.Shopping").assertIsEnabled()
        node("life.open.Chores").assertIsEnabled()
        node("sheet.close").performClick()
        node("life.quick.Calendar").performClick()
        node("life.calendar").assertIsDisplayed()
        node("sheet.close").performClick()
        node("life.pending").performClick()
        node("life.retry").performClick()
        ui.runOnIdle { assertTrue(retried) }
        node("life.pending").performClick()
        node("life.failed").performClick()
        ui.runOnIdle { assertEquals(1, chat) }
    }

    /** 由待处理核对回执。在服务端重读成功前保留过期提示，拒绝旧报价。 */
    @Test fun cottagePendingOpensReadOnlyUntilReviewed(): Unit {
        val room = Cottage("2026-12-20", listOf(Decoration("Lantern", 3)))
        val old = HabitBook("", 3, emptyList(), 0, 4, 0, 0, coupons = CouponWallet("mine"), cottage = room)
        var state by mutableStateOf(HabitState(ready = true, book = old, problem = "待核对",
            failure = "刷新失败", cottageReview = true))
        var seen: LifeAction? = null
        paired { LifeHomeScreen(LifeHomeState(preferences = LifePreferences(), habits = state), { seen = it }, {}, {}, {}) }
        node("life.pending").performScrollTo().performClick()
        node("life.habit.issue").performScrollTo().performClick()
        node("cottage.buy.Lantern").assertIsNotEnabled()
        node("cottage.reviewed").assertDoesNotExist()
        menu("cottage.menu", "cottage.refresh").performClick()
        ui.runOnIdle {
            assertEquals(LifeAction.CheckIn(HabitIntent.Refresh), seen)
            state = state.copy(failure = "", book = old.copy(cottage = null))
        }
        node("cottage.reviewed").assertDoesNotExist()
        ui.runOnIdle { state = state.copy(book = old) }
        node("cottage.reviewed").performScrollTo().performClick()
        ui.runOnIdle { assertEquals(LifeAction.CheckIn(HabitIntent.CottageReviewed("", "mine", 3)), seen) }
    }

    /** 在同一主线程回调中执行真实编辑和点击语义，避免测试框架在两者间等待重组。 */
    private fun editQuizAndClick(text: String, input: String = "quiz.answer", button: String = "quiz.submit"): Unit {
        val replace = requireNotNull(node(input).fetchSemanticsNode().config[SemanticsActions.SetText].action)
        val click = requireNotNull(node(button).assertIsEnabled().fetchSemanticsNode().config[SemanticsActions.OnClick].action)
        ui.runOnIdle {
            assertTrue(replace(AnnotatedString(text)))
            assertTrue(click())
        }
    }

    /** 同一帧删光不能发出旧答案，改写则只发送最新有效文本。 */
    @Test fun quizImmediateRemoteSubmit(): Unit {
        val who = Membership("mine", Couple("ab", status = "active", partnerId = "other"))
        val row = QuizRound("r", QuizKind.Match, "提问", true, false, QuizPhase.Open)
        val book = QuizBook("ab", "mine", 1, listOf(row))
        val actions = mutableListOf<LifeAction>()
        paired {
            CompositionLocalProvider(LocalMember provides who) {
                LifeHomeScreen(LifeHomeState(preferences = LifePreferences(), quiz = QuizState(book)), { actions.add(it) }, {}, {}, {})
            }
        }
        node("life.pending").performScrollTo().performClick()
        node("quiz.pending").performScrollTo().performClick()
        node("quiz.answer").performTextInput("刚删除的内容")
        editQuizAndClick("")
        ui.runOnIdle { assertTrue(actions.isEmpty()) }
        node("quiz.answer").performTextReplacement("旧文字")
        editQuizAndClick("字".repeat(241))
        ui.runOnIdle { assertTrue(actions.isEmpty()) }
        node("quiz.answer").performTextReplacement("先前内容")
        editQuizAndClick(" 新答案 ")
        ui.runOnIdle {
            val intent = (actions.single() as LifeAction.Quiz).intent as QuizIntent.Send
            assertEquals("新答案", intent.request.answer)
        }
    }

    /** 同机第一位清空后不能交卷，双方临交卷前改字都应进入最终揭晓。 */
    @Test fun quizImmediateLocalSubmit(): Unit {
        val who = Membership("mine", Couple("ab", status = "active", partnerId = "other"))
        paired {
            CompositionLocalProvider(LocalMember provides who) {
                LifeHomeScreen(LifeHomeState(preferences = LifePreferences()), {}, {}, {}, {})
            }
        }
        node("life.all").performScrollTo().performClick()
        node("life.open.Quiz").performScrollTo().performClick()
        node("quiz.local").performScrollTo().performClick()
        node("quiz.answer").performTextInput("不应揭晓")
        editQuizAndClick("")
        node("quiz.handoff").assertDoesNotExist()
        node("quiz.answer").performTextReplacement("原本的甲")
        editQuizAndClick("甲最后一字")
        node("quiz.handoff").performScrollTo().performClick()
        node("quiz.answer").performTextInput("原本的乙")
        editQuizAndClick("乙最后一字")
        node("quiz.result").assertTextContains("甲最后一字", substring = true).assertTextContains("乙最后一字", substring = true)
    }

    /** 手动编辑推荐题后立即邀请或同机开始，同样不能沿用旧题。 */
    @Test fun quizImmediatePromptEdit(): Unit {
        val who = Membership("mine", Couple("ab", status = "active", partnerId = "other"))
        val actions = mutableListOf<LifeAction>()
        paired {
            CompositionLocalProvider(LocalMember provides who) {
                LifeHomeScreen(LifeHomeState(preferences = LifePreferences(), quiz = QuizState(QuizBook("ab", "mine", 0, emptyList()))),
                    { actions.add(it) }, {}, {}, {})
            }
        }
        node("life.all").performScrollTo().performClick()
        node("life.open.Quiz").performScrollTo().performClick()
        menu("quiz.menu", "quiz.invite").assertIsEnabled()
        editQuizAndClick("最终题目", "quiz.prompt", "quiz.invite")
        ui.runOnIdle {
            val intent = (actions.single() as LifeAction.Quiz).intent as QuizIntent.Send
            assertEquals("最终题目", intent.request.question)
        }
        editQuizAndClick("", "quiz.prompt", "quiz.local")
        node("quiz.answer").assertDoesNotExist()
    }

    /** 暂时无法核权时不展示草稿；只在原题可继续答时恢复。 */
    @Test fun quizRefreshHidesDraftUntilSameOpenRound(): Unit {
        val who = Membership("mine", Couple("ab", status = "active", partnerId = "other"))
        val row = QuizRound("r", QuizKind.Match, "提问", true, false, QuizPhase.Open)
        val book = QuizBook("ab", "mine", 1, listOf(row))
        var state by mutableStateOf(QuizState(book))
        paired {
            CompositionLocalProvider(LocalMember provides who) {
                LifeHomeScreen(LifeHomeState(preferences = LifePreferences(), quiz = state), {}, {}, {}, {})
            }
        }
        node("life.pending").performScrollTo().performClick()
        node("quiz.pending").performScrollTo().performClick()
        node("quiz.answer").performTextInput("未交答案")
        ui.runOnIdle { state = QuizState(failed = true, retryRound = "r") }
        node("quiz.answer").assertDoesNotExist()
        ui.onNodeWithText("未交答案", substring = true).assertDoesNotExist()
        ui.runOnIdle { state = QuizState(book.copy(revision = 2)) }
        node("quiz.answer").assertTextContains("未交答案")
        ui.runOnIdle { state = QuizState(failed = true, retryRound = "r") }
        node("quiz.answer").assertDoesNotExist()
        ui.runOnIdle { state = QuizState(book.copy(revision = 3, rounds = listOf(row.copy(phase = QuizPhase.Skipped)))) }
        node("quiz.answer").assertDoesNotExist()
        ui.runOnIdle { state = QuizState(book.copy(revision = 4, rounds = listOf(row.copy(id = "next")))) }
        assertEquals("", node("quiz.answer").fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
        node("quiz.answer").performTextInput("新草稿")
        ui.runOnIdle { state = QuizState(failed = true) }
        node("quiz.answer").assertDoesNotExist()
        ui.runOnIdle { state = QuizState(book.copy(revision = 4, rounds = listOf(row.copy(id = "next")))) }
        assertEquals("", node("quiz.answer").fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
    }

    /** 待处理不含题目；收起、跳过和切换配对后不复用答案。 */
    @Test fun quizPendingAndReveal(): Unit {
        var who by mutableStateOf(Membership("mine", Couple("ab", status = "active", partnerId = "other")))
        val row = QuizRound("r", QuizKind.Dare, "做个鬼脸", true, false, QuizPhase.Open)
        val book = QuizBook("ab", "mine", 1, listOf(row))
        var live by mutableStateOf(book)
        val actions = mutableListOf<LifeAction>()
        paired {
            CompositionLocalProvider(LocalMember provides who) {
                LifeHomeScreen(LifeHomeState(preferences = LifePreferences(), quiz = QuizState(live)),
                    { actions.add(it) }, {}, {}, {})
            }
        }
        node("life.pending").performScrollTo().performClick()
        ui.onNodeWithText("做个鬼脸", substring = true).assertDoesNotExist()
        node("quiz.pending").performScrollTo().performClick()
        node("quiz.answer").performTextInput("大笑")
        node("quiz.submit").performScrollTo().performClick()
        ui.runOnIdle {
            assertEquals(LifeAction.Quiz(QuizIntent.Send(book, QuizRequest("ab", QuizAction.Answer, id = "r", answer = "大笑"))), actions.last())
            live = book.copy(revision = 2, rounds = listOf(row.copy(submitted = true)))
        }
        node("quiz.answer").assertDoesNotExist()
        node("quiz.skip").performScrollTo().performClick()
        ui.runOnIdle {
            assertEquals(LifeAction.Quiz(QuizIntent.Send(live, QuizRequest("ab", QuizAction.Skip, id = "r"))), actions.last())
            live = book.copy(revision = 3, rounds = listOf(row.copy(phase = QuizPhase.Skipped)))
        }
        node("quiz.result").assertDoesNotExist()
        menu("quiz.menu", "quiz.invite").performClick()
        ui.runOnIdle {
            val invite = (actions.last() as LifeAction.Quiz).intent as QuizIntent.Send
            assertEquals(QuizAction.Invite, invite.request.action)
            assertEquals(3L, invite.request.revision)
            live = book.copy(revision = 6, rounds = listOf(row.copy(id = "new", submitted = true, phase = QuizPhase.Revealed,
                answers = QuizAnswers("丙", "丁"))))
        }
        node("quiz.result").assertTextContains("丙", substring = true).assertTextContains("丁", substring = true)
        ui.runOnIdle { who = who.copy(uid = "changed") }
        node("quiz.result").assertDoesNotExist()
    }

    /** 选点后实时补读未完成时，不能确认；同一版本返回后选点仍然可用。 */
    @Test fun linesAwaitRefresh(): Unit {
        val game = LineRound("game", LineKind.Three, LineMode.Live, LinePhase.Playing, true, listOf(0, 1))
        val book = LineBook("ab", "mine", 4, game)
        val actions = mutableListOf<LifeAction>()
        var busy by mutableStateOf(false)
        paired {
            CompositionLocalProvider(LocalMember provides Membership("mine", Couple("ab", status = "active", partnerId = "other"))) {
                LifeHomeScreen(LifeHomeState(preferences = LifePreferences(), lines = LineState(book, busy)),
                    { actions.add(it) }, {}, {}, {})
            }
        }
        fun press(tag: String) { node(tag).performScrollTo().performClick() }
        press("life.pending")
        press("lines.pending")
        press("lines.cell.4")
        node("lines.place").assertIsEnabled()
        ui.runOnIdle { busy = true }
        node("lines.place").assertIsNotEnabled()
        ui.runOnIdle { busy = false }
        node("lines.place").assertIsEnabled()
        press("lines.place")
        ui.runOnIdle {
            assertEquals(LifeAction.Lines(LineIntent.Send(book, LineRequest("ab", LineAction.Play, 4, "game", cell = 4))), actions.last())
        }
    }

    /** 在生活列表的排序编辑态可以固定年度视频。 */
    @Test fun annualMovieCanBePinned(): Unit {
        val actions = mutableListOf<LifeAction>()
        paired { LifeHomeScreen(LifeHomeState(preferences = LifePreferences()), actions::add, {}, {}, {}) }
        node("life.all").performScrollTo().performClick()
        node("life.order.edit").performClick()
        node("life.pin.Movie").performScrollTo().performClick()
        assertEquals("Movie", (actions.last() as LifeAction.Pin).item.name)
    }

    /** 同帧暂停和恢复，中间空状态被合并，也要重载一次，保留同机棋局。 */
    @Test fun linesQuickResumeReloadsArchive(): Unit {
        val who = Membership("mine", Couple("ab", status = "active", partnerId = "other"))
        val saved = LineRecord(LineKind.Three, listOf(1, 2), LinePhase.Playing)
        val actions = mutableListOf<LifeAction>()
        var state by mutableStateOf(LineState(records = listOf(saved), owner = who.key))
        paired {
            CompositionLocalProvider(LocalMember provides who) {
                LifeHomeScreen(LifeHomeState(preferences = LifePreferences(), lines = state), {
                    actions.add(it)
                    if (it == LifeAction.Lines(LineIntent.Load)) state = state.copy(records = listOf(saved))
                }, {}, {}, {})
            }
        }
        fun press(tag: String) { node(tag).performScrollTo().performClick() }
        press("life.all")
        press("life.open.Lines")
        press("lines.Three")
        press("lines.local")
        press("lines.cell.0")
        press("lines.place")
        ui.runOnIdle {
            state = LineState()
            state = LineState(owner = who.key)
        }
        menu("lines.record.menu", "lines.save").assertIsEnabled()
        ui.onNode(isPopup()).performKeyInput { pressKey(Key.Back) }
        press("lines.records")
        press("lines.record.0")
        press("lines.end")
        node("lines.step").assertTextContains("2 / 2", substring = true)
        press("lines.return")
        menu("lines.record.menu", "lines.save").performClick()
        ui.runOnIdle {
            assertEquals(1, actions.count { it == LifeAction.Lines(LineIntent.Load) })
            assertEquals(LifeAction.Lines(LineIntent.Save(LineRecord(LineKind.Three, listOf(0), LinePhase.Playing))), actions.last())
        }
    }

    /** 等待中不显示抢落按钮，批准只针对发起时的版本。 */
    @Test fun linesPendingTakeback(): Unit {
        val round = LineRound("game", LineKind.Five, LineMode.Async, LinePhase.Playing, true, listOf(0, 1), false)
        val book = LineBook("ab", "mine", 5, round)
        val actions = mutableListOf<LifeAction>()
        var live by mutableStateOf(book)
        paired {
            CompositionLocalProvider(LocalMember provides Membership("mine", Couple("ab", status = "active", partnerId = "other"))) {
                LifeHomeScreen(LifeHomeState(preferences = LifePreferences(), lines = LineState(live)), { actions.add(it) }, {}, {}, {})
            }
        }
        fun click(tag: String) { node(tag).performScrollTo().performClick() }
        click("life.pending")
        click("lines.pending")
        node("lines.place").assertDoesNotExist()
        click("lines.Approve")
        ui.runOnIdle {
            assertEquals(LifeAction.Lines(LineIntent.Send(book, LineRequest("ab", LineAction.Approve, 5, "game"))), actions.last())
            live = book.copy(revision = 6, round = round.copy(undo = null, moves = listOf(0)))
        }
        node("lines.Approve").assertDoesNotExist()
        node("lines.place").assertDoesNotExist()
        ui.runOnIdle { live = book.copy(revision = 7, round = round.copy(undo = null)) }
        click("lines.right")
        click("lines.place")
        ui.runOnIdle {
            assertEquals(LifeAction.Lines(LineIntent.Send(live, LineRequest("ab", LineAction.Play, 7, "game", cell = 113))), actions.last())
        }
    }

    /** 每次换手后继续接受触控，保存只取当前棋谱，复盘不回写。 */
    @Test fun linesFiveTouchSave(): Unit {
        val actions = mutableListOf<LifeAction>()
        var records by mutableStateOf(emptyList<LineRecord>())
        paired {
            CompositionLocalProvider(LocalMember provides Membership("mine", Couple("ab", status = "active", partnerId = "other"))) {
                LifeHomeScreen(LifeHomeState(preferences = LifePreferences(), lines = LineState(records = records)),
                    { actions.add(it) }, {}, {}, {})
            }
        }
        fun press(tag: String) { node(tag).performScrollTo().performClick() }
        press("life.all")
        press("life.open.Lines")
        press("lines.local")
        node("lines.board").performScrollTo().performTouchInput { click(center) }
        press("lines.place")
        node("lines.board").performScrollTo().performTouchInput { click(center.copy(x = width * .7f)) }
        node("lines.place").assertIsEnabled()
        press("lines.place")
        menu("lines.record.menu", "lines.save").performClick()
        val record = LineRecord(LineKind.Five, listOf(112, 115), LinePhase.Playing)
        ui.runOnIdle {
            assertEquals(LifeAction.Lines(LineIntent.Save(record)), actions.last())
            records = listOf(record)
        }
        menu("lines.record.menu", "lines.replay").performClick()
        press("lines.next")
        press("lines.return")
        node("lines.turn").assertTextContains("第 3 手", substring = true)
        press("lines.leave")
        press("lines.records")
        press("lines.record.0")
        press("lines.end")
        node("lines.step").assertTextContains("2 / 2", substring = true)
        press("lines.return")
        menu("lines.record.menu.0", "lines.remove.0").performClick()
        press("lines.delete")
        ui.runOnIdle { assertEquals(LifeAction.Lines(LineIntent.Delete(record)), actions.last()) }
    }

    /** 旧服仍可同机轮流下棋；点选不立即落子，终局只能复盘。 */
    @Test fun linesLocalPlay(): Unit {
        paired {
            CompositionLocalProvider(LocalMember provides Membership("mine", Couple("ab", status = "active", partnerId = "other"))) {
                LifeHomeScreen(LifeHomeState(preferences = LifePreferences()), {}, {}, {}, {})
            }
        }
        fun click(tag: String) { node(tag).performScrollTo().performClick() }
        click("life.all")
        click("life.open.Lines")
        menu("lines.menu", "lines.invite").assertDoesNotExist()
        ui.onNode(isPopup()).performKeyInput { pressKey(Key.Back) }
        click("lines.Three")
        click("lines.local")
        click("lines.cell.7")
        for (cell in listOf(0, 3, 1, 4, 2)) {
            click("lines.cell.$cell")
            click("lines.place")
        }
        node("lines.result").assertTextContains("先手胜", substring = true)
        node("lines.place").assertDoesNotExist()
        menu("lines.record.menu", "lines.replay").performClick()
        click("lines.next")
        node("lines.step").assertTextContains("1 / 5", substring = true)
        click("lines.previous")
        node("lines.step").assertTextContains("0 / 5", substring = true)
        click("lines.return")
        node("lines.result").assertTextContains("先手胜", substring = true)
    }

    /** 旧服仅同机轮流。交接、第二人输入和整题跳过均不留上个人的答案。 */
    @Test fun quizHandoffAndSkip(): Unit {
        val actions = mutableListOf<LifeAction>()
        paired {
            CompositionLocalProvider(LocalMember provides Membership("mine", Couple("ab", status = "active", partnerId = "other"))) {
                LifeHomeScreen(LifeHomeState(preferences = LifePreferences()), { actions.add(it) }, {}, {}, {})
            }
        }
        node("life.all").performScrollTo().performClick()
        node("life.open.Quiz").performScrollTo().performClick()
        menu("quiz.menu", "quiz.invite").assertDoesNotExist()
        ui.onNode(isPopup()).performKeyInput { pressKey(Key.Back) }
        node("quiz.custom").performScrollTo().performClick()
        node("quiz.prompt").performScrollTo().performTextReplacement("自建题")
        node("quiz.local").performScrollTo().performClick()
        ui.onNodeWithText("自建题").assertExists()
        node("quiz.answer").performScrollTo().performTextReplacement("甲答案")
        node("quiz.answer").assertTextContains("甲答案")
        node("quiz.submit").performScrollTo().performClick()
        node("quiz.answer").assertDoesNotExist()
        ui.onNodeWithText("甲答案", substring = true).assertDoesNotExist()
        node("quiz.handoff").performScrollTo().performClick()
        assertEquals("", node("quiz.answer").fetchSemanticsNode().config[SemanticsProperties.EditableText].text)
        node("quiz.answer").performTextInput("乙答案")
        node("quiz.skip").performScrollTo().performClick()
        node("quiz.answer").assertDoesNotExist()
        node("quiz.result").assertDoesNotExist()
        node("quiz.skipped").assertExists()
        node("quiz.local").performScrollTo().performClick()
        node("quiz.answer").performTextInput("第一位")
        node("quiz.submit").performScrollTo().performClick()
        node("quiz.handoff").performScrollTo().performClick()
        node("quiz.answer").performTextInput("第二位")
        node("quiz.submit").performScrollTo().performClick()
        node("quiz.result").assertTextContains("第一位", substring = true).assertTextContains("第二位", substring = true)
        ui.runOnIdle { assertTrue(actions.isEmpty()) }
    }

    /** 从生活页进入小屋，旧服只试养，最新报价绑定确认，失效后不能扣款。 */
    @Test fun cottagePreviewCareAndPurchase(): Unit {
        val old = HabitBook("", 1, emptyList(), 100, 4, 100, 0, coupons = CouponWallet("mine"))
        val room = Cottage("2026-12-20", listOf(Decoration("Lantern", 3), Decoration("Pond", 6)))
        var book by mutableStateOf(old)
        val actions = mutableListOf<LifeAction>()
        paired { LifeHomeScreen(LifeHomeState(preferences = LifePreferences(), habits = HabitState(ready = true, book = book)),
            { actions.add(it) }, {}, {}, {}) }
        node("life.all").performScrollTo().performClick()
        node("life.open.Cottage").performScrollTo().performClick()
        node("cottage.demo").performScrollTo().performClick()
        node("cottage.buy.Lantern").assertDoesNotExist()
        node("habit.pool").assertDoesNotExist()
        ui.runOnIdle {
            assertTrue(actions.filterIsInstance<LifeAction.CheckIn>().isEmpty())
            book = old.copy(cottage = room)
        }
        node("cottage.Feed").performScrollTo().performClick()
        ui.runOnIdle {
            val feed = (actions.last() as LifeAction.CheckIn).intent as HabitIntent.Visit
            assertEquals(CottageOrder(CottageAction.Feed, room.today), feed.order)
        }
        node("cottage.buy.Pond").assertIsNotEnabled()
        node("cottage.buy.Lantern").performScrollTo().performClick()
        node("cottage.quote").assertTextContains("价格 3 分 · 共同池可用 4 分 · 购买后剩余 1 分")
        ui.runOnIdle { book = book.copy(cottage = room.copy(catalog = listOf(Decoration("Lantern", 4)))) }
        node("cottage.confirm").assertDoesNotExist()
        node("cottage.buy.Lantern").performScrollTo().performClick()
        ui.runOnIdle { book = book.copy(revision = 2, pool = 5) }
        node("cottage.confirm").assertDoesNotExist()
        node("cottage.buy.Lantern").performScrollTo().performClick()
        node("cottage.confirm").performScrollTo().performClick()
        ui.runOnIdle {
            val buy = (actions.last() as LifeAction.CheckIn).intent as HabitIntent.Visit
            assertEquals(CottageOrder(CottageAction.Buy, item = "Lantern", price = 4, pool = 5), buy.order)
            assertEquals(2L, buy.revision)
            book = book.copy(revision = 3, pool = 1, cottage = room.copy(
                purchases = listOf(DecorationReceipt(buy.id, "partner", "Lantern", 4, 123))))
        }
        node("cottage.buy.Lantern").assertDoesNotExist()
        node("habit.pool").performScrollTo().performClick()
        ui.onNodeWithText("伴侣 购买暖光庭灯 · 共同池 −4 分").performScrollTo().assertExists()
    }

    /** 旧服和断线允许本机预览规则，不能发起兑换或共享。 */
    @Test fun couponOldServerOnlyPreviews(): Unit {
        var state by mutableStateOf(HabitState(ready = true))
        paired { LifeHomeScreen(LifeHomeState(preferences = LifePreferences(), habits = state), {}, {}, {}, {}) }
        node("life.all").performScrollTo().performClick()
        node("life.open.Coupon").performScrollTo().performClick()
        node("coupon.title").performScrollTo().performTextReplacement("周末早餐")
        node("coupon.propose").assertDoesNotExist()
        ui.runOnIdle { state = state.copy(book = HabitBook("pair", 1, emptyList(), 10, 0, 10, 0)) }
        node("coupon.title").assertTextContains("周末早餐")
        node("coupon.propose").assertDoesNotExist()
        menu("coupon.menu", "coupon.refresh").assertExists()
    }

    /** 丢回执后离线修改，重连收到旧提议不能覆盖本次编辑或重用编号。 */
    @Test fun couponOfflineEditsSurviveDelayedProposal(): Unit {
        val wallet = CouponWallet("mine")
        val initial = HabitBook("", 1, emptyList(), 8, 0, 8, 0, coupons = wallet)
        var book by mutableStateOf<HabitBook?>(initial)
        val actions = mutableListOf<LifeAction>()
        paired { LifeHomeScreen(LifeHomeState(preferences = LifePreferences(), habits = HabitState(ready = true, book = book)),
            { actions.add(it) }, {}, {}, {}) }
        fun propose(): HabitIntent.Exchange {
            node("coupon.propose").performScrollTo().performClick()
            return ui.runOnIdle { (actions.last() as LifeAction.CheckIn).intent as HabitIntent.Exchange }
        }
        node("life.all").performScrollTo().performClick()
        node("life.open.Coupon").performScrollTo().performClick()
        node("coupon.title").performScrollTo().performTextReplacement("早餐")
        val first = propose()
        ui.runOnIdle { book = null }
        node("coupon.title").performScrollTo().performTextReplacement("晚餐")
        node("coupon.cost").performScrollTo().performTextReplacement("7")
        val previous = CouponRule(first.id, "mine", "早餐", 5)
        ui.runOnIdle { book = initial.copy(revision = 2, coupons = wallet.copy(rules = listOf(previous))) }
        node("coupon.title").assertTextContains("晚餐")
        node("coupon.cost").assertTextContains("7")
        val second = propose()
        assertNotEquals(first.id, second.id)
        assertEquals(CouponOrder(CouponAction.Propose, title = "晚餐", cost = 7), second.order)
        val now = CouponRule(second.id, "mine", "晚餐", 7)
        ui.runOnIdle { book = initial.copy(revision = 3, coupons = wallet.copy(rules = listOf(previous, now))) }
        node("coupon.new").performScrollTo().performClick()
        node("coupon.cost").assertTextContains("5")
    }

    /** 旧账本只可查看，直接刷新并收到新账本后恢复兑换。 */
    @Test fun couponRefreshRecoversFromStaleBook(): Unit {
        val wallet = CouponWallet("mine", listOf(CouponRule("r", "partner", "早餐", 5, approved = true)))
        val old = HabitBook("", 1, emptyList(), 8, 0, 8, 0, coupons = wallet)
        var state by mutableStateOf(HabitState(ready = true, book = old, failure = "未能核对"))
        var seen: LifeAction? = null
        paired { LifeHomeScreen(LifeHomeState(preferences = LifePreferences(), habits = state), { seen = it }, {}, {}, {}) }
        node("life.all").performScrollTo().performClick()
        node("life.open.Coupon").performScrollTo().performClick()
        node("coupon.buy.r").assertIsNotEnabled()
        node("coupon.stale").assertExists()
        menu("coupon.menu", "coupon.refresh").performClick()
        ui.runOnIdle {
            assertEquals(LifeAction.CheckIn(HabitIntent.Refresh), seen)
            state = state.copy(book = old.copy(revision = 2), failure = "")
        }
        node("coupon.stale").assertDoesNotExist()
        node("coupon.buy.r").assertIsEnabled()
    }

    /** 待处理可达。本人确认购买，断线保留操作号，赠送后不能单方退款或使用。 */
    @Test fun couponConsentBuyGiftAndConfirm(): Unit {
        val rule = CouponRule("r", "partner", "周末早餐", 5)
        val wallet = CouponWallet("mine", listOf(rule))
        val old = HabitBook("", 1, emptyList(), 8, 0, 8, 0, coupons = wallet)
        var book by mutableStateOf<HabitBook?>(old)
        val actions = mutableListOf<LifeAction>()
        paired { LifeHomeScreen(LifeHomeState(preferences = LifePreferences(), habits = HabitState(ready = true, book = book)),
            { actions.add(it) }, {}, {}, {}) }
        fun sent(): HabitIntent.Exchange = (actions.last() as LifeAction.CheckIn).intent as HabitIntent.Exchange
        node("life.pending").performScrollTo().performClick()
        node("life.coupon.pending").performScrollTo().performClick()
        menu("coupon.rule.menu.r", "coupon.approve.r").performClick()
        val active = wallet.copy(rules = listOf(rule.copy(approved = true)))
        ui.runOnIdle {
            assertEquals(CouponAction.Approve, sent().order.kind)
            book = old.copy(coupons = active, revision = 2)
        }
        fun buy() {
            node("coupon.buy.r").performScrollTo().performClick()
            node("coupon.confirm.r").performScrollTo().performClick()
        }
        buy()
        val command = ui.runOnIdle { sent() }
        assertEquals(2L, command.revision)
        assertEquals(CouponOrder(CouponAction.Buy, "r"), command.order)
        ui.runOnIdle { book = null }
        node("coupon.buy.r").assertDoesNotExist()
        ui.runOnIdle { book = old.copy(coupons = active, revision = 2) }
        buy()
        val ticket = Coupon(command.id, "r", "mine", 5, 1, false, CouponState.Ready)
        ui.runOnIdle {
            assertEquals(command, sent())
            book = old.copy(revision = 3, available = 3, coupons = active.copy(tickets = listOf(ticket)))
        }
        val id = ticket.id
        node("coupon.buy.r").assertIsNotEnabled()
        node("coupon.Refund.$id").assertExists()
        node("coupon.Gift.$id").performScrollTo().performClick()
        node("coupon.confirm.$id").performScrollTo().performClick()
        ui.runOnIdle {
            assertEquals(CouponAction.Gift, sent().order.kind)
            book = book!!.copy(revision = 4, coupons = active.copy(tickets = listOf(ticket.copy(gifted = true))))
        }
        node("coupon.Refund.$id").assertDoesNotExist()
        node("coupon.Use.$id").assertDoesNotExist()
        node("coupon.AskRefund.$id").assertExists()
        ui.runOnIdle {
            val pending = ticket.copy(gifted = true, state = CouponState.Using, requestedBy = "partner")
            book = book!!.copy(revision = 5, coupons = active.copy(tickets = listOf(pending)))
        }
        node("coupon.ConfirmUse.$id").performScrollTo().performClick()
        ui.runOnIdle { assertEquals(CouponAction.ConfirmUse, sent().order.kind) }
    }

    /** 生活首页入口、本人打卡、明确投入及邀请处理。 */
    @Test fun habitLocalThroughPoolAndConsent(): Unit {
        val day = LocalDate.parse("2026-12-28")
        val local = Habit("local", "mine", HabitRule("跳绳", "UTC"), day.toString())
        val invite = local.copy(id = "inv", revision = 2, owner = "other", start = "")
        var state by mutableStateOf(HabitState(ready = true, local = listOf(local), now = day.atStartOfDay().toInstant(ZoneOffset.UTC)))
        var seen: LifeAction? = null
        paired { LifeHomeScreen(LifeHomeState(preferences = LifePreferences(), habits = state), { seen = it }, {}, {}, {}) }
        node("life.all").performScrollTo().performClick()
        node("life.open.Habit").performScrollTo().performClick()
        node("habit.pool").assertDoesNotExist()
        node("habit.mark.local").performScrollTo().performClick()
        ui.runOnIdle {
            assertEquals(LifeAction.CheckIn(HabitIntent.Change(local, HabitAction.Mark, day)), seen)
            state = state.copy(book = HabitBook("pair", 2, listOf(invite), 8, 0, 8, 0))
        }
        node("habit.pool").performScrollTo().performClick()
        node("habit.amount").performScrollTo().performTextReplacement("9")
        node("habit.give").assertIsNotEnabled()
        node("habit.amount").performScrollTo().performTextReplacement("5")
        node("habit.give").performScrollTo().performClick()
        ui.runOnIdle {
            val give = (seen as LifeAction.CheckIn).intent as HabitIntent.Give
            assertEquals(5L, give.amount)
            assertEquals(2L, give.revision)
        }
        node("sheet.close").performClick()
        node("life.pending").performScrollTo().performClick()
        node("habit.join.inv").performScrollTo().performClick()
        ui.runOnIdle { assertEquals(LifeAction.CheckIn(HabitIntent.Change(invite, HabitAction.Join)), seen) }
    }

    /** 丢失回执且对方已拒绝时，普通重试沿用原 ID，明确放弃后才允许新邀请。 */
    /** 入口、冲突、逐次授权和手动调整经由真实弹层传给生活 MVI。 */
    @Test fun travelNextUsesInstantsNotCalendarLabels(): Unit {
        val now = Instant.parse("2026-12-18T11:00:00Z").epochSecond
        val past = TravelStop("past", "已结束", TravelKind.Transport, now - 60, now, "+14:00")
        val next = past.copy(id = "next", title = "即将出发", start = now + 60, end = now + 120, zone = "-12:00")
        val travel = TravelState(ready = true, rows = listOf(past, next))
        paired { LifeHomeScreen(LifeHomeState(today = LocalDate.of(2026, 12, 18), nowSeconds = now, preferences = LifePreferences(), travel = travel),
            {}, {}, {}, {}) }
        node("life.travel.next").assertTextContains("即将出发", substring = true)
    }

    /** 三个入口均只生成预览，取消不写入，只有明示的文字可进入邀请编辑器。 */
    @Test fun favoriteTransfersRequirePreviewAndConfirmation(): Unit {
        val source = Favorite("one", "鲜花", "https://example.org", place = "花市", tags = "纪念", note = "私人")
        val actions = mutableListOf<LifeAction>()
        var option: String? = null
        paired {
            CompositionLocalProvider(LocalFavoriteDecision provides { option = it }) {
                LifeHomeScreen(LifeHomeState(preferences = LifePreferences(listOf("Collection")),
                    favorites = FavoriteState(ready = true, rows = listOf(source)),
                    travel = TravelState(ready = true), todos = TodoState(ready = true)),
                    { actions.add(it) }, {}, {}, {})
            }
        }
        node("life.quick.Collection").performClick()
        ui.runOnIdle { actions.clear() }
        node("favorite.view.one").performScrollTo().performClick()
        menu("favorite.menu", "favorite.trip").performClick()
        node("travel.title").assertTextContains("鲜花 · 花市")
        node("favorite.cancel").performScrollTo().performClick()
        menu("favorite.menu", "favorite.shop").performClick()
        node("shop.title").assertTextContains("鲜花")
        node("shop.cancel").performScrollTo().performClick()
        menu("favorite.menu", "favorite.decision").performClick()
        node("favorite.option").performScrollTo().performTextReplacement("花束")
        assertNull(option)
        assertTrue(actions.isEmpty())
        node("favorite.confirm").performScrollTo().performClick()
        ui.runOnIdle { assertEquals("花束", option) }
    }

    /** 从已关联的行程可查看本机收藏，解绑不删除原目标。 */
    @Test fun favoriteSourceCanBeReadFromItsTrip(): Unit {
        val row = Favorite("one", "山谷", place = "西山", trip = "stop")
        val stop = TravelStop("stop", "山谷", TravelKind.Sight, 3600, 7200, "UTC")
        val seen = mutableListOf<LifeAction>()
        paired {
            LifeHomeScreen(LifeHomeState(preferences = LifePreferences(listOf("Travel")),
                favorites = FavoriteState(ready = true, rows = listOf(row)),
                travel = TravelState(ready = true, rows = listOf(stop))), { seen.add(it) }, {}, {}, {})
        }
        node("life.quick.Travel").performClick()
        node("favorite.source.one").performScrollTo().performClick()
        menu("favorite.menu", "favorite.detach.trip").performClick()
        val intent = (seen.last() as LifeAction.Favorites).intent
        assertEquals(FavoriteIntent.Apply(FavoriteChange.Detach(row, true)), intent)
    }

    /** 从相册重选原图时不能误删，也不能保留中途选过的另一张图。 */
    @Test fun favoriteRechooseOriginalPhotoAfterClearAndReplacement(): Unit {
        val row = Favorite("one", "山谷", photo = "A")
        val original = FavoritePhoto("A", "AA==", byteArrayOf(0))
        val other = FavoritePhoto("B", "AQ==", byteArrayOf(1))
        var state by mutableStateOf(FavoriteState(listOf(row), ready = true, photo = original))
        val seen = mutableListOf<LifeAction>()
        paired {
            LifeHomeScreen(LifeHomeState(preferences = LifePreferences(listOf("Collection")), favorites = state),
                { seen.add(it) }, {}, {}, {})
        }
        node("life.quick.Collection").performClick()
        node("favorite.view.one").performScrollTo().performClick()
        menu("favorite.menu", "favorite.edit").performClick()
        node("favorite.clear").performScrollTo().performClick()
        ui.runOnIdle { state = state.copy(photo = null) }
        node("favorite.picture").assertDoesNotExist()
        ui.runOnIdle { state = state.copy(photo = original) }
        node("favorite.picture").assertExists()
        ui.runOnIdle { state = state.copy(photo = other) }
        node("favorite.picture").assertExists()
        ui.runOnIdle { state = state.copy(photo = original) }
        node("favorite.save").performScrollTo().performClick()
        val change = ((seen.last() as LifeAction.Favorites).intent as FavoriteIntent.Apply).change as FavoriteChange.Save
        assertEquals("A", change.row.photo)
        assertEquals(original.encoded, change.photo)
    }

    /** 共享同名只提示，可明示另存。仅本机同名同清单才要求关联。 */
    @Test fun favoriteSharedNamesAllowAnExplicitLocalCopy(): Unit {
        val row = Favorite("one", "礼物")
        val task = Todo("礼物", shopping = Product("购物清单", "1", "件"))
        val shared = TodoItem("shared", "partner", 2, task)
        var tasks by mutableStateOf(TodoState(ready = true, rows = listOf(shared)))
        val seen = mutableListOf<LifeAction>()
        paired {
            LifeHomeScreen(LifeHomeState(preferences = LifePreferences(listOf("Collection")),
                favorites = FavoriteState(listOf(row), ready = true), todos = tasks), { seen.add(it) }, {}, {}, {})
        }
        node("life.quick.Collection").performClick()
        node("favorite.view.one").performScrollTo().performClick()
        menu("favorite.menu", "favorite.shop").performClick()
        node("favorite.link.shared").assertDoesNotExist()
        node("shop.save").assertIsEnabled().performScrollTo().performClick()
        assertEquals(FavoriteIntent.Apply(FavoriteChange.Shop(row, task)), (seen.last() as LifeAction.Favorites).intent)
        ui.runOnIdle { tasks = tasks.copy(rows = listOf(shared, TodoItem("mine", "mine", 0, task))) }
        node("shop.save").assertIsNotEnabled()
        node("favorite.link.mine").performScrollTo().performClick()
        assertEquals(FavoriteIntent.Apply(FavoriteChange.Shop(row, task, "mine")), (seen.last() as LifeAction.Favorites).intent)
    }

    /** 反向打开时先等列表刷新。失败后只手动重试对应图片，解绑后仍能查看。 */
    @Test fun favoritePhotoRetryWaitsForRefreshAndDoesNotLoop(): Unit {
        val row = Favorite("one", "山谷", photo = "A", trip = "stop")
        val stop = TravelStop("stop", "山谷", TravelKind.Sight, 3600, 7200, "UTC")
        val seen = mutableListOf<FavoriteIntent>()
        var state by mutableStateOf(FavoriteState(listOf(row), ready = true))
        paired {
            LifeHomeScreen(LifeHomeState(preferences = LifePreferences(listOf("Travel")), favorites = state,
                travel = TravelState(ready = true, rows = listOf(stop))), {
                if (it is LifeAction.Favorites) {
                    seen.add(it.intent)
                    state = state.copy(busy = true)
                }
            }, {}, {}, {})
        }
        node("life.quick.Travel").performClick()
        node("favorite.source.one").performScrollTo().performClick()
        ui.runOnIdle { state = state.copy(busy = false) }
        ui.runOnIdle {
            assertEquals(FavoriteIntent.Read(row), seen.last())
            state = state.copy(busy = false, problem = "读取失败", failedPhotoFor = row.id)
        }
        ui.runOnIdle { assertEquals(1, seen.count { it is FavoriteIntent.Read }) }
        menu("favorite.menu", "favorite.retry").performClick()
        ui.runOnIdle {
            assertEquals(2, seen.count { it is FavoriteIntent.Read })
            state = state.copy(busy = false, problem = "", failedPhotoFor = null, photo = FavoritePhoto("A", "AA==", byteArrayOf(0)))
        }
        node("favorite.picture").assertExists()
        menu("favorite.menu", "favorite.detach.trip").performClick()
        ui.runOnIdle { state = FavoriteState(listOf(row.copy(trip = null)), ready = true, saved = 1, selected = row.id) }
        ui.runOnIdle { assertEquals(FavoriteIntent.Read(row.copy(trip = null)), seen.last()) }
    }

    /** A 失败后返回列表，B 即便在收到清理回执前打开也应独立加载。 */
    @Test fun favoriteFailedThumbnailDoesNotBlockAnotherRow(): Unit {
        val first = Favorite("a", "湖边", photo = "A")
        val second = Favorite("b", "山谷", photo = "B")
        val reads = mutableListOf<Favorite>()
        var state by mutableStateOf(FavoriteState(listOf(first, second), ready = true))
        paired {
            LifeHomeScreen(LifeHomeState(preferences = LifePreferences(listOf("Collection")), favorites = state), {
                val read = ((it as? LifeAction.Favorites)?.intent as? FavoriteIntent.Read)
                if (read != null) {
                    reads.add(read.row)
                    if (read.row == first) state = state.copy(problem = "读取失败", failedPhotoFor = first.id)
                }
            }, {}, {}, {})
        }
        node("life.quick.Collection").performClick()
        node("favorite.view.a").performScrollTo().performClick()
        menu("favorite.menu", "favorite.retry").assertExists()
        ui.onNode(isPopup()).performKeyInput { pressKey(Key.Back) }
        ui.runOnIdle { assertEquals(listOf(first), reads) }
        node("favorite.back").performScrollTo().performClick()
        node("favorite.menu").assertDoesNotExist()
        node("favorite.view.b").performScrollTo().performClick()
        menu("favorite.menu", "favorite.retry").assertDoesNotExist()
        ui.runOnIdle { assertEquals(listOf(first, second), reads) }
    }

    /** 写入期间提交内容固定，操作不得伪装为已取消。失败后恢复输入。 */
    @Test fun favoriteSubmissionFreezesCancelAndDraft(): Unit {
        val row = Favorite("one", "山谷")
        var state by mutableStateOf(FavoriteState(listOf(row), ready = true))
        paired {
            LifeHomeScreen(LifeHomeState(preferences = LifePreferences(listOf("Collection")), favorites = state,
                travel = TravelState(ready = true)), {}, {}, {}, {})
        }
        node("life.quick.Collection").performClick()
        node("favorite.view.one").performScrollTo().performClick()
        menu("favorite.menu", "favorite.edit").performClick()
        node("favorite.title").performScrollTo().performTextReplacement("新名称")
        ui.runOnIdle { state = state.copy(busy = true, writing = true) }
        node("favorite.cancel").assertIsNotEnabled()
        node("sheet.close").performClick()
        node("favorite.title").assertIsNotEnabled()
        ui.runOnIdle { state = state.copy(busy = false, writing = false) }
        node("favorite.title").assertTextContains("新名称")
        node("favorite.cancel").performScrollTo().performClick()
        menu("favorite.menu", "favorite.trip").performClick()
        ui.runOnIdle { state = state.copy(busy = true, writing = true) }
        node("favorite.cancel").assertIsNotEnabled()
        ui.runOnIdle { state = state.copy(busy = false, writing = false) }
        node("favorite.cancel").performScrollTo().performClick()
        menu("favorite.menu", "favorite.delete").performClick()
        ui.runOnIdle { state = state.copy(busy = true, writing = true) }
        node("favorite.cancel").assertIsNotEnabled()
    }

    @Test fun travelDisclosureAndManualFallback(): Unit {
        val a = TravelStop("a", "车站", TravelKind.Transport, 3600, 7300, "UTC", TravelPoint(100.0, 20.0))
        val b = a.copy(id = "b", title = "公园", start = 7200, end = 10800, point = TravelPoint(110.0, 30.0))
        val travel = TravelState(ready = true, rows = listOf(a, b))
        val actions = mutableListOf<LifeAction>()
        paired { LifeHomeScreen(LifeHomeState(preferences = LifePreferences(listOf("Travel")), travel = travel),
            { actions.add(it) }, {}, {}, {}) }
        node("life.quick.Travel").performClick()
        node("travel.conflict.b").assertExists()
        menu("travel.stop.menu.b", "travel.ride.b").performClick()
        if (DriveService.configured == DriveService.Offline) {
            node("travel.disclose").assertDoesNotExist()
            node("travel.allow").assertDoesNotExist()
        } else {
            node("travel.disclose").performScrollTo().performClick()
            node("travel.privacy").assertTextContains("OSRM", substring = true)
            node("travel.deny").performScrollTo().performClick()
        }
        assertFalse(actions.any { it is LifeAction.Travel && it.intent is TravelIntent.Estimate })
        node("travel.minutes").performScrollTo().performTextReplacement("15")
        node("travel.apply").performScrollTo().performClick()
        assertEquals(LifeAction.Travel(TravelIntent.Ride(a, b, 15)), actions.last())
    }

    @Test fun habitInviteAbandonAndRetry(): Unit {
        val local = Habit("mine", "mine", HabitRule("晨读", "UTC"), "2026-12-20")
        val book = HabitBook("pair", 1, emptyList(), 0, 0, 0, 0)
        var state by mutableStateOf(HabitState(ready = true, local = listOf(local), book = book))
        val actions = mutableListOf<LifeAction>()
        paired { LifeHomeScreen(LifeHomeState(preferences = LifePreferences(), habits = state), { actions.add(it) }, {}, {}, {}) }
        node("life.all").performScrollTo().performClick()
        node("life.open.Habit").performScrollTo().performClick()
        menu("habit.item.menu.mine", "habit.invite.mine").performClick()
        node("habit.points.mine").performScrollTo().performTextReplacement("6")
        node("habit.send.mine").performScrollTo().performClick()
        fun sent(): List<HabitIntent.Invite> = actions.filterIsInstance<LifeAction.CheckIn>()
            .map { it.intent }.filterIsInstance<HabitIntent.Invite>()
        ui.runOnIdle { state = state.copy(book = null) }
        node("habit.send.mine").assertDoesNotExist()
        ui.runOnIdle { state = state.copy(book = book.copy(revision = 3)) }
        node("habit.points.mine").assertTextContains("6")
        ui.runOnIdle { assertEquals(1, sent().size) }
        node("habit.send.mine").performScrollTo().performClick()
        ui.runOnIdle { assertEquals(sent().first(), sent().last()) }
        node("habit.dismiss.mine").performScrollTo().performClick()
        menu("habit.item.menu.mine", "habit.invite.mine").performClick()
        ui.runOnIdle { assertEquals(2, sent().size) }
        node("habit.send.mine").performScrollTo().performClick()
        ui.runOnIdle { assertNotEquals(sent().first().id, sent().last().id) }
    }

    /** 恢复后仍能在周记录看出冻结连续的日期，恢复日不属于暂停区间。 */
    @Test fun habitWeekShowsPastPartnerPause(): Unit {
        val day = LocalDate.parse("2026-12-30")
        val plan = Habit("id", "mine", HabitRule("读书", "UTC"), "2026-12-28", revision = 4,
            pauses = listOf(HabitPause("other", "2026-12-29", "2026-12-30")))
        val book = HabitBook("pair", 4, listOf(plan), 0, 0, 0, 0)
        val s = HabitState(ready = true, book = book, now = day.atStartOfDay().toInstant(ZoneOffset.UTC))
        paired { LifeHomeScreen(LifeHomeState(preferences = LifePreferences(), habits = s), {}, {}, {}, {}) }
        node("life.all").performScrollTo().performClick()
        node("life.open.Habit").performScrollTo().performClick()
        node("habit.details.id").performScrollTo().performClick()
        node("habit.makeup.id.2026-12-29").assertTextContains("伴侣暂停", substring = true)
        node("habit.makeup.id.2026-12-30").assertTextEquals("2026-12-30 · 打卡")
    }

    /** 冲突和网络错误并存时仍可由待处理进入，账本重读后手动核对。 */
    @Test fun habitConflictInPendingAndPanel(): Unit {
        var state by mutableStateOf(HabitState(ready = true, problem = "待核对", failure = "断线"))
        var seen: LifeAction? = null
        paired { LifeHomeScreen(LifeHomeState(preferences = LifePreferences(), habits = state), { seen = it }, {}, {}, {}) }
        node("life.pending").performScrollTo().performClick()
        node("life.habit.issue").assertTextContains("待核对", substring = true).performScrollTo().performClick()
        node("habit.reviewed").assertDoesNotExist()
        menu("habit.menu", "habit.retry").assertExists()
        ui.runOnIdle { state = state.copy(book = HabitBook("pair", 3, emptyList(), 0, 0, 0, 0), failure = "") }
        node("habit.reviewed").performScrollTo().performClick()
        ui.runOnIdle { assertEquals(LifeAction.CheckIn(HabitIntent.Reviewed), seen) }
    }

    /** 旧版家务可记录，待处理接受操作只对应所见的邀请版本。 */
    @Test fun choreSheetAndPendingInvitation(): Unit {
        val plan = Chore("id", "mine", "洗碗", "UTC", 1, "2026-12-27")
        val other = plan.copy(id = "new", owner = "other", revision = 1, start = "",
            pending = ChoreProposal(ChoreAction.Invite, "other", 4))
        val day = LocalDate.parse("2026-12-27")
        var state by mutableStateOf(ChoreState(ready = true, rows = listOf(plan), now = day.atStartOfDay().toInstant(ZoneOffset.UTC)))
        var seen: LifeAction? = null
        paired {
            LifeHomeScreen(LifeHomeState(preferences = LifePreferences(), chores = state), { seen = it }, {}, {}, {})
        }
        node("life.all").performScrollTo().performClick()
        node("life.open.Chores").performScrollTo().performClick()
        node("chore.invite.id").assertDoesNotExist()
        node("chore.done.id.2026-12-27").performScrollTo().performClick()
        ui.runOnIdle {
            assertEquals(LifeAction.Housework(ChoreIntent.Change(plan, ChoreAction.Done, day)), seen)
            state = state.copy(online = true, rows = listOf(plan, other))
        }
        node("sheet.close").performClick()
        node("life.pending").performScrollTo().performClick()
        node("chore.accept.new").performScrollTo().performClick()
        ui.runOnIdle { assertEquals(LifeAction.Housework(ChoreIntent.Change(other, ChoreAction.Accept)), seen) }
    }

    /** 上周的补做回到原期次，积分可查明细，不能替对方完成。 */
    @Test fun choreWeekLinksOriginalDutyAndBalance(): Unit {
        val day = LocalDate.parse("2026-12-28")
        val now = day.atStartOfDay().toInstant(ZoneOffset.UTC)
        val entry = ChoreEntry(3, "2026-12-27", "mine", ChoreAction.Done, now.epochSecond, 2, 5, 5)
        val row = Chore("id", "mine", "洗碗", "UTC", 1, "2026-12-27", revision = 3,
            points = 5, rule = 2, entries = listOf(entry))
        val state = ChoreState(ready = true, online = true, rows = listOf(row), now = now)
        var seen: LifeAction? = null
        paired {
            LifeHomeScreen(LifeHomeState(preferences = LifePreferences(), chores = state), { seen = it }, {}, {}, {})
        }
        node("life.all").performScrollTo().performClick()
        node("life.open.Chores").performScrollTo().performClick()
        node("chore.done.id.2026-12-28").assertDoesNotExist()
        node("chore.points.true").performScrollTo().performClick()
        node("chore.entry.id.3").performScrollTo().assertIsDisplayed()
        node("chore.week.id").performScrollTo().performClick()
        node("chore.prev.id").performScrollTo().performClick()
        node("chore.undo.id.2026-12-27").performScrollTo().performClick()
        ui.runOnIdle {
            assertEquals(LifeAction.Housework(ChoreIntent.Change(row, ChoreAction.Undo, day.minusDays(1))), seen)
        }
    }

    /** 一项未知时区不能阻塞个人明细、其他计划和待处理中的拒绝。 */
    @Test fun choreUnknownZoneKeepsPointsAndAllowsDecline(): Unit {
        val day = LocalDate.parse("2026-12-28")
        val now = day.atStartOfDay().toInstant(ZoneOffset.UTC)
        val valid = Chore("ok", "mine", "整理", "UTC", 1, day.toString(), revision = 2)
        val old = valid.copy(id = "old", zone = "Unknown/City", revision = 3,
            entries = listOf(ChoreEntry(3, day.toString(), "mine", ChoreAction.Done, now.epochSecond, 2, 5, 5)))
        val invite = old.copy(id = "new", owner = "other", revision = 1, start = "", entries = emptyList(),
            pending = ChoreProposal(ChoreAction.Invite, "other", 3))
        val state = ChoreState(ready = true, online = true, rows = listOf(old, valid, invite), now = now)
        var seen: LifeAction? = null
        paired { LifeHomeScreen(LifeHomeState(preferences = LifePreferences(), chores = state), { seen = it }, {}, {}, {}) }
        node("life.all").performScrollTo().performClick()
        node("life.open.Chores").performScrollTo().performClick()
        node("chore.done.ok.2026-12-28").assertIsEnabled()
        node("chore.undo.old.2026-12-28").assertDoesNotExist()
        node("chore.points.true").assertTextContains("5 分", substring = true).performScrollTo().performClick()
        node("chore.entry.old.3").performScrollTo().assertIsDisplayed()
        node("sheet.close").performClick()
        node("life.pending").performScrollTo().performClick()
        node("chore.accept.new").assertDoesNotExist()
        node("chore.decline.new").performScrollTo().performClick()
        ui.runOnIdle { assertEquals(LifeAction.Housework(ChoreIntent.Change(invite, ChoreAction.Decline)), seen) }
    }

    /** 保留本人录入的分值，重连只在用户重新核对后发送当前版本。 */
    @Test fun choreRateSurvivesDisconnectAndRequiresNewReview(): Unit {
        val local = Chore("local", "mine", "整理", "UTC", 1, "2026-12-28")
        val shared = local.copy(id = "shared", revision = 2, points = 2)
        val newer = shared.copy(revision = 4, points = 5)
        var state by mutableStateOf(ChoreState(ready = true, online = true, rows = listOf(local, shared)))
        var seen: LifeAction? = null
        paired { LifeHomeScreen(LifeHomeState(preferences = LifePreferences(), chores = state), { seen = it }, {}, {}, {}) }
        node("life.all").performScrollTo().performClick()
        node("life.open.Chores").performScrollTo().performClick()
        menu("chore.item.menu.local", "chore.invite.local").performClick()
        node("chore.rate.local").performScrollTo().performTextReplacement("7")
        menu("chore.item.menu.shared", "chore.invite.shared").performClick()
        node("chore.rate.shared").performScrollTo().performTextReplacement("8")
        node("chore.confirm.shared").performScrollTo().performClick()
        ui.runOnIdle { state = state.copy(online = false, rows = listOf(local), problem = "请刷新") }
        node("chore.rate.shared").assertDoesNotExist()
        node("chore.rate.local").assertDoesNotExist()
        ui.runOnIdle { state = state.copy(online = true, rows = listOf(local, newer), problem = "") }
        node("chore.rate.local").assertTextContains("7")
        node("chore.rate.shared").assertTextContains("8")
        node("chore.confirm.shared").assertIsNotEnabled()
        node("chore.review.shared").performScrollTo().performClick()
        node("chore.confirm.shared").performScrollTo().performClick()
        ui.runOnIdle { assertEquals(LifeAction.Housework(ChoreIntent.Change(newer, ChoreAction.Propose, points = 8)), seen) }
    }

    /** 只有共享归档时，断线后自动切回仍可用的进行中计划。 */
    @Test fun choreArchiveFallsBackToActiveLocalWhenOffline(): Unit {
        val local = Chore("local", "mine", "整理", "UTC", 1, "2026-12-28")
        val ended = local.copy(id = "ended", revision = 3, end = "2026-12-30")
        var state by mutableStateOf(ChoreState(ready = true, online = true, rows = listOf(local, ended)))
        paired { LifeHomeScreen(LifeHomeState(preferences = LifePreferences(), chores = state), {}, {}, {}, {}) }
        node("life.all").performScrollTo().performClick()
        node("life.open.Chores").performScrollTo().performClick()
        menu("chore.menu", "chore.archive").performClick()
        node("chore.week.ended").assertExists()
        ui.runOnIdle { state = state.copy(online = false, rows = listOf(local)) }
        menu("chore.menu", "chore.archive").assertDoesNotExist()
        ui.onNode(isPopup()).performKeyInput { pressKey(Key.Back) }
        node("chore.week.local").performScrollTo().assertIsDisplayed()
    }

    /** 大字下可见的邀请从待处理直接返回原生「一起决定」流程。 */
    @Test fun lifePendingDecisionRemainsReachableWithLargeText(): Unit {
        var opened = 0
        val decision = DecisionSlots({}, {}, {}, {}, emptySet(), "调整选择") { opened++ }
        paired {
            val scale = LocalDensity.current.density
            CompositionLocalProvider(LocalDensity provides Density(scale, 1.8f), LocalDecisions provides decision) {
                LifeHomeScreen(LifeHomeState(preferences = LifePreferences()), {}, {}, {}, {})
            }
        }
        node("nav.Anniversary").assertIsDisplayed()
        node("life.pending").performScrollTo().performClick()
        node("life.invite").performClick()
        ui.runOnIdle { assertEquals(1, opened) }
        node("life.all").performScrollTo().performClick()
        node("life.order.edit").performClick()
        node("life.up.Chat").assertIsDisplayed().assertIsEnabled()
    }

    /** 菜单保留聊天引用及助手入口，页面刷新仍派发原 Intent。 */
    @Test fun anniversaryMenuAndPullToRefresh(): Unit {
        val intents = mutableListOf<DateIntent>()
        val references = mutableListOf<Pair<String, String>>()
        val assistant = mutableListOf<Pair<String, List<String>>>()
        val entry = Entry(id = "visit", title = "见面纪念", dateStr = "2026-12-25")
        val later = Entry(id = "later", title = "旅行纪念", dateStr = "2027-01-25")
        paired {
            CompositionLocalProvider(
                LocalChatLinks provides ChatLinkLauncher({}, { source, id -> references.add(source to id) }, { _, _ -> }, { _, _, _ -> }),
                LocalLifeAI provides LifeAILauncher { feature, _, ids -> assistant.add(feature to ids) },
            ) {
                AnniversaryScreen(Dates(cards = listOf(DateCard(entry, 2), DateCard(later, 33)))) { intents.add(it) }
            }
        }
        node("dates.refresh").assertHasNoClickAction()
        node("reference.anniversary.visit").assertDoesNotExist()
        menu("date.menu.visit", "reference.anniversary.visit").performClick()
        menu("date.menu.visit", "life.surprise.visit").performClick()
        menu("date.menu.visit", "life.anniversary.visit").performClick()
        menu("date.menu.later", "life.surprise.later").assertExists()
        node("life.anniversary.later").assertDoesNotExist()
        ui.onNode(isPopup()).performKeyInput { pressKey(Key.Back) }
        node("date.visit").performClick()
        node("date.form").assertExists()
        node("sheet.close").performClick()
        node("dates.list").performTouchInput { swipeDown(startY = height * .15f, endY = height * .8f, durationMillis = 350) }
        ui.runOnIdle {
            assertEquals(listOf("anniversary" to "visit"), references)
            assertEquals(listOf("surprise" to listOf("visit"), "memoir" to listOf("visit")), assistant)
            assertTrue(intents.any { it is DateIntent.Edit })
            assertEquals(1, intents.count { it == DateIntent.Refresh })
        }
    }

    @Test fun settingsReturnsToSelectedTabAndFormsStartClosed() {
        paired {
            Dashboard { tab, back, _, _, links ->
                when (tab) {
                    Tab.Home -> FluentTopBar("此刻", "异地空间站")
                    Tab.Me -> personalPage()
                    Tab.Chat -> ChatScreen(Chat(), "", false, {}, back) {}
                    Tab.Plaza -> PlazaScreen(Plaza()) {}
                    Tab.Finance -> FinanceScreen(Finance()) {}
                    Tab.Life -> LifeHomeScreen(LifeHomeState(preferences = LifePreferences()), {}, links.openAnniversary, links.openChat, links.openFinance)
                    Tab.Anniversary -> AnniversaryScreen(Dates()) {}
                    Tab.Settings -> SettingsScreen(Settings(), back) {}
                }
            }
        }
        node("nav.capsule").assertHeightIsEqualTo(61.dp)
        node("nav.Settings").assertDoesNotExist()
        node("nav.Finance").performClick().assertIsSelected()
        node("account.name").assertDoesNotExist()
        node("finance.tools").performClick()
        node("create.open").performClick()
        node("account.name").assertIsDisplayed()
        node("sheet.close").performClick()
        node("avatar").assertDoesNotExist()
        node("nav.Me").performClick()
        node("me.settings").performClick()
        node("settings.list").performScrollToNode(hasTestTag("privacy"))
        node("privacy").assertIsDisplayed()
        node("settings.back").performClick()
        node("nav.Me").assertIsSelected()
        node("nav.Life").performClick()
        node("nav.Anniversary").performClick()
        node("dates.open").performClick()
        node("date.title").assertIsDisplayed()
    }

    /** 从聊天返回此刻时，原附件与输入栏区域不应残留聊天像素。 */
    @Test fun chatToHomeClearsEditingAndDoesNotCrossFade() {
        val toolbar = Mockito.mock(TextToolbar::class.java)
        val autofill = Mockito.mock(AutofillManager::class.java)
        val chat = Chat(items = com.anki.loomi.chat.buildChatItems(listOf(Message(id = "photo", msgType = "image", mediaId = "img")), emptyList(), "mine"))
        paired {
            CompositionLocalProvider(LocalTextToolbar provides toolbar, LocalAutofillManager provides autofill) {
                Dashboard { tab, back, _, _, links ->
                    when (tab) {
                        Tab.Home -> HomeScreen(Home(), onOpenChat = links.openChat) {}
                        Tab.Me -> personalPage()
                        Tab.Chat -> ChatScreen(chat, "", false, {}, back) {}
                        Tab.Plaza -> PlazaScreen(Plaza()) {}
                        Tab.Settings, Tab.Finance, Tab.Life, Tab.Anniversary -> FluentTopBar(tab.label, "")
                    }
                }
            }
        }
        node("nav.Chat").assertDoesNotExist()
        node("home.chat").performClick()
        node("nav.capsule").assertDoesNotExist()
        node("chat.input").performClick().assertIsFocused()
        val regions = listOf("media.img", "composer").map { node(it).fetchSemanticsNode().boundsInRoot }
        Mockito.clearInvocations(toolbar, autofill)
        ui.mainClock.autoAdvance = false
        node("chat.back").performSemanticsAction(SemanticsActions.OnClick)
        ui.mainClock.advanceTimeBy(64)
        val during = ui.onRoot().captureToImage().asAndroidBitmap()
        ui.mainClock.autoAdvance = true
        node("nav.capsule").assertIsDisplayed()
        node("chat.input").assertDoesNotExist()
        Mockito.verify(toolbar, Mockito.atLeastOnce()).hide()
        Mockito.verify(autofill).cancel()
        val after = ui.onRoot().captureToImage().asAndroidBitmap()
        regions.forEach { bounds ->
            assertFalse(bounds.isEmpty)
            for (y in bounds.top.toInt() until bounds.bottom.toInt() step 3) {
                for (x in bounds.left.toInt() until bounds.right.toInt() step 3) {
                    assertEquals("切页残影 ($x, $y)", after.getPixel(x, y), during.getPixel(x, y))
                }
            }
        }
    }

    /** 用两种高反差底色模拟重叠页面，检查裸露云母与玻璃区域都不会透底。 */
    @Test fun settingsEntryIsolatesBackdropAndGlass() {
        var underlay by mutableStateOf(Color.Black)
        paired {
            Box(Modifier.fillMaxSize().background(underlay)) {
                Dashboard { tab, _, _, _, _ ->
                    if (tab == Tab.Settings) {
                        GlassSurface(Modifier.fillMaxWidth().height(120.dp)) {}
                    } else if (tab == Tab.Me) personalPage() else FluentTopBar("此刻", "")
                }
            }
        }
        node("nav.Me").performClick()
        node("me.settings").performClick()
        node("nav.capsule").assertDoesNotExist()
        fun samples(): List<Int> {
            val image = ui.onRoot().captureToImage().asAndroidBitmap()
            return listOf(image.getPixel(image.width / 2, image.height / 12),
                image.getPixel(image.width / 2, image.height / 2))
        }
        val dark = samples()
        ui.runOnIdle { underlay = Color.White }
        assertEquals(dark, samples())
    }

    @Test fun focusGateAndBubbleActions() {
        var last: ChatIntent? = null
        val state = Chat(online = true, partnerFocus = "阅读",
            items = com.anki.loomi.chat.buildChatItems(listOf(Message(id = "1", senderId = "mine", contentMd = "晚安")), emptyList(), "mine"))
        paired { ChatScreen(state, "", false, {}, {}) { last = it } }
        node("recall.1").assertDoesNotExist()
        ui.onNodeWithText("晚安").assertIsDisplayed()
        node("message.1").assertIsDisplayed().performClick()
        node("quote.1").assertIsDisplayed()
        node("recall.1").performClick()
        ui.runOnIdle { assertEquals(ChatIntent.Recall("1"), last) }
        node("dial").assertDoesNotExist()
        node("chat.more").performClick()
        node("dial").performClick()
        node("dial.true").assertIsNotEnabled()
        node("dial.urgent").performClick()
        ui.runOnIdle { assertNotEquals(ChatIntent.Pierce, last) }
        node("urgent.confirm").performClick()
        ui.runOnIdle { assertEquals(ChatIntent.Pierce, last) }
    }

    @Test fun plazaOffersMemoirInMoreAndOpensPublishingDirectly() {
        var opened = ""
        val launcher = LifeAILauncher { feature, _, _ -> opened = feature }
        paired {
            CompositionLocalProvider(LocalLifeAI provides launcher) {
                PlazaScreen(Plaza()) {}
            }
        }
        node("life.memoir").assertDoesNotExist()
        node("plaza.more").performClick()
        node("life.memoir").performClick()
        ui.runOnIdle { assertEquals("memoir", opened) }
        node("post.draft").assertDoesNotExist()
        node("post.open").performClick()
        node("post.draft").assertIsDisplayed()
    }

    /** 冷启动只命中一张照片，分页仍按完整授权列表；翻到末页才取末页的内容。 */
    @Test fun albumPagerLoadsCurrentPageAndClosesOnRemoval(): Unit = checkGallery(album = true)

    /** 同一月份的照片墙使用完整编号，不能按下载完成顺序重新排列。 */
    @Test fun photoWallPagerLoadsCurrentPageAndClosesOnRemoval(): Unit = checkGallery(album = false)

    private fun checkGallery(album: Boolean) {
        val photos = List(60) { PlazaAlbumPhoto("row$it", "album", mediaId = "image$it") }
        val posts = photos.map { PostThread(Post(id = it.id, mediaIdsJson = """["${it.mediaId}"]"""), emptyList()) }
        var state by mutableStateOf(Plaza(tab = PlazaTab.Albums,
            albums = if (album) listOf(PlazaAlbum("album")) else emptyList(),
            albumPhotos = mapOf("album" to photos), selectedAlbumId = if (album) "album" else null,
            threads = if (album) emptyList() else posts, loaded = true,
            media = mapOf("image0" to File("/fixture/photo0.bin"))))
        val requested = mutableSetOf<String>()
        paired {
            PlazaScreen(state) { if (it is PlazaIntent.VisibleMedia) requested.addAll(it.ids) }
        }
        val description = if (album) "相册照片" else "时光照片"
        ui.onNodeWithContentDescription(description, useUnmergedTree = true).performScrollTo().performClick()
        ui.onNodeWithText("1 / 60").assertExists()
        ui.runOnIdle { assertFalse("image59" in requested) }
        node("plaza.gallery.pages").performTouchInput { swipeLeft() }
        ui.onNodeWithText("2 / 60").assertExists()
        node("plaza.gallery.pages").performScrollToIndex(59)
        ui.onNodeWithText("60 / 60").assertExists()
        ui.runOnIdle {
            assertTrue("image59" in requested)
            assertFalse("image50" in requested)
            state = state.copy(media = state.media + ("image59" to File("/fixture/photo59.bin")))
        }
        ui.onNodeWithContentDescription("查看大图", useUnmergedTree = true).assertExists()
        ui.runOnIdle {
            state = if (album) state.copy(albumPhotos = mapOf("album" to photos.dropLast(1)))
                else state.copy(threads = posts.dropLast(1))
        }
        node("plaza.gallery.pages").assertDoesNotExist()
        ui.onNodeWithContentDescription("查看大图", useUnmergedTree = true).assertDoesNotExist()
    }

    /** 首次进入和长列表滚动时只请求出现在视口里的说说图片。 */
    @Test fun plazaRecoversOnlyVisibleMedia(): Unit {
        val state = Plaza(threads = List(40) { index ->
            PostThread(Post(id = "row$index", mediaIdsJson = """["photo$index"]"""), emptyList())
        })
        val requested = mutableSetOf<String>()
        paired {
            PlazaScreen(state) { if (it is PlazaIntent.VisibleMedia) requested.addAll(it.ids) }
        }
        node("plaza.list").performScrollToNode(hasTestTag("post.row0"))
        ui.runOnIdle {
            assertTrue("photo0" in requested)
            assertFalse("photo39" in requested)
        }
        node("plaza.list").performScrollToNode(hasTestTag("post.row39"))
        ui.runOnIdle { assertTrue("photo39" in requested) }
    }

    @Test fun publishViaSheetAndReact() {
        val post = Post(id = "a", contentMd = "日落")
        val reactions = listOf(Reaction(id = "b", postId = "a", depth = 4, emoji = "👏"))
        var state by mutableStateOf(Plaza(threads = listOf(PostThread(post, reactions))))
        var last: PlazaIntent? = null
        paired {
            PlazaScreen(state) {
                if (it is PlazaIntent.Draft) state = state.copy(draft = it.value)
                last = it
            }
        }
        node("post.draft").assertDoesNotExist()
        ui.onNodeWithText("日落").assertIsDisplayed()
        node("emoji.a.❤️").assertDoesNotExist()
        node("emoji.a.👏").assertIsDisplayed().performClick()
        ui.runOnIdle { assertEquals(PlazaIntent.React("a", "", "👏"), last) }
        node("post.open").performClick()
        node("post.publish").assertIsNotEnabled()
        node("post.draft").performTextInput("暮色")
        node("post.publish").performClick()
        ui.runOnIdle { assertEquals(PlazaIntent.Publish, last) }
        node("post.draft").assertDoesNotExist()
    }

    /** 同一手势在足迹地图保持展开，普通打卡抽屉仍可下滑关闭。 */
    @Test fun footprintSheetKeepsDownwardDragForMapOnly() {
        paired {
            CompositionLocalProvider(LocalInspectionMode provides true) {
                HomeScreen(Home(), onOpenChat = {}) {}
            }
        }
        val list = node("home.list")
        list.performScrollToNode(hasTestTag("places.menu"))
        node("places.menu").performClick()
        node("places.map").performClick()
        node("home.sheet").assertIsDisplayed().performTouchInput { swipeDown() }
        ui.waitForIdle()
        node("home.sheet").assertIsDisplayed()
        node("sheet.close").performClick()
        node("home.sheet").assertDoesNotExist()

        list.performScrollToNode(hasTestTag("pin.open"))
        node("pin.open").performClick()
        node("home.sheet").assertIsDisplayed().performTouchInput { swipeDown() }
        ui.waitForIdle()
        node("home.sheet").assertDoesNotExist()
    }

    /** 首页下拉刷新与位置刷新各自发送对应意图。 */
    @Test fun homePullToRefreshDispatchesPageRefresh() {
        val effects = mutableListOf<HomeIntent>()
        paired {
            HomeScreen(Home(), onOpenChat = {}) { effects.add(it) }
        }
        node("home.list").performTouchInput { swipeDown() }
        ui.runOnIdle {
            assertEquals(listOf(HomeIntent.Refresh), effects.filter {
                it == HomeIntent.Refresh || it == HomeIntent.RefreshLocation
            })
        }
    }

    @Test fun homeAndReadOnlyState() {
        ui.setContent {
            FluentGlassTheme(ThemeConfig(mode = Mode.Dark)) {
                CompositionLocalProvider(LocalInspectionMode provides true, LocalMember provides member.copy(pair = member.pair.copy(status = "cooling_off"))) {
                    HomeScreen(Home(days = 529), onOpenChat = {}) {}
                }
            }
        }
        node("partner").assertIsDisplayed()
        node("home.partner.menu").assertDoesNotExist()
        node("nudge").assertDoesNotExist()
        node("home.chat").assertIsDisplayed()
        node("daily.open").assertDoesNotExist()
    }

    @Test fun unlockedDailyQuestionQuotesToChat() {
        var quoted: QuotedQuestion? = null
        val question = com.anki.loomi.home.Question(
            "q1", "今天最想对对方说什么？", true,
            listOf(Entry("a1", authorId = "mine", content = "一直想你"), Entry("a1", authorId = "partner", content = "想你了")),
        )
        paired {
            HomeScreen(Home(questions = listOf(question)), onOpenChat = {}, onQuoteToChat = { quoted = it }) {}
        }
        ui.onNode(hasTestTag("home.list") or hasTestTag("home.master"))
            .performScrollToNode(hasTestTag("daily.menu.q1"))
        node("daily.menu.q1").performClick()
        node("daily.quote.q1").performClick()
        ui.runOnIdle {
            assertEquals("q1", quoted?.id)
            assertEquals(2, quoted?.answers?.size)
        }
    }

    /** 使用预览模式避免创建原生地图和访问瓦片，验证卡片、全屏和返回交互。 */
    @Test fun liveLocationExpandsRefreshesAndClosesWithoutCoordinates() {
        var refreshed = false
        paired {
            CompositionLocalProvider(LocalInspectionMode provides true) {
                HomeScreen(Home(), onOpenChat = {}) {
                    if (it == HomeIntent.RefreshLocation) refreshed = true
                }
            }
        }
        node("home.location").assertIsDisplayed()
        node("home.location.menu").performClick()
        node("home.location.expand").performClick()
        node("location.fullscreen").assertIsDisplayed()
        node("location.full.refresh").performClick()
        ui.runOnIdle { assertTrue(refreshed) }
        node("location.full.close").performClick()
        node("location.fullscreen").assertDoesNotExist()
    }

    @Test fun chatHeaderShowsBothSidesAndQuickNudgeButton() {
        val mine = Presence(locationMode = "precise", sampledAt = now(),
            latitude = 31.0, longitude = 121.0, city = "上海", weatherSummary = "晴", tempC = 12.2)
        val partner = Presence(locationMode = "precise", sampledAt = now(),
            latitude = 31.0, longitude = 121.0, city = "杭州", weatherSummary = "小雨", tempC = 15.4)
        var last: ChatIntent? = null
        paired {
            ChatScreen(Chat(myPresence = mine, partnerPresence = partner)) { last = it }
        }
        node("chat.locationStrip").assertExists()
        ui.onNodeWithText("我 · 上海 晴 12°").assertExists()
        ui.onNodeWithText("TA · 杭州 小雨 15°").assertExists()
        ui.onNodeWithText("相距约 0 米").assertExists()
        node("nudge.chat").assertDoesNotExist()
        node("chat.tools.open").performClick()
        node("nudge.chat").performClick()
        ui.runOnIdle { assertEquals(ChatIntent.Nudge, last) }
    }

    /** 工具、表情和全屏格式入口可达，发送后收起工具面板。 */
    @Test fun chatToolsSwitchTabsFormatDraftAndCloseOnSend() {
        var draft by mutableStateOf("草稿")
        val events = mutableListOf<ChatIntent>()
        paired {
            ChatScreen(Chat(), draft = draft) {
                if (it is ChatIntent.Type) draft = it.text
                events.add(it)
            }
        }
        node("emoji.open").assertDoesNotExist()
        node("md.bold").assertDoesNotExist()
        node("chat.tools.open").performClick()
        node("cam.video").assertIsDisplayed()
        node("emoji.open").performClick().assertIsSelected()
        node("attach").assertDoesNotExist()
        ui.onNodeWithText("🥰").performClick()
        node("chat.input").assertTextContains("草稿🥰")
        node("messages").performTouchInput { click() }
        node("chat.tools.panel").assertDoesNotExist()
        node("chat.tools.open").performClick()
        node("chat.tools.tab").assertIsSelected()
        node("chat.expand").performClick()
        node("md.bold").performClick()
        node("fullscreen.input").assertTextContains("草稿🥰**粗体**")
        node("chat.collapse").performClick()
        node("chat.tools.open").performClick()
        node("chat.send").performClick()
        node("chat.tools.panel").assertDoesNotExist()
        ui.runOnIdle { assertEquals(1, events.filterIsInstance<ChatIntent.Send>().size) }
    }

    @Test fun questionQuoteCardJumpsBackAndComposerCanCancel() {
        val question = QuotedQuestion(
            "q1", "今天最想对对方说什么？",
            listOf(QuotedAnswer("mine", "一直想你"), QuotedAnswer("partner", "想你了")),
        )
        val rows = listOf(Message(
            id = "m1", senderId = "partner", clientMsgId = "c1", seq = 1, msgType = "quote",
            contentMd = "我也想你", createdAt = 1797336000L,
            quoteQuestionId = "q1", quoteQuestionTitle = question.title,
            quoteQuestionAnswersJson = encodeQuotedAnswers(question.answers),
        ))
        val state = Chat(
            items = com.anki.loomi.chat.buildChatItems(rows, emptyList(), "mine"),
            quoteQuestion = question,
        )
        var clicked = ""
        var last: ChatIntent? = null
        paired {
            ChatScreen(state, onOpenDailyQuestion = { clicked = it }) { last = it }
        }
        node("msg.quoteQuestion.q1").assertExists().performClick()
        ui.runOnIdle { assertEquals("q1", clicked) }
        node("composer.quoteQuestion").assertExists()
        node("quote.question.cancel").performClick()
        ui.runOnIdle { assertEquals(ChatIntent.QuoteQuestion(null), last) }
    }

    @Test fun plazaPostMenuQuotesToChat() {
        val post = Post(
            id = "a", authorId = "mine", title = "周末计划",
            contentMd = "# 标题\n**一起**去看海 [攻略](https://example.org)\n![图](loomi://media/pic-1)",
            mediaIdsJson = """["grid-1"]""",
        )
        val state = Plaza(threads = listOf(PostThread(post, emptyList())))
        var quoted: QuotedPost? = null
        paired {
            PlazaScreen(state, onReplyToChat = { quoted = it }) {}
        }
        ui.onNode(hasTestTag("plaza.list") or hasTestTag("plaza.master"))
            .performScrollToNode(hasTestTag("post.menu.a"))
        node("post.menu.a").performClick()
        ui.onNodeWithText("回复到聊天").performClick()
        ui.runOnIdle {
            assertEquals("a", quoted?.id)
            assertEquals("mine", quoted?.authorId)
            assertEquals("周末计划", quoted?.title)
            assertEquals("标题 一起去看海 攻略", quoted?.excerpt)
            assertEquals("grid-1", quoted?.mediaId)
        }
    }

    @Test fun financeLongPressQuotesTransactionToChat() {
        val account = Account(id = "a", name = "零花钱", currency = "CNY", ownerUserId = "mine", poolType = "personal", balanceCents = 10000)
        val target = Account(id = "b", name = "储蓄", currency = "CNY", ownerUserId = "mine", poolType = "personal")
        val tx = Transaction(
            id = "t1", accountId = "a", toAccountId = "b", operatorId = "mine", txType = "transfer",
            amountCents = 1234, category = "存款", note = " 每月 ", receiptMediaId = "rcpt", occurredAt = 1797385000,
        )
        val state = Finance(accounts = listOf(account, target), transactions = listOf(tx))
        var quoted: QuotedTransaction? = null
        paired {
            FinanceScreen(state, onQuoteToChat = { quoted = it }) {}
        }
        ui.onNode(hasTestTag("finance.list") or hasTestTag("finance.master"))
            .performScrollToNode(hasTestTag("tx.t1"))
        node("tx.t1").performTouchInput { longClick() }
        ui.onNodeWithText("引用到聊天").performClick()
        ui.runOnIdle {
            assertEquals("t1", quoted?.id)
            assertEquals("transfer", quoted?.txType)
            assertEquals(1234L, quoted?.amountCents)
            assertEquals("CNY", quoted?.currency)
            assertEquals("零花钱", quoted?.accountName)
            assertEquals("储蓄", quoted?.toAccountName)
            assertEquals("每月", quoted?.note)
            assertEquals("rcpt", quoted?.receiptMediaId)
        }
    }

    @Test fun plazaTargetPositionsPostAndConsumes() {
        val first = Post(id = "a", authorId = "partner", contentMd = "另一条", createdAt = 1797336000)
        val target = Post(id = "b", authorId = "mine", contentMd = "目标说说", createdAt = 1797336001)
        var consumed = false
        paired {
            PlazaScreen(
                Plaza(threads = listOf(PostThread(first, emptyList()), PostThread(target, emptyList())), loaded = true),
                targetPostId = "b", targetPostTick = 1,
                onPostTargetConsumed = { consumed = true },
            ) {}
        }
        ui.waitUntil(5000) { consumed }
        node("post.menu.b").assertIsDisplayed()
    }

    @Test fun financeTargetPositionsTransactionAndConsumes() {
        val account = Account(id = "a", name = "日常", currency = "CNY", ownerUserId = "mine", poolType = "personal")
        val first = Transaction(id = "t0", accountId = "a", operatorId = "mine", txType = "income",
            amountCents = 100, category = "红包", occurredAt = 1797336000)
        val target = Transaction(id = "t1", accountId = "a", operatorId = "mine", txType = "expense",
            amountCents = 200, category = "餐饮", occurredAt = 1797336001)
        var consumed = false
        paired {
            FinanceScreen(
                Finance(accounts = listOf(account), transactions = listOf(first, target), loaded = true),
                targetTransactionId = "t1", targetTransactionTick = 1,
                onTransactionTargetConsumed = { consumed = true },
            ) {}
        }
        ui.waitUntil(5000) { consumed }
        node("tx.t1").assertIsDisplayed()
    }

    @Test fun financeReceiptClickStillWorksInsideLongPressRow() {
        val account = Account(id = "a", name = "日常", currency = "CNY", ownerUserId = "mine", poolType = "personal")
        val tx = Transaction(
            id = "t1", accountId = "a", operatorId = "mine", txType = "expense",
            amountCents = 200, category = "餐饮", receiptMediaId = "rcpt", occurredAt = 1797336001,
        )
        var last: FinanceIntent? = null
        paired {
            FinanceScreen(Finance(accounts = listOf(account), transactions = listOf(tx))) { last = it }
        }
        ui.onNode(hasTestTag("finance.list") or hasTestTag("finance.master"))
            .performScrollToNode(hasTestTag("tx.t1"))
        node("tx.receipt.t1").assertDoesNotExist()
        node("tx.menu.t1").performClick()
        node("tx.receipt.t1").performClick()
        ui.runOnIdle {
            assertEquals(FinanceIntent.OpenReceipt("rcpt"), last)
            last = null
        }
        node("tx.t1").performClick()
        node("tx.detail.receipt").performClick()
        ui.runOnIdle { assertEquals(FinanceIntent.OpenReceipt("rcpt"), last) }
    }

    @Test fun postQuoteCardJumpsBackAndComposerCanCancel() {
        val post = QuotedPost("p1", "partner", "周末计划", "一起去看海", "m1")
        val rows = listOf(Message(
            id = "m1", senderId = "partner", clientMsgId = "c1", seq = 1, msgType = "quote",
            contentMd = "好呀", createdAt = 1797336000L,
            quotePostId = "p1", quotePostAuthorId = "partner", quotePostTitle = post.title,
            quotePostExcerpt = post.excerpt, quotePostMediaId = post.mediaId,
        ))
        val state = Chat(
            items = com.anki.loomi.chat.buildChatItems(rows, emptyList(), "mine"),
            quotePost = post,
        )
        var clicked = ""
        var last: ChatIntent? = null
        paired {
            ChatScreen(state, onOpenPlazaPost = { clicked = it }) { last = it }
        }
        node("msg.quotePost.p1").assertExists().performClick()
        ui.runOnIdle { assertEquals("p1", clicked) }
        node("composer.quotePost").assertExists()
        node("quote.post.cancel").performClick()
        ui.runOnIdle { assertEquals(ChatIntent.QuotePost(null), last) }
    }

    @Test fun transactionQuoteCardJumpsBackAndComposerCanCancel() {
        val tx = QuotedTransaction(
            id = "t1", txType = "expense", category = "餐饮", amountCents = 1234, currency = "CNY",
            accountName = "零花钱", operatorId = "partner", note = "火锅",
            occurredAt = 1797385000, receiptMediaId = "rcpt",
        )
        val rows = listOf(Message(
            id = "m1", senderId = "partner", clientMsgId = "c1", seq = 1, msgType = "quote",
            contentMd = "少吃点辣", createdAt = 1797336000L,
            quoteTxId = "t1", quoteTxType = "expense", quoteTxCategory = "餐饮",
            quoteTxAmountCents = 1234, quoteTxCurrency = "CNY", quoteTxAccountName = "零花钱",
            quoteTxOperatorId = "partner", quoteTxNote = "火锅", quoteTxOccurredAt = 1797385000,
            quoteTxReceiptMediaId = "rcpt",
        ))
        val state = Chat(
            items = com.anki.loomi.chat.buildChatItems(rows, emptyList(), "mine"),
            quoteTx = tx,
        )
        var clicked = ""
        var last: ChatIntent? = null
        paired {
            ChatScreen(state, onOpenFinanceTransaction = { clicked = it }) { last = it }
        }
        node("msg.quoteTx.t1").assertExists().performClick()
        ui.runOnIdle { assertEquals("t1", clicked) }
        node("composer.quoteTx").assertExists()
        node("quote.tx.cancel").performClick()
        ui.runOnIdle { assertEquals(ChatIntent.QuoteTransaction(null), last) }
    }

    @Test
    @Config(qualifiers = "w1024dp-h768dp-land")
    fun tabletRailAndDetail() {
        val data = Finance(accounts = listOf(
            Account(id = "a", name = "日常", currency = "CNY", ownerUserId = "mine", poolType = "personal", balanceCents = 118800),
            Account(id = "b", name = "旅行", currency = "CNY", poolType = "shared", balanceCents = 850000)
        ))
        paired {
            Dashboard { tab, back, _, _, links ->
                if (tab == Tab.Settings) SettingsScreen(Settings(), back) {}
                else if (tab == Tab.Me) personalPage()
                else if (tab == Tab.Life) LifeHomeScreen(LifeHomeState(preferences = LifePreferences()), {}, links.openAnniversary, links.openChat, links.openFinance)
                else if (tab == Tab.Finance) FinanceScreen(data) {} else FluentTopBar("此刻", "异地空间站")
            }
        }
        node("nav.rail").assertIsDisplayed().assertWidthIsEqualTo(80.dp)
        node("nav.Life").performClick()
        node("life.master").assertIsDisplayed()
        node("life.detail").assertIsDisplayed()
        node("nav.Anniversary").assertIsDisplayed()
        node("nav.Finance").performClick()
        node("nav.capsule").assertDoesNotExist()
        node("finance.master").assertIsDisplayed()
        node("finance.detail").assertIsDisplayed()
        node("rail.avatar").assertDoesNotExist()
        node("nav.Settings").assertDoesNotExist()
        node("nav.Me").performClick()
        node("me.settings").performClick()
        node("settings.back").performClick()
        node("nav.Me").assertIsSelected()
        node("nav.Finance").performClick()
        node("edit.a").performClick()
        node("amount").assertIsDisplayed()
    }

    @Test fun callControlsDispatchWithoutStartingMedia() {
        var action = ""
        paired {
            CallStage(Call(Phase.Connected, video = true),
                end = { action = "end" }, mute = { action = "mute" }, speaker = { action = "speaker" },
                switch = { action = "switch" }, accept = {}, video = {})
        }
        node("call.pip").assertIsDisplayed()
        listOf("mute", "speaker", "switch", "end").forEach { id ->
            node("call.$id").performClick()
            ui.runOnIdle { assertEquals(id, action) }
        }
    }
}
