package com.anki.loomi.anniversary

import com.anki.loomi.model.*
import com.anki.loomi.network.Api
import com.anki.loomi.network.Envelope
import com.anki.loomi.sync.Sync
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test
import org.mockito.Mockito.*

/** 断开和冲突不会重发投入或把个人计划发布出去。 */
@OptIn(ExperimentalCoroutinesApi::class)
class HabitControllerTest {
    /** 旧服务与错误配对均隐藏邀请及积分。投入失败不会重试。 */
    @Test fun legacyFallbackAndConflict(): Unit = runTest {
        val me = Membership("me", Couple("pair", status = "active", partnerId = "other"))
        val api = mock(Api::class.java)
        val sync = mock(Sync::class.java)
        val online = MutableStateFlow(true)
        val local = Habit("local", "me", HabitRule("晨读", "UTC"), "2026-12-25")
        val offer = local.copy(id = "inv", owner = "other", revision = 1, start = "")
        val book = HabitBook("pair", 1, listOf(offer), 8, 0, 8, 0)
        val cmd = HabitChange("pair", "op", 1, HabitAction.Give, amount = 5)
        `when`(sync.member).thenReturn(MutableStateFlow(me))
        `when`(sync.editHabits(eq(me.key) ?: "", eq("sid") ?: "", edit())).thenReturn(listOf(local))
        `when`(api.events).thenReturn(MutableSharedFlow<Envelope>())
        `when`(api.cardOnline).thenReturn(online)
        `when`(api.habits("sid")).thenAnswer { throw RequestFailure(404, "") }
            .thenReturn(book, book.copy(revision = 2, available = 4), book.copy(couple = "stale"))
        `when`(api.changeHabit(cmd, "sid")).thenAnswer { throw RequestFailure(409, "") }
        var state = HabitState()
        val controller = HabitController(api, sync, { state }, { state = state.it() }, { fail("false success") },
            { backgroundScope.launch(block = it) })
        controller.start("sid")
        runCurrent()
        assertNull(state.book)
        assertTrue(state.problem.isEmpty())
        assertEquals(listOf(local), state.local)
        val give = HabitIntent.Give("op", 1, 5)
        controller.dispatch(give)
        controller.dispatch(HabitIntent.Refresh)
        runCurrent()
        assertEquals(listOf(offer), state.inbox("me"))
        controller.dispatch(give)
        runCurrent()
        assertEquals(4L, state.book!!.available)
        assertTrue(state.problem.isNotEmpty())
        controller.dispatch(give)
        runCurrent()
        verify(api, times(1)).changeHabit(cmd, "sid")
        online.value = false
        runCurrent()
        assertNull(state.book)
        online.value = true
        runCurrent()
        assertNull(state.book)
        controller.stop()
        assertTrue(state.local.isEmpty())
    }

    /** 写入期间收到伙伴更新，冲突重读后的合并刷新不能吞掉待核对提示。 */
    @Test fun conflictSurvivesPendingRefresh(): Unit = runTest {
        val me = Membership("me", Couple("pair", status = "active", partnerId = "other"))
        val api = mock(Api::class.java)
        val sync = mock(Sync::class.java)
        val book = HabitBook("pair", 1, emptyList(), 8, 0, 8, 0)
        val cmd = HabitChange("pair", "op", 1, HabitAction.Give, amount = 5)
        `when`(sync.member).thenReturn(MutableStateFlow(me))
        `when`(sync.editHabits(eq(me.key) ?: "", eq("sid") ?: "", edit())).thenReturn(emptyList())
        `when`(api.events).thenReturn(MutableSharedFlow<Envelope>())
        `when`(api.cardOnline).thenReturn(MutableStateFlow(true))
        `when`(api.habits("sid")).thenReturn(book, book.copy(revision = 2), book.copy(revision = 3))
        `when`(api.changeHabit(cmd, "sid")).thenAnswer { throw RequestFailure(409, "") }
        var state = HabitState()
        val controller = HabitController(api, sync, { state }, { state = state.it() }, { fail("false success") },
            { backgroundScope.launch(block = it) })
        controller.start("sid")
        runCurrent()
        controller.dispatch(HabitIntent.Give("op", 1, 5))
        controller.dispatch(HabitIntent.Refresh)
        runCurrent()
        assertEquals(3L, state.book!!.revision)
        assertTrue(state.problem.isNotEmpty())
        controller.stop()
        controller.start("sid")
        runCurrent()
        assertTrue(state.issue.isNotEmpty())
        controller.dispatch(HabitIntent.Reviewed)
        assertTrue(state.issue.isEmpty())
        verify(api, times(1)).changeHabit(cmd, "sid")
        controller.stop()
    }

    /** 同一配对的另一人快照也不能当作本人余额使用。 */
    @Test fun couponRejectsOtherViewer(): Unit = runTest {
        val me = Membership("me", Couple("pair", status = "active", partnerId = "other"))
        val api = mock(Api::class.java)
        val sync = mock(Sync::class.java)
        val book = HabitBook("pair", 1, emptyList(), 8, 0, 8, 0, coupons = CouponWallet("other"))
        `when`(sync.member).thenReturn(MutableStateFlow(me))
        `when`(sync.editHabits(eq(me.key) ?: "", eq("sid") ?: "", edit())).thenReturn(emptyList())
        `when`(api.events).thenReturn(MutableSharedFlow<Envelope>())
        `when`(api.cardOnline).thenReturn(MutableStateFlow(true))
        `when`(api.habits("sid")).thenReturn(book)
        var state = HabitState()
        val controller = HabitController(api, sync, { state }, { state = state.it() }, { fail("false success") },
            { backgroundScope.launch(block = it) })
        controller.start("sid")
        runCurrent()
        assertNull(state.book)
        assertTrue(state.issue.isNotEmpty())
        controller.stop()
    }

    /** 旧服、断线、换号和过期操作拒绝提交，丢回执重连只读，不重复扣分。 */
    @Test fun couponReconnectReconcilesWithoutResending(): Unit = runTest {
        val me = Membership("me", Couple("pair", status = "active", partnerId = "other"))
        val api = mock(Api::class.java)
        val sync = mock(Sync::class.java)
        val members = MutableStateFlow(me)
        val online = MutableStateFlow(true)
        val old = HabitBook("pair", 1, emptyList(), 8, 0, 8, 0)
        val wallet = CouponWallet("me", listOf(CouponRule("r", "other", "早餐", 5, approved = true)))
        val book = old.copy(coupons = wallet)
        val done = wallet.copy(tickets = listOf(Coupon("ticket", "r", "me", 5, 1, false, CouponState.Ready)))
        val order = CouponOrder(CouponAction.Buy, ruleId = "r")
        val cmd = HabitChange("pair", "ticket", 1, HabitAction.Coupon, coupon = order)
        val buy = HabitIntent.Exchange("pair", "me", 1, "ticket", order)
        `when`(sync.member).thenReturn(members)
        `when`(sync.editHabits(eq(me.key) ?: "", eq("sid") ?: "", edit())).thenReturn(emptyList())
        `when`(api.events).thenReturn(MutableSharedFlow<Envelope>())
        `when`(api.cardOnline).thenReturn(online)
        `when`(api.habits("sid")).thenReturn(old, book, book.copy(revision = 2, available = 3, coupons = done))
        `when`(api.changeHabit(cmd, "sid")).thenAnswer { throw RequestFailure(503, "") }
        var state = HabitState()
        val controller = HabitController(api, sync, { state }, { state = state.it() }, { fail("false success") },
            { backgroundScope.launch(block = it) })
        controller.start("sid")
        runCurrent()
        controller.dispatch(buy)
        controller.dispatch(HabitIntent.Refresh)
        runCurrent()
        assertEquals(book, state.book)
        controller.dispatch(buy.copy(couple = "stale"))
        controller.dispatch(buy.copy(viewer = "other"))
        controller.dispatch(buy.copy(revision = 0))
        members.value = me.copy(uid = "other")
        controller.dispatch(buy)
        runCurrent()
        verify(api, never()).changeHabit(cmd, "sid")
        members.value = me
        controller.dispatch(buy)
        controller.dispatch(buy)
        runCurrent()
        assertNull(state.book)
        assertTrue(state.issue.isNotEmpty())
        online.value = false
        runCurrent()
        controller.dispatch(buy)
        online.value = true
        runCurrent()
        assertEquals(3L, state.book!!.available)
        controller.dispatch(buy)
        runCurrent()
        verify(api, times(1)).changeHabit(cmd, "sid")
        controller.stop()
    }

    /** 本机读取失败时保留已核对过的旧快照，重试期间不得提前标为已同步。 */
    @Test fun couponRefreshKeepsWarningUntilServerRead(): Unit = runTest {
        val me = Membership("me", Couple("pair", status = "active", partnerId = "other"))
        val api = mock(Api::class.java)
        val sync = mock(Sync::class.java)
        val old = HabitBook("pair", 1, emptyList(), 8, 0, 8, 0, coupons = CouponWallet("me"))
        val next = old.copy(revision = 2, available = 5)
        `when`(sync.member).thenReturn(MutableStateFlow(me))
        `when`(sync.editHabits(eq(me.key) ?: "", eq("sid") ?: "", edit()))
            .thenReturn(emptyList()).thenThrow(IllegalStateException()).thenReturn(emptyList())
        `when`(api.events).thenReturn(MutableSharedFlow<Envelope>())
        `when`(api.cardOnline).thenReturn(MutableStateFlow(true))
        `when`(api.habits("sid")).thenReturn(old, next)
        var state = HabitState()
        val controller = HabitController(api, sync, { state }, { state = state.it() }, { fail("false success") },
            { backgroundScope.launch(block = it) })
        controller.start("sid")
        runCurrent()
        controller.dispatch(HabitIntent.Refresh)
        runCurrent()
        assertEquals(old, state.book)
        assertTrue(state.failure.isNotEmpty())
        controller.dispatch(HabitIntent.Refresh)
        assertTrue(state.busy)
        assertTrue(state.failure.isNotEmpty())
        runCurrent()
        assertEquals(next, state.book)
        assertTrue(state.issue.isEmpty())
        controller.stop()
    }

    /** 旧确认与跨账号请求无效，回执缺失只刷新，不能重发或提示成功。 */
    @Test fun cottageLostReceiptAndStaleQuote(): Unit = runTest {
        val me = Membership("me", Couple("pair", status = "active", partnerId = "other"))
        val api = mock(Api::class.java)
        val sync = mock(Sync::class.java)
        val members = MutableStateFlow(me)
        val old = HabitBook("pair", 4, emptyList(), 0, 3, 0, 0, coupons = CouponWallet("me"))
        val room = Cottage("2026-12-20", listOf(Decoration("Lantern", 3)))
        val book = old.copy(cottage = room)
        val order = CottageOrder(CottageAction.Buy, item = "Lantern", price = 3, pool = 3)
        val buy = HabitIntent.Visit("pair", "me", 4, "op", order)
        val cmd = HabitChange("pair", "op", 4, HabitAction.Cottage, cottage = order)
        val paid = book.copy(revision = 5, pool = 0, cottage = room.copy(
            purchases = listOf(DecorationReceipt("op", "me", "Lantern", 3, 123))))
        `when`(sync.member).thenReturn(members)
        `when`(sync.editHabits(eq(me.key) ?: "", eq("sid") ?: "", edit())).thenReturn(emptyList())
        `when`(api.events).thenReturn(MutableSharedFlow<Envelope>())
        `when`(api.cardOnline).thenReturn(MutableStateFlow(true))
        `when`(api.habits("sid")).thenReturn(old, book, paid, paid.copy(coupons = null))
        `when`(api.changeHabit(cmd, "sid")).thenAnswer { throw RequestFailure(503, "") }
        var state = HabitState()
        val controller = HabitController(api, sync, { state }, { state = state.it() }, { fail("false success") },
            { backgroundScope.launch(block = it) })
        controller.start("sid")
        runCurrent()
        controller.dispatch(buy)
        controller.dispatch(HabitIntent.Refresh)
        runCurrent()
        assertEquals(book, state.book)
        controller.dispatch(buy.copy(viewer = "other"))
        controller.dispatch(buy.copy(couple = "other"))
        controller.dispatch(buy.copy(revision = 3))
        controller.dispatch(buy.copy(order = order.copy(price = 2)))
        members.value = me.copy(uid = "other")
        controller.dispatch(buy)
        runCurrent()
        assertEquals(book, state.book)
        members.value = me
        controller.dispatch(buy)
        controller.dispatch(buy)
        runCurrent()
        assertNull(state.book)
        assertTrue(state.issue.isNotEmpty())
        controller.dispatch(HabitIntent.Refresh)
        runCurrent()
        assertEquals(paid, state.book)
        controller.dispatch(buy)
        runCurrent()
        verify(api, times(1)).changeHabit(cmd, "sid")
        controller.dispatch(HabitIntent.Refresh)
        runCurrent()
        assertNull(state.book)
        controller.stop()
    }

    private fun edit(): (List<Habit>) -> List<Habit> = any<(List<Habit>) -> List<Habit>>() ?: { it }
}
