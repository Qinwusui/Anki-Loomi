package com.anki.loomi.anniversary

import com.anki.loomi.model.*
import com.anki.loomi.network.Api
import com.anki.loomi.network.Envelope
import com.anki.loomi.sync.Sync
import java.time.Instant
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test
import org.mockito.Mockito.*

/** 旧服务、本机发布和离线隔离。 */
@OptIn(ExperimentalCoroutinesApi::class)
class ChoreControllerTest {
    private val local = Chore("id", "me", "收衣", "Asia/Shanghai", 1, "2026-12-26")

    /** 发布只迁移计划，本机与对方同号或同名不能吞掉旧记录。 */
    @Test fun reconcilePreservesPrivateHistoryAndNeverOverwrites(): Unit {
        val shared = local.copy(start = "2026-12-28", revision = 2, points = 8)
        val old = local.record(ChoreAction.Done, local.day(Instant.parse("2026-12-26T16:01:00Z")),
            local.day(Instant.parse("2026-12-26T16:01:00Z")))
        val rows = listOf(old).reconcileChores(listOf(shared))
        assertEquals("2026-12-28", rows.single().end)
        assertEquals(0, rows.single().entries.single().delta)
        assertNotEquals("id", rows.single().id)
        val conflict = listOf(old).reconcileChores(listOf(shared.copy(owner = "other")))
        assertEquals("", conflict.single().end)
        assertEquals("收衣", conflict.single().title)
    }

    /** 对方接受后本人仍离线几天，不能在归档时截断后补记录。 */
    @Test fun offlineHistoryAfterRemoteStartRemainsVisible(): Unit {
        val shared = local.copy(start = "2026-12-28", revision = 2, points = 8)
        val later = local.day(Instant.parse("2027-01-04T01:00:00Z"))
        val old = local.record(ChoreAction.Done, later, later)
        val archived = listOf(old).reconcileChores(listOf(shared)).single()
        assertTrue(archived.week(later).contains(later))
        assertEquals(ChoreAction.Done, archived.last(later)?.action)
    }

    /** 不支持、断线或前台退出时立即隐藏邀请和积分。 */
    @Test fun legacyAndDisconnectRetainLocalOnly(): Unit = runTest {
        val user = Membership("me", Couple("pair", status = "active", partnerId = "other"))
        val api = mock(Api::class.java)
        val sync = mock(Sync::class.java)
        val online = MutableStateFlow(true)
        val invite = local.copy(id = "inv", owner = "other", revision = 1, start = "",
            pending = ChoreProposal(ChoreAction.Invite, "other", 3))
        `when`(sync.member).thenReturn(MutableStateFlow(user))
        `when`(sync.editChores(eq(user.key) ?: "", eq("sid") ?: "", edit())).thenReturn(listOf(local))
        `when`(api.events).thenReturn(MutableSharedFlow<Envelope>())
        `when`(api.cardOnline).thenReturn(online)
        `when`(api.chores("sid")).thenAnswer { throw RequestFailure(404, "") }
            .thenReturn(ChoreBook("pair", listOf(invite)), ChoreBook("old", listOf(invite)))
        var state = ChoreState()
        val controller = ChoreController(api, sync, { state }, { state = state.it() }, {}, { backgroundScope.launch(block = it) })
        controller.start("sid")
        runCurrent()
        assertFalse(state.online)
        controller.dispatch(ChoreIntent.Change(local, ChoreAction.Invite, points = 3))
        runCurrent()
        assertEquals(listOf(local), state.rows)
        assertTrue(state.problem.isEmpty())
        controller.dispatch(ChoreIntent.Refresh)
        runCurrent()
        assertEquals(listOf(invite), state.inbox("me"))
        online.value = false
        runCurrent()
        assertFalse(state.online)
        assertEquals(listOf(local), state.rows)
        online.value = true
        runCurrent()
        assertFalse(state.online)
        assertTrue(state.inbox("me").isEmpty())
        controller.stop()
        assertTrue(state.rows.isEmpty())
    }

    /** 对方刚撤回换班并改为新邀约时，过期的接受不能替新版本同意。 */
    @Test fun staleApprovalRefreshesWithoutRetry(): Unit = runTest {
        val user = Membership("me", Couple("pair", status = "active", partnerId = "other"))
        val api = mock(Api::class.java)
        val sync = mock(Sync::class.java)
        val swap = local.copy(revision = 3, points = 2, rule = 2,
            pending = ChoreProposal(ChoreAction.Swap, "other", date = "2026-12-27", next = "2026-12-28"))
        val proposal = swap.copy(revision = 5, pending = ChoreProposal(ChoreAction.Propose, "other", 7))
        val approval = ChoreChange("pair", swap.id, 3, ChoreAction.Accept)
        `when`(sync.member).thenReturn(MutableStateFlow(user))
        `when`(sync.editChores(eq(user.key) ?: "", eq("sid") ?: "", edit())).thenReturn(emptyList())
        `when`(api.events).thenReturn(MutableSharedFlow<Envelope>())
        `when`(api.cardOnline).thenReturn(MutableStateFlow(true))
        `when`(api.chores("sid")).thenReturn(ChoreBook("pair", listOf(swap)), ChoreBook("pair", listOf(proposal)))
        `when`(api.changeChore(approval, "sid")).thenAnswer { throw RequestFailure(409, "") }
        var state = ChoreState()
        val controller = ChoreController(api, sync, { state }, { state = state.it() }, { fail("unexpected success") },
            { backgroundScope.launch(block = it) })
        controller.start("sid")
        runCurrent()
        val intent = ChoreIntent.Change(swap, ChoreAction.Accept)
        controller.dispatch(intent)
        runCurrent()
        assertEquals(listOf(proposal), state.inbox("me"))
        assertTrue(state.problem.isNotEmpty())
        assertEquals(0L, state.saved)
        controller.dispatch(intent)
        runCurrent()
        verify(api, times(1)).changeChore(approval, "sid")
        verify(api, never()).changeChore(approval.copy(revision = 5), "sid")
        controller.stop()
    }

    /** 老设备缺少单一时区时，保留其他家务和现有积分，未知时区只能拒绝或撤回。 */
    @Test fun unknownZoneDoesNotBlockOtherPlansOrDecline(): Unit = runTest {
        val user = Membership("me", Couple("pair", status = "active", partnerId = "other"))
        val api = mock(Api::class.java)
        val sync = mock(Sync::class.java)
        val valid = local.copy(revision = 2, rule = 2, points = 1)
        val unsupported = valid.copy(id = "old", zone = "Unknown/City",
            entries = listOf(ChoreEntry(3, valid.start, "me", ChoreAction.Done, 123, 2, 5, 5)))
        val invite = unsupported.copy(id = "new", owner = "other", revision = 1, start = "", entries = emptyList(),
            pending = ChoreProposal(ChoreAction.Invite, "other", 3))
        val decline = ChoreChange("pair", "new", 1, ChoreAction.Decline)
        `when`(sync.member).thenReturn(MutableStateFlow(user))
        `when`(sync.editChores(eq(user.key) ?: "", eq("sid") ?: "", edit())).thenReturn(emptyList())
        `when`(api.events).thenReturn(MutableSharedFlow<Envelope>())
        `when`(api.cardOnline).thenReturn(MutableStateFlow(true))
        `when`(api.chores("sid")).thenReturn(ChoreBook("pair", listOf(valid, unsupported, invite)))
        `when`(api.changeChore(decline, "sid")).thenReturn(ChoreBook("pair", listOf(valid, unsupported)))
        var state = ChoreState()
        val controller = ChoreController(api, sync, { state }, { state = state.it() }, {}, { backgroundScope.launch(block = it) })
        controller.start("sid")
        runCurrent()
        assertTrue(state.online)
        assertEquals(listOf(valid, unsupported, invite), state.rows)
        controller.dispatch(ChoreIntent.Change(invite, ChoreAction.Accept))
        runCurrent()
        verify(api, never()).changeChore(decline.copy(action = ChoreAction.Accept), "sid")
        controller.dispatch(ChoreIntent.Change(invite, ChoreAction.Decline))
        runCurrent()
        assertEquals(listOf(valid, unsupported), state.rows)
        controller.stop()
    }

    /** 对方另发换班申请时暂时无法改分，保留本人输入直到确认实际收到本人申请。 */
    @Test fun unrelatedOfferDoesNotDiscardMyDraft(): Unit {
        val row = local.copy(revision = 3, points = 1)
        val mine = ChoreDraft(row.revision, "8")
        val drafts = ChoreDrafts("me")
        drafts[row] = mine
        val swap = row.copy(revision = 4, pending = ChoreProposal(ChoreAction.Swap, "other"))
        drafts.reconcile(ChoreState(online = true, rows = listOf(swap)))
        assertEquals(mine, drafts[row])
        val sent = row.copy(revision = 6, pending = ChoreProposal(ChoreAction.Propose, "me", 8))
        drafts.reconcile(ChoreState(online = true, rows = listOf(sent)))
        assertNull(drafts[row])
    }

    private fun edit(): (List<Chore>) -> List<Chore> = any<(List<Chore>) -> List<Chore>>() ?: { it }
}
