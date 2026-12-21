package com.anki.loomi.anniversary

import com.anki.loomi.model.*
import com.anki.loomi.sync.changesTo
import com.anki.loomi.network.Api
import com.anki.loomi.network.Envelope
import android.net.Uri
import com.anki.loomi.sync.Exchange
import com.anki.loomi.sync.Sync
import com.anki.loomi.sync.TodoStore
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.*
import java.time.LocalDate
import java.time.ZoneId
import org.junit.Assert.*
import org.junit.Test
import org.mockito.Mockito.*

/** 假服务模拟离线、冲突与旧版，未接受前不出现在个人安排。 */
@OptIn(ExperimentalCoroutinesApi::class)
class TodoControllerTest {
    /** 待确认和他人认领不占用本人安排，今日与七日窗口按本地时区。 */
    @Test fun upcomingRespectsConsentAndZone(): Unit {
        val today = LocalDate.of(2026, 12, 18)
        val task = Todo("见面", date = "2026-12-17", time = "18:00", zone = "UTC")
        val invitation = TodoItem("a", "other", 2, task, requestedBy = "other")
        val assigned = invitation.copy(requestedBy = "", assignee = "me")
        val remote = assigned.copy(owner = "me", assignee = "other")
        val items = listOf(invitation, assigned, remote, assigned.copy(task = task.complete()),
            assigned.copy(task = task.copy(date = "2026-12-25")))
        val s = TodoState(rows = items)
        assertEquals(listOf(invitation), s.inbox("me"))
        assertEquals(listOf(AgendaDate(today, "待办 · 02:00  见面")), s.upcoming("me", today, ZoneId.of("Asia/Shanghai")))
    }

    /** 文件解密还在队列时关闭面板，不能把解密内容回填到下一次打开。 */
    @Test fun dismissStopsDocumentReadAndClearsPassword(): Unit = runTest {
        val member = Membership("me", Couple("pair", status = "active", partnerId = "other"))
        val api = mock(Api::class.java)
        val sync = mock(Sync::class.java)
        `when`(sync.purchaseChanges).thenReturn(MutableStateFlow(0L))
        `when`(sync.member).thenReturn(MutableStateFlow(member))
        `when`(sync.editTodos(eq(member.key) ?: "", eq("sid") ?: "", anyEdit())).thenReturn(TodoStore())
        `when`(api.events).thenReturn(MutableSharedFlow<Envelope>())
        `when`(api.cardOnline).thenReturn(MutableStateFlow(false))
        val uri = mock(Uri::class.java)
        val password = messageKey().toCharArray()
        `when`(sync.readExchange(uri, password)).thenReturn(Exchange(listOf(Todo("选中")), emptyList()))
        var state = TodoState()
        val controller = TodoController(api, sync, StandardTestDispatcher(testScheduler), { state }, { state = state.it() },
            {}, {}, { backgroundScope.launch(block = it) })
        controller.start("sid")
        runCurrent()
        controller.dispatch(TodoIntent.File(uri, password, null))
        controller.dispatch(TodoIntent.Dismiss)
        runCurrent()
        assertNull(state.preview)
        assertFalse(state.busy)
        assertTrue(password.all { it.code == 0 })
        controller.stop()
    }

    @Test fun conflictRequiresFreshChoiceAndDisconnectClearsShared(): Unit = runTest {
        val member = Membership("me", Couple("pair", status = "active", partnerId = "other"))
        val api = mock(Api::class.java)
        val sync = mock(Sync::class.java)
        val online = MutableStateFlow(true)
        val local = TodoItem("local", "me", 0, Todo("个人"))
        val step = Todo("带伞")
        val remote = TodoItem("shared", "other", 1, step, requestedBy = "other")
        val updated = remote.copy(revision = 2, task = step.copy(title = "改了"))
        `when`(sync.purchaseChanges).thenReturn(MutableStateFlow(0L))
        `when`(sync.member).thenReturn(MutableStateFlow(member))
        `when`(sync.editTodos(eq(member.key) ?: "", eq("sid") ?: "", anyEdit())).thenReturn(TodoStore(listOf(local)))
        `when`(api.events).thenReturn(MutableSharedFlow<Envelope>())
        `when`(api.cardOnline).thenReturn(online)
        `when`(api.todos("sid")).thenReturn(TodoBook("pair", listOf(remote)), TodoBook("pair", listOf(updated)))
        val edit = TodoIntent.Save(remote, step.complete(), 0)
        val change = TodoChange("pair", remote.id, 1, TodoAction.Save, edit.task)
        `when`(api.changeTodo(change, "sid")).thenAnswer { throw RequestFailure(409, "") }
        var state = TodoState()
        val controller = TodoController(api, sync, StandardTestDispatcher(testScheduler), { state }, { state = state.it() },
            {}, {}, { backgroundScope.launch(block = it) })
        controller.start("sid")
        runCurrent()
        assertTrue(state.online)
        controller.dispatch(edit)
        runCurrent()
        assertEquals(TodoIntent.Save(updated, updated.task.complete(), 0), state.conflict)
        assertTrue(state.rows.contains(updated))
        online.value = false
        runCurrent()
        assertNull(state.conflict)
        assertEquals(listOf(local), state.rows)
        `when`(api.todos("sid")).thenAnswer { throw RequestFailure(404, "") }
        online.value = true
        runCurrent()
        assertFalse(state.online)
        controller.dispatch(TodoIntent.Change(local, TodoAction.Save))
        runCurrent()
        verify(api, never()).changeTodo(TodoChange("pair", local.id, 0, TodoAction.Save, local.task), "sid")
        controller.stop()
    }

    /** 409 后第一次刷新失败，第二次返回旧版本，第三次才拿到另一方写入的版本。 */
    @Test fun staleRefreshDoesNotExposeChoicesOrLoseMyInput(): Unit = runTest {
        val member = Membership("me", Couple("pair", status = "active", partnerId = "other"))
        val api = mock(Api::class.java)
        val sync = mock(Sync::class.java)
        `when`(sync.purchaseChanges).thenReturn(MutableStateFlow(0L))
        `when`(sync.member).thenReturn(MutableStateFlow(member))
        `when`(sync.editTodos(eq(member.key) ?: "", eq("sid") ?: "", anyEdit())).thenReturn(TodoStore())
        `when`(api.events).thenReturn(MutableSharedFlow<Envelope>())
        `when`(api.cardOnline).thenReturn(MutableStateFlow(true))
        val row = TodoItem("a", "other", 1, Todo("共享标题"), requestedBy = "other")
        val changed = row.copy(revision = 2, task = Todo("另一方修改"))
        val edit = TodoIntent.Save(row, Todo("我的输入"), 0, TodoFormChanges(row.task.title.changesTo("我的输入"), null))
        val change = TodoChange("pair", row.id, 1, TodoAction.Save, edit.task)
        `when`(api.changeTodo(change, "sid")).thenAnswer { throw RequestFailure(409, "") }
        val old = TodoBook("pair", listOf(row))
        `when`(api.todos("sid")).thenReturn(old).thenAnswer { throw RequestFailure(503, "") }
            .thenReturn(old, TodoBook("pair", listOf(changed)), TodoBook("pair", emptyList()))
        var state = TodoState()
        var misleading = false
        val controller = TodoController(api, sync, StandardTestDispatcher(testScheduler), { state }, {
            state = state.it()
            if (state.conflict != null && changed !in state.rows) misleading = true
        }, {}, {}, { backgroundScope.launch(block = it) })
        controller.start("sid")
        runCurrent()
        controller.dispatch(edit)
        runCurrent()
        assertFalse(misleading)
        assertFalse(state.online)
        assertNull(state.conflict)
        controller.dispatch(TodoIntent.Refresh)
        runCurrent()
        assertNull(state.conflict)
        controller.dispatch(TodoIntent.Refresh)
        runCurrent()
        assertEquals(edit.task, state.conflict?.task)
        assertTrue(changed in state.rows)
        controller.dispatch(TodoIntent.Refresh)
        runCurrent()
        assertNull(state.conflict)
        controller.stop()
    }

    /** 多处输入之间的受限原文必须来自重新授权的版本。 */
    @Test fun twoEditsDoNotRestoreOldMiddleAfterRevocation(): Unit {
        val original = "第一行\n受限事项\n最后一行"
        val change = original.changesTo("新第一行\n受限事项\n最后一行。")
        assertEquals("新第一行\n最新事项\n最后一行。", change?.applyTo("第一行\n最新事项\n最后一行"))
    }

    /** 开头插入与末尾相同的文字，不能把已撤回的全文当成本人输入。 */
    @Test fun repeatedPrefixIsAnInsertionNotTheOldTitle(): Unit {
        val source = "甲乙丙丁"
        val edit = requireNotNull(source.changesTo("丙丁甲乙丙丁"))
        assertEquals("丙丁甲乙丙丁", edit.applyTo(source))
        assertEquals("丙丁新版本", edit.applyTo("新版本"))
        val removed = requireNotNull(source.changesTo("丙丁"))
        assertEquals("丙丁", removed.applyTo(source))
        assertEquals("新版本", removed.applyTo("新版本"))
    }

    /** 无稳定子任务标识时，冲突预览不依据旧序号打勾。 */
    @Test fun insertedStepCannotReceivePriorCheckbox(): Unit {
        val previous = TodoStep("原有")
        val before = TodoItem("a", "other", 1, Todo("出门", listOf(previous)))
        val myChange = TodoIntent.Save(before, before.task.copy(steps = listOf(previous.copy(done = true))), 0)
        val latest = before.copy(revision = 2, task = before.task.copy(steps = listOf(TodoStep("新增"), previous)))
        assertEquals(latest.task.steps, TodoRetry(myChange).preview(latest).task.steps)
    }

    /** 完成进入下期是整期重置，不按旧子任务位置套用勾选。 */
    @Test fun nextOccurrenceDoesNotRequireTogglingAnyStep(): Unit {
        val initial = Todo("每周", listOf(TodoStep("收拾", true)), "2027-02-01", "08:00", "UTC", Rhythm.Weekly)
        val before = TodoItem("a", "other", 1, initial)
        val retry = TodoRetry(TodoIntent.Save(before, initial.complete(), 0))
        val latest = before.copy(revision = 2, task = initial.copy(steps = listOf(TodoStep("收拾"))))
        assertFalse(retry.reselect)
        assertEquals(latest.task.complete(), retry.preview(latest).task)
        val inserted = latest.copy(task = initial.copy(steps = listOf(TodoStep("新增", true), TodoStep("收拾"))))
        assertEquals(inserted.task.complete(), retry.preview(inserted).task)
        val advanced = before.copy(revision = 2, task = initial.complete().copy(steps = listOf(TodoStep("下期", true))))
        assertEquals(advanced.task, retry.preview(advanced).task)
        assertTrue(TodoRetry(TodoIntent.Save(before, latest.task, 0)).reselect)
    }

    /** 直接关闭核对弹层后，同一宿主仍须反映已预留的本机商品。 */
    @Test fun reservationRefreshesWithoutReturningThroughCheckoutBackButton(): Unit = runTest {
        val member = Membership("me", Couple("pair", status = "active", partnerId = "other"))
        val row = TodoItem("a", member.uid, 0, Todo("米", shopping = Product("食材", "1", "袋")))
        val bought = row.copy(task = row.task.copy(done = true), order = "o")
        val api = mock(Api::class.java)
        val sync = mock(Sync::class.java)
        val changes = MutableStateFlow(0L)
        `when`(sync.purchaseChanges).thenReturn(changes)
        `when`(sync.member).thenReturn(MutableStateFlow(member))
        var data = TodoStore(listOf(row))
        `when`(sync.editTodos(eq(member.key) ?: "", eq("sid") ?: "", anyEdit())).thenAnswer { data }
        `when`(api.events).thenReturn(MutableSharedFlow<Envelope>())
        `when`(api.cardOnline).thenReturn(MutableStateFlow(false))
        var state = TodoState()
        val controller = TodoController(api, sync, StandardTestDispatcher(testScheduler), { state }, { state = state.it() },
            {}, {}, { backgroundScope.launch(block = it) })
        controller.start("sid")
        runCurrent()
        assertEquals(listOf(row), state.rows)
        data = TodoStore(listOf(bought))
        changes.value++
        runCurrent()
        assertEquals(listOf(bought), state.rows)
        controller.stop()
    }

    private fun anyEdit(): (TodoStore) -> TodoStore = any<(TodoStore) -> TodoStore>() ?: { it }
}
