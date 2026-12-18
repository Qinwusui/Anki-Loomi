package com.anki.loomi

import android.app.Application
import androidx.room.Room
import com.anki.loomi.database.*
import com.anki.loomi.finance.ChatBillAdapter
import com.anki.loomi.model.*
import com.anki.loomi.network.Api
import com.anki.loomi.sync.*
import kotlinx.coroutines.async
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

/** 使用真实 SQLCipher 表结构和四类领域存储，网络仅模拟授权及撤回响应。 */
@SQLiteMode(SQLiteMode.Mode.NATIVE)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ChatCreationStoreTest {
    private val row = Message("m", "pair", "other", "client", 1, "text", "牛奶")
    private val source = ChatSource(row.id, row.seq)
    private val second = ChatSource("m2", 2)
    private val mine = Account("bank", "pair", "me", "personal", "银行卡", currency = "CNY")
    private val theirs = mine.copy(id = "other", ownerUserId = "other")
    private val auth = MutableStateFlow<Session?>(Session(User("me", gender = "female"), "sid", "", "", 0))
    private val api = mock(Api::class.java)
    private lateinit var sync: Sync
    private lateinit var member: Membership
    private lateinit var dao: ArchiveDao

    private fun database(checks: suspend () -> Unit): Unit = runTest {
        val app: Application = RuntimeEnvironment.getApplication()
        val db = Room.inMemoryDatabaseBuilder(app, LoomiDatabase::class.java).build()
        try {
            val storage = mock(Storage::class.java)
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
        } finally { db.close() }
    }

    private suspend fun edit(change: CreationChange = CreationChange.Load, ref: ChatSource = source): CreationBook =
        sync.chatCreation(member.key, "sid", ref, change, ChatBillAdapter)

    private suspend fun rejected(block: suspend () -> Unit) {
        try { block(); fail("应拒绝旧预览或越权操作") }
        catch (_: IllegalArgumentException) {}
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
}
