package com.anki.loomi

import android.app.Application
import androidx.room.Room
import com.anki.loomi.database.LoomiDatabase
import com.anki.loomi.database.Storage
import com.anki.loomi.model.*
import com.anki.loomi.network.Api
import com.anki.loomi.sync.Sync
import java.io.IOException
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.TestScope
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.mockito.Mockito
import org.mockito.Mockito.mock
import org.mockito.Mockito.`when`
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

/** 真实 Room 生命周期与受控网络，覆盖丢回执、多入口失效和进程重建。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class DeskReviewTest {
    private class Scenario(val scope: TestScope) {
        val app: Application = RuntimeEnvironment.getApplication()
        val db = Room.inMemoryDatabaseBuilder(app, LoomiDatabase::class.java).build()
        val login = MutableStateFlow(Session(User("me", gender = "female"), "s", "", "", 0))
        val online = MutableStateFlow(true)
        val pair = Couple("pair", status = "active", partnerId = "other")
        val member = Membership("me", pair)
        val entry = DeskNote("id", 2, "me", true, 123, "private")
        var rows = emptyList<DeskNote>()
        var failSend: Exception? = null
        var failRotate: Exception? = null
        val nudges = mutableListOf<String>()
        var checks = 0
        var unavailable = false
        val api = mock(Api::class.java) { call ->
            when (call.method.name) {
                "couple" -> {
                    checks++
                    if (unavailable) throw IOException()
                    pair
                }
                "desk" -> {
                    val request = call.getArgument<DeskRequest>(1)
                    when (request.action) {
                        DeskOp.Nudge -> nudges.add(request.id)
                        DeskOp.Withdraw -> rows = emptyList()
                        DeskOp.Rotate -> failRotate?.let { throw it }
                        DeskOp.List, DeskOp.Remove, DeskOp.Send -> Unit
                    }
                    if (request.action == DeskOp.Nudge || request.action == DeskOp.Send) failSend?.let { throw it }
                    DeskPage(pair.id, rows, false)
                }
                else -> Mockito.RETURNS_DEFAULTS.answer(call)
            }
        }
        val storage = mock(Storage::class.java)
        fun fresh(): Sync = Sync(api, storage, app, StandardTestDispatcher(scope.testScheduler))
        var sync = fresh()
        fun page(): DeskController = DeskController(scope.backgroundScope, sync, api, member, "s", null) { "pin" }
        suspend fun prepare(): Unit {
            `when`(storage.open()).thenReturn(db)
            `when`(api.sessions).thenReturn(login)
            `when`(api.cardOnline).thenReturn(online)
            sync.refresh()
        }
        suspend fun runPage(block: suspend DeskController.() -> Unit): Unit {
            val desk = page()
            val job = scope.backgroundScope.launch { desk.observe() }
            try {
                desk.state.first { it.ready && it.status.contains("已同步") }
                desk.block()
            } finally { job.cancelAndJoin() }
        }
    }

    private suspend fun DeskController.act(action: DeskAction): Unit {
        accept(action)
        state.first { !it.busy }
    }

    private suspend fun TestScope.exercise(block: suspend Scenario.() -> Unit): Unit {
        val env = Scenario(this)
        try { env.prepare(); env.block() } finally { env.db.close() }
    }

    @Test fun lostAckThenConfirmedOrWithdrawnOnlyClearsMatchingDraft(): Unit = runTest {
        exercise {
            runPage {
                act(DeskAction.Edit(DeskDraft(text = entry.text)))
                act(DeskAction.Save)
                val pending = state.value.draft
                failSend = IOException()
                act(DeskAction.Send)
                assertEquals(pending, state.value.draft)
                rows = listOf(entry.copy(id = pending.id))
                act(DeskAction.Newest)
                state.first { it.rows.isNotEmpty() }
                assertEquals(DeskDraft(), state.value.draft)
                assertEquals(DeskDraft(), sync.deskLocal(member, "s").draft)
            }
            val saved = DeskDraft("saved", ink = listOf(listOf(123)))
            rows = emptyList()
            sync.deskLocal(member, "s") { it.copy(draft = saved) }
            runPage {
                act(DeskAction.Mode(DeskMode.Text))
                act(DeskAction.Edit(DeskDraft(text = "keep")))
                act(DeskAction.Change("saved", DeskOp.Withdraw))
                assertEquals("keep", state.value.draft.text)
                assertEquals(DeskDraft(), sync.deskLocal(member, "s").draft)
                act(DeskAction.Save)
                act(DeskAction.Change("different", DeskOp.Withdraw))
                assertEquals("keep", sync.deskLocal(member, "s").draft.text)
                act(DeskAction.Mode(DeskMode.Ink))
                assertEquals(DeskDraft(), state.value.draft)
            }
        }
    }

    @Test fun lostNudgeAckReusesKeyAfterReopen(): Unit = runTest {
        exercise {
            failSend = IOException()
            runPage { act(DeskAction.Mode(DeskMode.Nudge)); act(DeskAction.Send) }
            failSend = null
            runPage { act(DeskAction.Mode(DeskMode.Nudge)); act(DeskAction.Send); act(DeskAction.Send) }
            assertEquals(3, nudges.size)
            assertTrue(nudges.first().isNotEmpty())
            assertEquals(nudges[0], nudges[1])
            assertNotEquals(nudges[1], nudges[2])
        }
    }

    /** 服务已投递、客户端丢回执，聊天撤回后重放得到终态冲突。仅下次手动点击才能换号。 */
    @Test fun recalledNudgeConflictRetiresOnlyTheOldAttempt(): Unit = runTest {
        exercise {
            failSend = IOException()
            runPage { act(DeskAction.Mode(DeskMode.Nudge)); act(DeskAction.Send) }
            val old = nudges.single()
            assertEquals(old, sync.deskLocal(member, "s").pendingNudge)
            val chat = Message("mid", pair.id, member.uid, old, 1, "text", "[[loomi:nudge]]")
            db.timeline().receive(member.key, listOf(chat))
            sync.recalled(member, chat.id, now())
            assertTrue(chat.id in db.timeline().recalledIDs(member.key))
            sync = fresh()
            sync.refresh()
            failSend = RequestFailure(409, "conflict")
            runPage {
                act(DeskAction.Mode(DeskMode.Nudge))
                act(DeskAction.Send)
                assertEquals(listOf(old, old), nudges)
                assertTrue(sync.deskLocal(member, "s").pendingNudge.isEmpty())
                assertTrue(state.value.result.contains("上一次"))
            }
            failSend = null
            sync = fresh()
            sync.refresh()
            runPage {
                act(DeskAction.Mode(DeskMode.Nudge))
                assertEquals(2, nudges.size)
                act(DeskAction.Send)
                assertEquals(3, nudges.size)
                assertNotEquals(old, nudges.last())
                assertTrue(sync.deskLocal(member, "s").pendingNudge.isEmpty())
            }
        }
    }

    /** 授权失效、冷静期与暂时不可用没有终态回执，重开后必须继续沿用原编号。 */
    @Test fun nudgeDenialDoesNotRetireTheAttempt(): Unit = runTest {
        exercise {
            for (status in listOf(503, 401, 403)) {
                failSend = RequestFailure(status, "unavailable")
                runPage { act(DeskAction.Mode(DeskMode.Nudge)); act(DeskAction.Send) }
                sync.refresh()
                assertEquals(nudges.first(), sync.deskLocal(member, "s").pendingNudge)
            }
            assertEquals(1, nudges.distinct().size)
        }
    }

    @Test fun rejectedMutationClearsBothProjectionsButConflictDoesNot(): Unit = runTest {
        exercise {
            rows = listOf(entry)
            sync.deskLocal(member, "s") { it.copy(settings = DeskSettings(reveal = true)) }
            val widgets = DeskWidgets(sync, api, { true }) {}
            val watch = backgroundScope.launch { widgets.run() }
            widgets.frame.first { it.note != null }
            try {
                runPage {
                    act(DeskAction.Edit(DeskDraft(text = "private")))
                    failSend = RequestFailure(409, "conflict")
                    act(DeskAction.Send)
                    assertEquals(entry, state.value.rows.single())
                    assertEquals(entry, widgets.frame.value.note)
                    failSend = RequestFailure(403, "forbidden")
                    act(DeskAction.Send)
                    assertTrue(state.value.rows.isEmpty())
                    widgets.frame.first { it.note == null }
                    assertTrue(widgets.frame.value.target.isEmpty())
                }
            } finally { watch.cancelAndJoin() }
        }
    }

    /** A refusal at the widget must redact the sheet even if its last list request succeeded. */
    @Test fun widgetUnauthorizedAlsoClearsAnOpenEditor(): Unit = runTest {
        exercise {
            rows = listOf(entry)
            runPage {
                act(DeskAction.Edit(DeskDraft(text = "unsent")))
                act(DeskAction.Save)
                failRotate = RequestFailure(401, "expired")
                val widgets = DeskWidgets(sync, api, { true }) {}
                val watch = backgroundScope.launch { widgets.run() }
                try {
                    val invalid = state.first { !it.ready }
                    assertTrue(invalid.rows.isEmpty())
                    assertEquals(DeskDraft(), invalid.draft)
                    assertFalse(sync.deskAllowed(member, "s"))
                    widgets.frame.first { it.target.isEmpty() }
                    failRotate = null
                    sync.refresh()
                    val restored = state.first { it.ready && it.rows.isNotEmpty() }
                    assertEquals("unsent", restored.draft.text)
                    assertEquals(2, checks)
                } finally { watch.cancelAndJoin() }
            }
        }
    }

    @Test fun coldOfflinePreservesCipherPartitionButRequiresNewVerification(): Unit = runTest {
        exercise {
            val saved = DeskDraft("saved", "private")
            sync.deskLocal(member, "s") { it.copy(draft = saved) }
            sync = fresh()
            unavailable = true
            online.value = false
            try { sync.refresh(); fail() } catch (_: IOException) {}
            val offline = page()
            offline.observe()
            assertEquals(DeskDraft(), offline.state.value.draft)
            assertTrue(offline.state.value.status.contains("联网"))
            unavailable = false
            online.value = true
            sync.refresh()
            runPage { assertEquals(saved, state.value.draft) }
            sync = fresh()
            login.value = login.value.copy(user = User("other", gender = "male"), sessionId = "other")
            val other = sync.refresh()
            assertEquals(DeskDraft(), sync.deskLocal(other, "other").draft)
            assertEquals(saved, codec.decodeFromString<DeskLocal>(db.archive().read(member.key,"desk")!!).draft)
        }
    }
}
