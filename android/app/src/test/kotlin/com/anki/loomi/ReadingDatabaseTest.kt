package com.anki.loomi

import android.app.Application
import androidx.room.Room
import com.anki.loomi.database.LoomiDatabase
import com.anki.loomi.database.Storage
import com.anki.loomi.database.Snapshot
import com.anki.loomi.database.Outbox
import com.anki.loomi.model.*
import com.anki.loomi.network.Api
import com.anki.loomi.sync.ChatNotice
import com.anki.loomi.sync.Sync
import com.anki.loomi.sync.Exchange
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.flow.flowOf
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.SQLiteMode

/** 分页、撤回、已读和关系隔离都在独立的内存数据库里验证。 */
@SQLiteMode(SQLiteMode.Mode.NATIVE)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class ReadingDatabaseTest {
    /** 冷静期只读，换配对时清理本人的设置、纪念缓存，不影响其他账号。 */
    @Test fun lifeHomeHonorsPairLockAndOnlyCountsOwnFailures(): Unit = runTest {
        val app = RuntimeEnvironment.getApplication()
        val db = Room.inMemoryDatabaseBuilder(app, LoomiDatabase::class.java).build()
        try {
            val api = mock(Api::class.java)
            val storage = mock(Storage::class.java)
            `when`(storage.open()).thenReturn(db)
            `when`(api.sessions).thenReturn(flowOf(Session(User("me", gender = "female"), "sid", "", "", 0)))
            val pair = Couple("pair", status = "active", partnerId = "other")
            `when`(api.couple()).thenReturn(pair, pair.copy(status = "cooling_off"), pair.copy(id = "new"))
            val sync = Sync(api, storage, app, StandardTestDispatcher(testScheduler))
            val owner = sync.refresh().key
            val dao = db.archive()
            dao.put(Snapshot(owner, "device-calendar", "secret"))
            dao.put(Snapshot("other/pair", "life-home", "other"))
            val plan = Plan("私有", "2026-01-01", "09:00", "10:00", "UTC")
            val local = PersonalPlan(CalendarItem("one", "me", 0, PlanStatus.Private, plan))
            assertEquals(listOf(local), sync.editCalendar(owner, "sid") { listOf(local) })
            try { sync.editCalendar(owner, "stale") { emptyList() }; fail() } catch (_: IllegalArgumentException) { }
            dao.put(Snapshot("other/pair", "travel", "other"))
            val stop = TravelStop("trip", "公园", TravelKind.Sight, 100, 200, "UTC")
            assertEquals(listOf(stop), sync.editTravel(owner, "sid") { listOf(stop) })
            try { sync.editTravel(owner, "stale") { emptyList() }; fail() } catch (_: IllegalArgumentException) {}
            try { sync.editTravel("other/pair", "sid") { emptyList() }; fail() } catch (_: IllegalArgumentException) {}
            assertEquals(listOf(stop), sync.editTravel(owner, "sid") { it })
            val habit = Habit("id", "me", HabitRule("喝水", "UTC"), "2026-12-18")
            assertEquals(listOf(habit), sync.editHabits(owner, "sid") { listOf(habit) })
            try { sync.editHabits(owner, "stale") { emptyList() }; fail() } catch (_: IllegalArgumentException) {}
            try { sync.editHabits(owner, "sid") { listOf(habit.copy(owner = "other")) }; fail() } catch (_: IllegalArgumentException) {}
            assertEquals(listOf(habit), sync.editHabits(owner, "sid") { it })
            val chore = Chore("id", "me", "洗碗", "UTC", 1, "2026-12-18")
            assertEquals(listOf(chore), sync.editChores(owner, "sid") { listOf(chore) })
            try { sync.editChores(owner, "stale") { emptyList() }; fail() } catch (_: IllegalArgumentException) {}
            try { sync.editChores(owner, "sid") { listOf(chore.copy(points = 10)) }; fail() } catch (_: IllegalArgumentException) {}
            assertEquals(listOf(chore), sync.editChores(owner, "sid") { it })
            val file = Exchange(listOf(Todo("个人"), Todo("个人")), listOf(plan, plan.copy(end = "12:00")))
            val inserted = sync.importExchange(owner, "sid", file)
            assertEquals(2, inserted)
            assertEquals(0, sync.importExchange(owner, "sid", file))
            val copy = sync.editTodos(owner, "sid") { it }.drafts.single()
            assertEquals(TodoItem(copy.id, "me", 0, Todo("个人")), copy)
            assertTrue(sync.editCalendar(owner, "sid") { it }.last().let {
                it.item.owner == "me" && it.item.id != "one" && it.item.status == PlanStatus.Private && it.minutes == 0
            })
            try { sync.importExchange(owner, "stale", file); fail() } catch (_: IllegalArgumentException) {}
            sync.saveLifeHome(owner, "mine")
            sync.saveDates(owner, listOf(Entry("date")))
            db.timeline().enqueue(Outbox("1", owner, "", failed = true))
            db.timeline().enqueue(Outbox("2", owner, ""))
            db.timeline().enqueue(Outbox("3", "other/pair", "", failed = true))
            assertEquals(1, db.timeline().failedCount(owner).first())
            sync.refresh()
            try { sync.saveLifeHome(owner, "denied"); fail() } catch (_: IllegalArgumentException) { }
            try { sync.editCalendar(owner, "sid") { emptyList() }; fail() } catch (_: IllegalArgumentException) { }
            assertTrue(dao.read(owner, "calendar")!!.contains("私有"))
            assertEquals("mine", dao.read(owner, "life-home"))
            sync.refresh()
            try { sync.saveLifeHome(owner, "late"); fail() } catch (_: IllegalArgumentException) { }
            try { sync.saveDates(owner, emptyList()); fail() } catch (_: IllegalArgumentException) { }
            assertNull(dao.read(owner, "calendar"))
            assertNull(dao.read(owner, "todos"))
            assertNull(dao.read(owner, "travel"))
            assertEquals("other", dao.read("other/pair", "travel"))
            try { sync.editTravel(owner, "sid") { listOf(stop) }; fail() } catch (_: IllegalArgumentException) {}
            assertNull(dao.read(owner, "habits"))
            assertNull(dao.read(owner, "chores"))
            assertNull(dao.read(owner, "device-calendar"))
            assertNull(dao.read(owner, "life-home"))
            assertNull(dao.anniversaries(owner))
            assertEquals("other", dao.read("other/pair", "life-home"))
        } finally {
            db.close()
        }
    }

    /** 两页未读中仅末条在离线期间撤回，没有新消息也必须清除正文、未读和通知。 */
    @Test fun reconnectReconcilesCachedUnreadBeyondFirstPage() = runTest {
        val app = RuntimeEnvironment.getApplication()
        val db = Room.inMemoryDatabaseBuilder(app, LoomiDatabase::class.java).build()
        try {
            val api = mock(Api::class.java)
            val storage = mock(Storage::class.java)
            `when`(storage.open()).thenReturn(db)
            `when`(api.sessions).thenReturn(flowOf(Session(User("me", gender = "female"), "sid", "", "", 0)))
            `when`(api.couple()).thenReturn(Couple("pair", status = "active", partnerId = "other"))
            val sync = Sync(api, storage, app, StandardTestDispatcher(testScheduler))
            val member = sync.refresh()
            val rows = (1L..101L).map { n ->
                Message(id = "m$n", clientMsgId = "c$n", senderId = "other", seq = n,
                    coupleId = "pair", msgType = "text", contentMd = "old")
            }
            val dao = db.timeline()
            dao.receive(member.key, rows)
            val removed = rows.last().copy(recalledAt = 42L, contentMd = "")
            `when`(api.history(0)).thenReturn(rows.take(100))
            `when`(api.history(100)).thenReturn(listOf(removed))
            `when`(api.history(101)).thenReturn(emptyList())
            val notices = mutableListOf<ChatNotice>()
            backgroundScope.launch(start = CoroutineStart.UNDISPATCHED) { sync.chatNotices.toList(notices) }
            // 同一配对的在线状态更新不会重建阅读会话。
            `when`(api.couple()).thenReturn(member.pair.copy(partnerOnline = true))
            sync.refresh()
            sync.catchUp(member)
            testScheduler.runCurrent()
            assertEquals((1L..100L).toList(), dao.unreadSequences(member.key, "other", 0).first())
            assertEquals(removed, codec.decodeFromString<Message>(requireNotNull(dao.storedPayload(member.key, 101))))
            assertEquals(listOf(ChatNotice.Recall("pair", "m101")), notices)
            assertEquals(101L, dao.last(member.key))
        } finally {
            db.close()
        }
    }

    @Test fun unreadIsNotLimitedToTheLatestTwoHundred() = runTest {
        val db = Room.inMemoryDatabaseBuilder(RuntimeEnvironment.getApplication(), LoomiDatabase::class.java).build()
        try {
            val dao = db.timeline()
            val rows = (1L..1000L).map { n ->
                Message(id = "m$n", clientMsgId = "c$n", senderId = if (n == 7L) "me" else "other",
                    msgType = if (n == 8L) "system" else "text", seq = n, coupleId = "pair",
                    recalledAt = if (n == 9L) 12 else null, readAt = if (n == 1L) 11 else null)
            }
            dao.receive("me/pair", rows)
            assertEquals(996, dao.unreadSequences("me/pair", "other", 0).first().size)
            assertTrue(dao.unreadSequences("me/previous", "other", 0).first().isEmpty())
            assertEquals(1L, dao.lastRead("me/pair", "other"))
            assertEquals(999, dao.windowSize("me/pair", 2))
            assertEquals(2L, dao.sequenceOf("me/pair", "m2"))
            assertEquals(10, dao.unreadSequences("me/pair", "other", 990).first().size)
            dao.markReadUpTo("me/pair", "me", 999, 123)
            dao.receive("me/pair", listOf(rows[1]))
            assertEquals(listOf(1000L), dao.unreadSequences("me/pair", "other", 0).first())
        } finally {
            db.close()
        }
    }
}
