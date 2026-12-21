package com.anki.loomi

import android.app.Application
import androidx.lifecycle.ViewModelStore
import com.anki.loomi.finance.FinanceViewModel
import com.anki.loomi.finance.Intent as Ledger
import kotlin.coroutines.Continuation
import kotlin.coroutines.intrinsics.COROUTINE_SUSPENDED
import kotlin.coroutines.resume
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.resetMain
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.setMain
import androidx.room.Room
import com.anki.loomi.database.*
import com.anki.loomi.finance.ChatBillAdapter
import com.anki.loomi.model.*
import com.anki.loomi.network.Api
import com.anki.loomi.sync.*
import kotlinx.serialization.json.*
import kotlinx.serialization.encodeToString
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.mockito.Mockito.verify
import org.mockito.Mockito.never
import org.mockito.Mockito.times
import org.mockito.Mockito.`when`
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

/** 使用真实 SQLCipher 表结构和四类领域存储，网络仅模拟授权及撤回响应。 */
@OptIn(ExperimentalCoroutinesApi::class)
@SQLiteMode(SQLiteMode.Mode.NATIVE)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ChatCreationStoreTest {
    /** 放弃后收到同版本回执，不能把本人已放弃的日程提醒写进本机。 */
    @Test fun discardBeforeMatchedCalendarReceiptDoesNotChangeReminder(): Unit = database {
        val previous = PersonalPlan(updated, 45)
        sync.editCalendar(member.key, "sid") { listOf(previous) }
        lateinit var reply: Continuation<CalendarBook>
        `when`(api.calendar("sid")).thenAnswer { call ->
            @Suppress("UNCHECKED_CAST")
            reply = call.rawArguments.last() as Continuation<CalendarBook>
            COROUTINE_SUSPENDED
        }
        sync.edits.submit(member.key, "sid", edit)
        val flush = async { sync.edits.flush(member.key, "sid") }
        runCurrent()
        sync.edits.resolve(member.key, "sid", edit, EditChoice.Discard)
        reply.resume(response)
        flush.await()
        assertEquals(listOf(previous), sync.editCalendar(member.key, "sid") { it })
        assertTrue(sync.edits.rows(member.key, "sid").isEmpty())
        verify(api, never()).changeCalendar(request, "sid")
    }

    /** 已经同步的共享待办也必须保留放弃前的本机提醒配置。 */
    @Test fun discardBeforeMatchedTaskReceiptDoesNotChangeReminder(): Unit = database {
        val before = TodoItem("t", "me", 1, Todo("待办", date = "2099-12-20", time = "23:00", zone = "UTC"))
        val next = before.copy(revision = 2, task = before.task.copy(title = "修改"))
        val body = taskEdit(before, next.task, before.task.title.changesTo(next.task.title), null)
        val change = LifeEdit(body, 15)
        val previous = mapOf("t" to TodoAlarm(45, "previous"))
        sync.editTodos(member.key, "sid") { it.copy(alarms = previous) }
        lateinit var reply: Continuation<TodoBook>
        `when`(api.todos("sid")).thenAnswer { call ->
            @Suppress("UNCHECKED_CAST")
            reply = call.rawArguments.last() as Continuation<TodoBook>
            COROUTINE_SUSPENDED
        }
        sync.edits.submit(member.key, "sid", change)
        val flush = async { sync.edits.flush(member.key, "sid") }
        runCurrent()
        sync.edits.resolve(member.key, "sid", change, EditChoice.Discard)
        reply.resume(TodoBook("pair", listOf(next)))
        flush.await()
        assertEquals(previous, sync.editTodos(member.key, "sid") { it }.alarms)
        assertTrue(sync.edits.rows(member.key, "sid").isEmpty())
        verify(api, never()).changeTodo(TodoChange("pair", "t", 1, TodoAction.Save, next.task), "sid")
    }
    /** A 的回执挂起，B 仍可放弃且不能从批次旧快照继续投递。 */
    @Test fun discardBeforeDispatchWhileEarlierReceiptBlocked(): Unit = database {
        val other = event.copy(id = "second")
        val second = LifeEdit(EventEdit(other, updated.plan), 0)
        val book = CalendarBook("pair", listOf(event, other))
        sync.editCalendar(member.key, "sid") { book.items.map { PersonalPlan(it) } }
        `when`(api.calendar("sid")).thenReturn(book)
        lateinit var reply: Continuation<CalendarBook>
        `when`(api.changeCalendar(request, "sid")).thenAnswer { call ->
            @Suppress("UNCHECKED_CAST")
            reply = call.rawArguments.last() as Continuation<CalendarBook>
            COROUTINE_SUSPENDED
        }
        sync.edits.submit(member.key, "sid", edit)
        sync.edits.submit(member.key, "sid", second)
        val flush = async { sync.edits.flush(member.key, "sid") }
        runCurrent()
        val discard = async { sync.edits.resolve(member.key, "sid", second, EditChoice.Discard) }
        runCurrent()
        val removed = discard.isCompleted
        reply.resume(response)
        flush.await()
        discard.await()
        verify(api, never()).changeCalendar(request.copy(id = other.id), "sid")
        assertTrue(removed)
        assertTrue(sync.edits.rows(member.key, "sid").isEmpty())
    }

    /** 核对期间放弃同一笔，读取完成也不再发起写入。 */
    @Test fun discardBeforeDispatchDuringVersionLookup(): Unit = database {
        lateinit var reply: Continuation<CalendarBook>
        `when`(api.calendar("sid")).thenAnswer { call ->
            @Suppress("UNCHECKED_CAST")
            reply = call.rawArguments.last() as Continuation<CalendarBook>
            COROUTINE_SUSPENDED
        }
        sync.edits.submit(member.key, "sid", edit)
        val flush = async { sync.edits.flush(member.key, "sid") }
        runCurrent()
        val discard = async { sync.edits.resolve(member.key, "sid", edit, EditChoice.Discard) }
        runCurrent()
        reply.resume(CalendarBook("pair", listOf(event)))
        flush.await()
        discard.await()
        verify(api, never()).changeCalendar(request, "sid")
        assertTrue(sync.edits.rows(member.key, "sid").isEmpty())
    }

    /** 另一端的删除已在本机生效，迟到回执不恢复日程或提醒。 */
    @Test fun lateCalendarReceiptCannotRestoreRemovedSchedule(): Unit = database {
        sync.editCalendar(member.key, "sid") { listOf(PersonalPlan(event)) }
        `when`(api.calendar("sid")).thenReturn(CalendarBook("pair", listOf(event)))
        lateinit var reply: Continuation<CalendarBook>
        `when`(api.changeCalendar(request, "sid")).thenAnswer { call ->
            @Suppress("UNCHECKED_CAST")
            reply = call.rawArguments.last() as Continuation<CalendarBook>
            COROUTINE_SUSPENDED
        }
        sync.edits.submit(member.key, "sid", edit)
        val flush = async { sync.edits.flush(member.key, "sid") }
        runCurrent()
        sync.editCalendar(member.key, "sid") { emptyList() }
        reply.resume(response)
        flush.await()
        assertTrue(sync.editCalendar(member.key, "sid") { it }.isEmpty())
        assertEquals(EditState.Removed, sync.edits.rows(member.key, "sid").single().state)
    }
    /** 重新联网只消费明确提交。过期停到本人确认，旧弹层重复确认也只完成一次。 */
    @Test fun reconnectAndExpiredConfirmation(): Unit = database {
        val past = event.copy(plan = plan.copy(date = "2001-01-01"))
        val mine = updated.copy(plan = updated.plan.copy(date = "2001-01-01"))
        sync.editCalendar(member.key, "sid") { listOf(PersonalPlan(past)) }
        val submitted = LifeEdit(EventEdit(past, mine.plan), 0)
        val change = request.copy(plan = mine.plan)
        val online = MutableStateFlow(false)
        `when`(api.cardOnline).thenReturn(online)
        `when`(api.calendar("sid")).thenReturn(CalendarBook("pair", listOf(past)))
        `when`(api.changeCalendar(change, "sid")).thenReturn(CalendarBook("pair", listOf(mine)))
        val watch = backgroundScope.launch { sync.edits.watch(member.key, "sid") }
        sync.edits.submit(member.key, "sid", submitted)
        runCurrent()
        verify(api, never()).calendar("sid")
        repeat(2) {
            online.value = true
            runCurrent()
            online.value = false
            runCurrent()
        }
        val pending = sync.edits.rows(member.key, "sid").single()
        assertEquals(EditState.Expired, pending.state)
        verify(api, never()).changeCalendar(change, "sid")
        online.value = true
        runCurrent()
        repeat(2) { sync.edits.resolve(member.key, "sid", pending, EditChoice.Retry) }
        runCurrent()
        verify(api, times(1)).changeCalendar(change, "sid")
        assertTrue(sync.edits.rows(member.key, "sid").isEmpty())
        watch.cancel()
        runCurrent()
    }

    /** 同条编辑不能覆盖未确认的修改。配对切换后不允许旧请求落库。 */
    @Test fun secondSaveAndSessionSwitchDuringRead(): Unit = database {
        sync.edits.submit(member.key, "sid", edit)
        rejected { sync.edits.submit(member.key, "sid", edit.copy(token = "other")) }
        `when`(api.calendar("sid")).thenAnswer {
            auth.value = auth.value!!.copy(sessionId = "new")
            CalendarBook("pair", listOf(event))
        }
        rejected { sync.edits.flush(member.key, "sid") }
        verify(api, never()).changeCalendar(request, "sid")
        assertEquals(edit.token, sync.edits.rows(member.key, "new").single().token)
    }

    /** 首次全量、重复补拉、另一端撤回后即使读到旧页也不可复活。 */
    @Test fun twoDevicesHistoryDeduplicationAndRecall(): Unit = database {
        val other = Message("third", "pair", "other", "third-client", 3, "text", "新消息")
        `when`(api.history(0)).thenReturn(listOf(row, other), listOf(row, other.copy(recalledAt = 6)), listOf(row, other))
        repeat(3) { sync.catchUp(member, full = true) }
        val timeline = sync.timeline()
        assertEquals(3L, timeline.last(member.key))
        assertEquals(6L, codec.decodeFromString<Message>(timeline.storedPayload(member.key, 3)!!).recalledAt)
    }
    private val plan = Plan("夜班", "2099-12-20", "23:00", "02:00", "UTC")
    private val event = CalendarItem("one", "me", 3, PlanStatus.Private, plan)
    private val updated = event.copy(revision = 4, plan = plan.copy(title = "日程修改"))
    private val edit = LifeEdit(EventEdit(event, updated.plan), 15)
    private val request = CalendarChange("pair", "one", 3, PlanAction.Save, updated.plan)
    private val response = CalendarBook("pair", listOf(updated))

    /** 模拟原进程退出，两个联网通知和另一设备已完成同一修改。 */
    @Test fun queuedCalendarSurvivesRestartAndOnlyWritesOnce(): Unit = database {
        sync.editCalendar(member.key, "sid") { listOf(PersonalPlan(event)) }
        val old = CalendarBook("pair", listOf(event))
        `when`(api.calendar("sid")).thenReturn(old, response)
        var calls = 0
        `when`(api.changeCalendar(request, "sid")).thenAnswer { calls++; response }
        sync.edits.submit(member.key, "sid", edit)
        sync.edits.submit(member.key, "sid", edit)
        val app: Application = RuntimeEnvironment.getApplication()
        val restarted = Sync(api, storage, app, StandardTestDispatcher(testScheduler))
        restarted.refresh()
        val one = async { restarted.edits.flush(member.key, "sid") }
        restarted.edits.flush(member.key, "sid")
        one.await()
        assertEquals(1, calls)
        assertTrue(restarted.edits.rows(member.key, "sid").isEmpty())
        assertEquals(PersonalPlan(updated, 15), restarted.editCalendar(member.key, "sid") { it }.single())
        restarted.edits.submit(member.key, "sid", edit)
        restarted.edits.flush(member.key, "sid")
        assertTrue(restarted.edits.rows(member.key, "sid").isEmpty())
        assertEquals(1, calls)
    }

    /** 旧服失败不重复尝试，另一设备删除后本人重试也不能复活。 */
    @Test fun failedReadRequiresManualCheckAndDeletedTargetCannotReturn(): Unit = database {
        sync.editCalendar(member.key, "sid") { listOf(PersonalPlan(event)) }
        sync.edits.submit(member.key, "sid", edit)
        `when`(api.calendar("sid")).thenAnswer { throw RequestFailure(404, "old") }
            .thenReturn(CalendarBook("pair", emptyList()))
        repeat(2) { sync.edits.flush(member.key, "sid") }
        val failed = sync.edits.rows(member.key, "sid").single()
        assertEquals(EditState.Failed, failed.state)
        sync.edits.resolve(member.key, "sid", failed, EditChoice.Retry)
        assertEquals(EditState.Removed, sync.edits.rows(member.key, "sid").single().state)
        assertTrue(sync.editCalendar(member.key, "sid") { it }.isEmpty())
        verify(api, never()).changeCalendar(request, "sid")
    }

    /** 对方先改和掉回执后再查同一版本分别走冲突及成功，保留个人草稿。 */
    @Test fun lostTaskReceiptAndConflictDoNotRepost(): Unit = database {
        val before = TodoItem("t", "me", 1, Todo("原文"))
        val after = before.copy(revision = 2, task = before.task.complete())
        val change = LifeEdit(taskEdit(before, after.task, null, null), 0)
        val write = TodoChange("pair", "t", 1, TodoAction.Save, after.task)
        `when`(api.todos("sid")).thenReturn(TodoBook("pair", listOf(before)), TodoBook("pair", listOf(after)),
            TodoBook("pair", listOf(after.copy(task = Todo("另一方修改")))))
        `when`(api.changeTodo(write, "sid")).thenAnswer { throw java.io.IOException() }
        sync.edits.submit(member.key, "sid", change)
        sync.edits.flush(member.key, "sid")
        assertTrue(sync.edits.rows(member.key, "sid").isEmpty())
        sync.edits.submit(member.key, "sid", change)
        repeat(2) { sync.edits.flush(member.key, "sid") }
        val problem = sync.edits.rows(member.key, "sid").single()
        assertEquals(EditState.Conflict, problem.state)
        val remote = after.copy(task = Todo("另一方修改"))
        val revised = LifeEdit(taskEdit(remote, remote.task.complete(), null, null), 0)
        rejected { sync.edits.submit(member.key, "sid", revised, "stale") }
        sync.edits.submit(member.key, "sid", revised, problem.token)
        assertEquals(revised.token, sync.edits.rows(member.key, "sid").single().token)
        verify(api, times(1)).changeTodo(write, "sid")
    }

    /** 个人草稿、邀请、跨登录及不匹配的配对响应不会派发。 */
    @Test fun ordinaryEditGuardRejectsOtherScopesAndInvitations(): Unit = database {
        rejected { sync.edits.submit(member.key, "other", edit) }
        rejected { sync.edits.submit("me/new", "sid", edit) }
        for (item in listOf(event.copy(revision = 0), event.copy(status = PlanStatus.Pending),
            event.copy(owner = "other"), event.copy(status = PlanStatus.Accepted))) {
            rejected { sync.edits.submit(member.key, "sid", edit.copy(body = EventEdit(item, updated.plan))) }
        }
        sync.edits.submit(member.key, "sid", edit)
        `when`(api.calendar("sid")).thenReturn(CalendarBook("wrong", listOf(event)))
        sync.edits.flush(member.key, "sid")
        assertEquals(EditState.Failed, sync.edits.rows(member.key, "sid").single().state)
        verify(api, never()).changeCalendar(request, "sid")
    }
    /** 旧配对的编辑记录不能进入新配对或被再次补传。 */
    @Test fun unpairDropsSubmittedEdits(): Unit = database {
        dao.put(Snapshot(member.key, "life-edits", "[]"))
        `when`(api.couple()).thenReturn(Couple("new", status = "active", partnerId = "third"))
        sync.refresh()
        assertNull(dao.read(member.key, "life-edits"))
    }

    private val row = Message("m", "pair", "other", "client", 1, "text", "牛奶")
    private val source = ChatSource(row.id, row.seq)
    private val second = ChatSource("m2", 2)
    private val mine = Account("bank", "pair", "me", "personal", "银行卡", currency = "CNY")
    private val theirs = mine.copy(id = "other", ownerUserId = "other")
    private val auth = MutableStateFlow<Session?>(Session(User("me", gender = "female"), "sid", "", "", 0))
    private val api = mock(Api::class.java)
    private val storage = mock(Storage::class.java)
    private lateinit var sync: Sync
    private lateinit var member: Membership
    private lateinit var dao: ArchiveDao

    private fun database(checks: suspend TestScope.() -> Unit): Unit = runTest {
        val main = StandardTestDispatcher(testScheduler)
        val app: Application = RuntimeEnvironment.getApplication()
        val db = Room.inMemoryDatabaseBuilder(app, LoomiDatabase::class.java)
            .allowMainThreadQueries().setQueryCoroutineContext(main).build()
        Dispatchers.setMain(main)
        try {

            `when`(storage.open()).thenReturn(db)
            `when`(api.sessions).thenReturn(auth)
            `when`(api.couple()).thenReturn(Couple("pair", status = "active", partnerId = "other"))
            sync = Sync(api, storage, app, StandardTestDispatcher(testScheduler))
            member = sync.refresh()
            val another = row.copy(seq = 2, id = "m2", clientMsgId = "c2")
            db.timeline().receive(member.key, listOf(row, another))
            dao = db.archive()
            dao.saveAccounts(member.key, listOf(mine, theirs))
            `when`(api.scheduledHistory("sid", 0)).thenReturn(listOf(row))
            `when`(api.scheduledHistory("sid", 1)).thenReturn(listOf(another))
            checks()
        } finally { db.close(); Dispatchers.resetMain() }
    }

    private suspend fun edit(change: CreationChange = CreationChange.Load, ref: ChatSource = source): CreationBook =
        sync.chatCreation(member.key, "sid", ref, change, ChatBillAdapter)

    private suspend fun rejected(block: suspend () -> Unit) {
        try { block(); fail("应拒绝旧预览或越权操作") }
        catch (_: IllegalArgumentException) {}
    }

    /** 真实 Room 验证记忆撤回、迟到保存、账号隔离与旧配对清理。 */
    @Test fun memoriesBoundToLoginAndRecall(): Unit = database {
        val note = PersonalMemory("note", MemoryValue(MemoryKind.Preference, "我喜欢蓝色"), "m", 20)
        val health = PersonalMemory("health", MemoryValue(MemoryKind.Health, "本人填写"), "", 30)
        sync.memories(member, "sid") { it.save(note, null).save(health, null) }
        rejected { sync.memories(member, "other", null) }
        rejected { sync.memories(member.copy(uid = "other"), "sid", null) }
        sync.recalled(member, "m", 31)
        assertEquals(listOf(health), sync.memories(member, "sid", null).rows)
        rejected { sync.memories(member, "sid") { it.save(note, null) } }
        `when`(api.couple()).thenReturn(Couple("new", status = "active", partnerId = "third"))
        val next = sync.refresh()
        assertTrue(sync.memories(next, "sid", null).rows.isEmpty())
        assertNull(dao.read(member.key, "assistant-memories"))
        rejected { sync.memories(member, "sid", null) }
    }

    /** 升级旧的下标键时保留历史顺序与仅本机授权，首次保存后改用操作编号。 */
    @Test fun boardLegacyDraftMigrationKeepsLocalConsent(): Unit = database {
        val create = BoardOp(BoardKind.Create, "z", "z", name = "本机草稿")
        val line = BoardOp(BoardKind.Draw, "a", "z", width = 3, points = listOf(500))
        val legacy = BoardBook().enqueue(create, "me").enqueue(line, "me")
        dao.put(Snapshot(member.key, "board/prefs", """{"supported":false,"example":true,"blocked":[]}"""))
        legacy.drafts.forEachIndexed { index, draft ->
            dao.put(Snapshot(member.key, "board/draft/$index", codec.encodeToString(draft)))
        }
        val restored = dao.loadBoard(member.key)
        assertEquals(legacy, restored)
        val upgraded = restored.merge(emptyList(), "me")
        dao.saveBoard(member.key, restored, upgraded)
        assertNull(dao.loadBoard(member.key).next())
        val approved = upgraded.publish("z")
        dao.saveBoard(member.key, upgraded, approved)
        assertEquals(approved, dao.loadBoard(member.key))
        assertEquals(create, dao.loadBoard(member.key).next())
    }

    /** 使用文件数据库。每次回执后关闭连接，恢复顺序不能依赖时间、操作编号或进程内缓存。 */
    @Test fun boardReopensAndResumesWithoutRewritingLaterDrafts(): Unit = runTest {
        val main = StandardTestDispatcher(testScheduler)
        val app: Application = RuntimeEnvironment.getApplication()
        val name = "board-${messageKey()}.db"
        val key = "me/pair"
        fun open(): LoomiDatabase = Room.databaseBuilder(app, LoomiDatabase::class.java, name)
            .allowMainThreadQueries().setQueryCoroutineContext(main).build()
        val create = BoardOp(BoardKind.Create, "z", "z", name = "旧板")
        val first = BoardOp(BoardKind.Draw, "m", "z", width = 3, points = listOf(200))
        val last = first.copy(id = "a", points = listOf(500))
        val book = BoardBook(supported = true).enqueue(create, "me").enqueue(first, "me").enqueue(last, "me")
        try {
            var db = open()
            try {
                db.archive().saveBoard(key, BoardBook(), book)
                // 后两笔的正文不可因首笔收到回执而被删除重写。
                for (action in listOf("DELETE", "UPDATE")) {
                    db.openHelper.writableDatabase.execSQL("""
                        CREATE TRIGGER stable_$action BEFORE $action ON Snapshot
                        WHEN OLD.section GLOB 'board/draft/*' AND OLD.payload LIKE '%"id":"a"%'
                        BEGIN SELECT RAISE(ABORT, 'unrelated draft rewritten'); END
                    """.trimIndent())
                }
            } finally { db.close() }
            for ((index, op) in listOf(create, first, last).withIndex()) {
                db = open()
                try {
                    val prior = db.archive().loadBoard(key)
                    assertEquals(op, prior.next())
                    if (op == last) {
                        val stale = prior.merge(listOf(
                            BoardRow(3, "other", BoardOp(BoardKind.Ask, "q", "z", base = 2)),
                            BoardRow(4, "me", BoardOp(BoardKind.Clear, "clear", "z", base = 3))
                        ), "me")
                        assertEquals(listOf(first,last), stale.recovery("z").ink.map { it.op })
                        db.openHelper.writableDatabase.execSQL("DROP TRIGGER stable_DELETE")
                    }
                    db.archive().saveBoard(key, prior, prior.merge(listOf(BoardRow(index + 1L, "me", op)), "me"))
                } finally { db.close() }
            }
            db = open()
            try {
                val complete = db.archive().loadBoard(key)
                assertNull(complete.next())
                assertEquals(listOf(first,last), complete.view("z").ink.map { it.op })
            } finally { db.close() }
        } finally { app.deleteDatabase(name) }
    }

    /** 大于一个 CursorWindow 的历史按行恢复，退出、换号、解绑不会回写旧分区。 */
    @Test fun boardPersistenceAndArchiveIsolation(): Unit = database {
        val create = BoardOp(BoardKind.Create, "id", "id", name = "小屋")
        val ops = (1..150).map { BoardRow(it + 1L, "me", BoardOp(BoardKind.Draw, "draw$it", "id",
            width = 4, points = List(2048) { 1002000 })) }
        val book = BoardBook(listOf(BoardRow(1, "me", create)) + ops)
            .enqueue(BoardOp(BoardKind.Undo, "undo", "id", target = "draw150"), "me")
        dao.saveBoard(member.key, BoardBook(), book)
        assertEquals(book, dao.loadBoard(member.key))
        assertTrue(dao.loadBoard("other/pair").rows.isEmpty())
        dao.clearOldLife("me", member.key)
        assertEquals(149, dao.loadBoard(member.key).view("id").ink.size)
        dao.clearOldLife("me", "me/new")
        assertEquals(BoardBook(), dao.loadBoard(member.key))
    }

    @Test fun createsOncePerKindAndUnlinksWithoutDeleting(): Unit = database {
        assertTrue(edit().links.isEmpty())
        assertNull(dao.read(member.key, "todos"))
        val add = CreationChange.Add(CreationDraft.Task(Todo("牛奶")))
        kotlinx.coroutines.coroutineScope {
            val first = async { edit(add) }
            val secondClick = async { rejected { edit(add) } }
            first.await()
            secondClick.await()
        }
        val target = edit().linked(CreationKind.Task)!!
        assertEquals("牛奶", target.title)
        assertFalse(dao.read(member.key, "chat-create/m")!!.contains("牛奶"))
        rejected { edit(add, second) }
        edit(CreationChange.Link(target), second)
        edit(CreationChange.Unlink(target))
        assertTrue(edit().links.isEmpty())
        assertEquals(target, edit(ref = second).linked(CreationKind.Task))
        val task = sync.editTodos(member.key, "sid") { it }.drafts.single()
        sync.editTodos(member.key, "sid") { it.copy(drafts = listOf(task.copy(task = Todo("已改")))) }
        rejected { edit(CreationChange.Link(target)) }
        assertEquals("已改", edit(ref = second).linked(CreationKind.Task)!!.title)
        val product = Todo("牛奶", shopping = Product("超市", "2", "盒"))
        edit(CreationChange.Add(CreationDraft.Task(product)))
        val plan = Plan("牛奶", "2027-01-01", "09:00", "10:00", "Asia/Taipei")
        edit(CreationChange.Add(CreationDraft.Event(plan)))
        assertEquals(2, edit().links.size)
        assertEquals(product, sync.editTodos(member.key, "sid") { it }.drafts.last().task)
        assertEquals(PlanStatus.Private, sync.editCalendar(member.key, "sid") { it }.single().item.status)
        sync.recalled(member, "m", 8)
        rejected { edit(add) }
        assertNull(dao.read(member.key, "chat-create/m"))
        assertEquals(plan, sync.editCalendar(member.key, "sid") { it }.single().item.plan)
    }

    @Test fun billIsAnImportAndOnlyOwnWritableAccountsCanReceiveIt(): Unit = database {
        assertEquals(listOf(mine), edit().accounts)
        val bill = CreationDraft.Bill("牛奶", mine, 1230, "expense", "食品", 1800000000)
        rejected { edit(CreationChange.Add(bill.copy(account = theirs))) }
        val add = CreationChange.Add(bill)
        val created = edit(add).linked(CreationKind.Bill) as CreationTarget.Bill
        assertNotNull(created.batch)
        assertEquals("待同步", created.status)
        assertEquals(1230L, created.amount)
        assertEquals(1, dao.billImports(member.key).size)
        rejected { edit(add, second) }
        edit(CreationChange.Unlink(created))
        assertEquals(listOf(created), edit(CreationChange.LoadBills).duplicates(bill))
        edit(CreationChange.Link(created))
        assertEquals(1, dao.billImports(member.key).size)
        assertNull(dao.transactions(member.key))
    }

    @Test fun sessionAndRecallAreRecheckedAfterPreview(): Unit = database {
        val add = CreationChange.Add(CreationDraft.Task(Todo("买菜")))
        edit()
        auth.value = auth.value!!.copy(sessionId = "changed")
        rejected { edit(add) }
        auth.value = auth.value!!.copy(sessionId = "sid")
        `when`(api.scheduledHistory("sid", 0)).thenReturn(listOf(row.copy(recalledAt = 8)))
        try { edit(add); fail() } catch (e: RequestFailure) { assertEquals(410, e.status) }
        assertNull(dao.read(member.key, "todos"))
        edit(add, second)
        `when`(api.couple()).thenReturn(member.pair.copy(id = "new"))
        sync.refresh()
        rejected { edit(add, second) }
        assertNull(dao.read(member.key, "chat-create/m2"))
        assertNull(dao.read(member.key, "todos"))
    }

    /** 没有撤回流的旧服务也要核对已读消息，即使它从未被收藏。 */
    @Test fun oldServerRecallLeavesOnlyConfirmedTask(): Unit = database {
        edit(CreationChange.Add(CreationDraft.Task(Todo("本人确认"))))
        `when`(api.chatRecalls("sid", "pair", 0)).thenAnswer { throw RequestFailure(404, "old") }
        `when`(api.scheduledHistory("sid", 0)).thenReturn(listOf(row.copy(recalledAt = 9)))
        sync.reconcileRecalls(member, "sid")
        assertNull(dao.read(member.key, "chat-create/m"))
        assertEquals("本人确认", sync.editTodos(member.key, "sid") { it }.drafts.single().task.title)
        rejected { edit() }
    }

    /** 只对本人流水提供直达。已有账单或失效账户都不能产生新批次。 */
    @Test fun noDuplicateLedgerAndNoStaleAccount(): Unit = database {
        val tx = Transaction("t", "pair", mine.id, operatorId = "me", txType = "income", amountCents = 200,
            note = "奖金", occurredAt = 1800000000)
        dao.saveTransactions(member.key, listOf(tx, tx.copy(id = "foreign", operatorId = "other")))
        val draft = CreationDraft.Bill("奖金", mine, 200, "income", "收入", tx.occurredAt)
        val target = edit(CreationChange.LoadBills).duplicates(draft).single() as CreationTarget.Bill
        assertEquals("t", target.transaction)
        rejected { edit(CreationChange.Add(draft)) }
        edit(CreationChange.Link(target))
        assertEquals(target, edit().linked(CreationKind.Bill))
        sync.saveFinanceLedger(member.key, listOf(mine), emptyList())
        assertNull(dao.read(member.key, "chat-create/m"))
        dao.saveAccounts(member.key, listOf(theirs))
        assertNull(edit().linked(CreationKind.Bill))
        rejected { edit(CreationChange.Add(draft), second) }
        assertTrue(dao.billImports(member.key).isEmpty())
    }

    /** 删除或发布后原编号不能再出现。 */
    @Test fun removedTargetDoesNotLeaveDeadReference(): Unit = database {
        edit(CreationChange.Add(CreationDraft.Task(Todo("牛奶"))))
        val plan = Plan("日程", "2027-01-02", "09:00", "10:00", "Asia/Taipei")
        edit(CreationChange.Add(CreationDraft.Event(plan)))
        sync.editCalendar(member.key, "sid") { emptyList() }
        assertEquals("牛奶", edit().linked(CreationKind.Task)?.title)
        assertNull(edit().linked(CreationKind.Event))
        sync.editTodos(member.key, "sid") { it.copy(drafts = emptyList()) }
        assertNull(dao.read(member.key, "chat-create/m"))
        assertTrue(edit().links.isEmpty())
    }

    /** 日程和待办不依赖导入日志。损坏的其他类别不能阻断本机预览。 */
    @Test fun openingLifePreviewDoesNotReadUnrelatedBills(): Unit = database {
        dao.put(Snapshot(member.key, "bill-import/broken/0", "broken"))
        val task = CreationChange.Add(CreationDraft.Task(Todo("牛奶")))
        assertEquals("牛奶", edit(task).linked(CreationKind.Task)?.title)
    }

    /** 成功回执可能先于完整账本缓存。写其他类型时不能丢失批次引用。 */
    @Test fun savedReceiptBeforeLedgerRefreshRetainsBatchAcrossOtherWrites(): Unit = database {
        val draft = CreationDraft.Bill("公交", mine, 500, "expense", "交通", 1800000000)
        val line = edit(CreationChange.Add(draft)).linked(CreationKind.Bill) as CreationTarget.Bill
        val section = "bill-import/${line.batch}/0"
        val raw = codec.parseToJsonElement(dao.read(member.key, section)!!).jsonObject
        val posted = Transaction("tx", "pair", mine.id, operatorId = "me", txType = "expense", amountCents = 500,
            note = "公交", category = "交通", occurredAt = draft.seconds)
        fun receipt(tx: Transaction): Snapshot = Snapshot(member.key, section, JsonObject(raw +
            mapOf("stage" to JsonPrimitive("Saved"), "transaction" to codec.encodeToJsonElement(tx))).toString())
        dao.put(receipt(posted.copy(operatorId = "other")))
        assertNull(edit().linked(CreationKind.Bill))
        dao.put(receipt(posted))
        assertEquals(line.batch, (edit().linked(CreationKind.Bill) as? CreationTarget.Bill)?.batch)
        edit(CreationChange.Add(CreationDraft.Task(Todo("换乘"))))
        assertEquals(line.batch, (edit().linked(CreationKind.Bill) as? CreationTarget.Bill)?.batch)
        assertNull(dao.transactions(member.key))
    }

    /** 共同账户另一人先记的同笔只提示，不提供越权绑定。 */
    @Test fun sharedPartnerTransactionBlocksBlindCreation(): Unit = database {
        val shared = Account("shared", "pair", null, "shared", "共同", currency = "CNY")
        dao.saveAccounts(member.key, listOf(shared))
        val draft = CreationDraft.Bill("饭", shared, 800, "expense", "餐饮", 1800000000)
        dao.saveTransactions(member.key, listOf(Transaction("tx", "pair", shared.id, operatorId = "other",
            txType = "expense", amountCents = 800, note = "外卖", occurredAt = draft.seconds - 600)))
        val hit = edit(CreationChange.LoadBills).duplicates(draft).single()
        rejected { edit(CreationChange.Link(hit)) }
        rejected { edit(CreationChange.Add(draft)) }
        assertTrue(dao.billImports(member.key).isEmpty())
    }

    /** 放弃与发送共享版本校验，旧页面不能复活已删除的草稿。 */
    @Test fun discardAndSubmitCannotOverwriteEachOther(): Unit = database {
        val draft = CreationDraft.Bill("午餐", mine, 500, "expense", "食品", 1800000000)
        val original = edit(CreationChange.Add(draft)).linked(CreationKind.Bill) as CreationTarget.Bill
        val batch = requireNotNull(original.batch)
        val section = "bill-import/$batch/0"
        val before = Snapshot(member.key, section, dao.read(member.key, section)!!)
        val payload = codec.parseToJsonElement(before.payload).jsonObject
        fun stage(value: String): Snapshot =
            before.copy(payload = JsonObject(payload + ("stage" to JsonPrimitive(value))).toString())
        val pending = stage("Uncertain")
        val removed = stage("Removed")
        sync.replaceChatBill(member.key, "sid", before, pending, batch, false)
        rejected { sync.replaceChatBill(member.key, "sid", before, removed, batch, true) }
        assertNotNull(edit().linked(CreationKind.Bill))
        val failure = stage("Failed")
        sync.replaceChatBill(member.key, "sid", pending, failure, batch, false)
        sync.replaceChatBill(member.key, "sid", failure, removed, batch, true)
        rejected { sync.replaceChatBill(member.key, "sid", failure, pending, batch, false) }
        assertNull(dao.read(member.key, "chat-create/m"))
        val replacement = edit(CreationChange.Add(draft.copy(amount = 600))).linked(CreationKind.Bill)
        assertEquals(600L, (replacement as CreationTarget.Bill).amount)
        assertNotEquals(batch, replacement.batch)
    }

    private val posted = Transaction("live", "pair", "bank", operatorId = "me", txType = "expense",
        amountCents = 500, category = "吃饭", note = "午餐", occurredAt = 1800000000)
    private val lunch = CreationDraft.Bill("午餐", mine, 500, "expense", "吃饭", 1800000000)

    /** 模拟导入单笔已由服务端确认，后续刷新和清理均经过实际账本模型及 Room。 */
    private suspend fun confirmLunch(): String {
        val batch = (edit(CreationChange.Add(lunch)).linked(CreationKind.Bill) as CreationTarget.Bill).id
        val section = "bill-import/$batch/0"
        val raw = codec.parseToJsonElement(dao.read(member.key, section)!!).jsonObject
        val saved = JsonObject(raw + mapOf("stage" to JsonPrimitive("Saved"),
            "transaction" to codec.encodeToJsonElement(posted)))
        dao.put(Snapshot(member.key, section, saved.toString()))
        return batch
    }

    /** 删除后直接回聊天，无需再次进入导入页，原编号失效且允许重建。 */
    @Test fun ledgerDeletionRemovesChatReceiptAndAllowsRecreation(): Unit = database {
        val batch = confirmLunch()
        val host = ViewModelStore()
        try {
            `when`(api.events).thenReturn(MutableSharedFlow())
            `when`(api.accounts()).thenReturn(listOf(mine))
            `when`(api.transactions()).thenReturn(listOf(posted), emptyList())
            `when`(api.deleteTransaction(posted.id)).thenReturn(Accepted(true))
            val vm = FinanceViewModel(api, sync, RuntimeEnvironment.getApplication(), StandardTestDispatcher(testScheduler))
            host.put("finance", vm)
            runCurrent()
            assertEquals(listOf(posted), vm.state.value.transactions)
            assertEquals(batch, edit().linked(CreationKind.Bill)?.id)
            vm.accept(Ledger.DeleteTx(posted.id))
            runCurrent()
            assertTrue(vm.state.value.loaded && vm.state.value.transactions.isEmpty())
            assertNull(edit().linked(CreationKind.Bill))
            assertNull(dao.read(member.key, "chat-create/m"))
            assertTrue(edit(CreationChange.LoadBills).duplicates(lunch).isEmpty())
            assertNotEquals(batch, edit(CreationChange.Add(lunch)).linked(CreationKind.Bill)?.id)
        } finally { host.clear() }
    }

    /** 流水请求先开始，空响应晚于新回执到达。旧结果不能清理本次请求尚未见过的确认。 */
    @Test fun lateEmptyLedgerKeepsNewerChatReceipt(): Unit = database {
        val host = ViewModelStore()
        try {
            `when`(api.events).thenReturn(MutableSharedFlow())
            `when`(api.accounts()).thenReturn(listOf(mine))
            lateinit var inflight: Continuation<List<Transaction>>
            `when`(api.transactions()).thenAnswer { call ->
                @Suppress("UNCHECKED_CAST")
                inflight = call.rawArguments.last() as Continuation<List<Transaction>>
                COROUTINE_SUSPENDED
            }
            val vm = FinanceViewModel(api, sync, RuntimeEnvironment.getApplication(), StandardTestDispatcher(testScheduler))
            host.put("finance", vm)
            runCurrent()
            val batch = confirmLunch()
            inflight.resume(emptyList())
            runCurrent()
            assertTrue(vm.state.value.loaded)
            assertEquals(batch, edit().linked(CreationKind.Bill)?.id)
        } finally { host.clear() }
    }

    /** 已提交的完整刷新不能被旧页面的流水结果覆盖，登录过期同样拒绝。 */
    @Test fun olderPageAndOldSessionCannotRestoreDeletedLedger(): Unit = database {
        val old = sync.beginLedgerRead(member.key)
        val current = sync.beginLedgerRead(member.key)
        sync.saveFinanceLedger(current, listOf(mine), emptyList(), emptyList())
        rejected { sync.saveFinanceLedger(old, listOf(mine), listOf(posted), emptyList()) }
        val previousSession = sync.beginLedgerRead(member.key)
        auth.value = auth.value!!.copy(sessionId = "new")
        rejected { sync.saveFinanceLedger(previousSession, listOf(mine), listOf(posted), emptyList()) }
        assertTrue(dao.transactions(member.key)!!.isEmpty())
    }
}
