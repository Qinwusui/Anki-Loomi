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
import java.time.LocalDate

/** 模拟受控失效信号与后端版本。虚拟时间复现权限变更，不读设备或线上数据。 */
@OptIn(ExperimentalCoroutinesApi::class)
class CalendarControllerTest {
    private val date = LocalDate.of(2026, 12, 18)
    private val member = Membership("me", Couple("pair", status = "active", partnerId = "other"))
    private val plan = Plan("值班", date.toString(), "22:00", "07:00", "UTC")
    private val invitation = CalendarItem("id", "other", 1, PlanStatus.Pending, plan)

    @Test fun privateRemindersSurviveSyncButNeverTransferToPartner(): Unit {
        val draft = invitation.copy(owner = "me", revision = 0, status = PlanStatus.Private)
        val mine = draft.copy(revision = 1)
        val saved = PersonalPlan(draft, 15)
        val result = reconcilePlans("me", listOf(saved), listOf(mine, invitation.copy(id = "invite")))
        assertEquals(listOf(saved.copy(item = mine)), result)
        assertTrue(reconcilePlans("me", result, emptyList()).isEmpty())
        val conflict = reconcilePlans("me", listOf(saved), listOf(mine.copy(plan = plan.copy(title = "已改"))))
        assertEquals(2, conflict.size)
        assertNotEquals(conflict.first().item.id, conflict.last().item.id)
        assertEquals(15, conflict.first().minutes)
        assertEquals(0, conflict.last().minutes)
    }

    @Test fun invitationRequiresAcceptanceAndRevocationClearsPeriod(): Unit = runTest {
        val api = mock(Api::class.java)
        val sync = mock(Sync::class.java)
        val online = MutableStateFlow(true)
        val events = MutableSharedFlow<Envelope>(extraBufferCapacity = 8)
        val period = PartnerCycle(true, listOf(CyclePeriod(date.toString(), date.toString())),
            fields = listOf(CycleField.Period))
        `when`(sync.member).thenReturn(MutableStateFlow(member))
        `when`(sync.editCalendar(eqString(member.key), eqString("sid"), editMatcher())).thenReturn(emptyList())
        `when`(api.events).thenReturn(events)
        `when`(api.cardOnline).thenReturn(online)
        `when`(api.partnerCycle("sid")).thenReturn(period, PartnerCycle())
        `when`(api.calendar("sid")).thenReturn(CalendarBook("pair", listOf(invitation)))
        val confirmed = CalendarChange("pair", "id", 1, PlanAction.Accept)
        `when`(api.changeCalendar(confirmed, "sid")).thenReturn(CalendarBook("pair",
            listOf(invitation.copy(status = PlanStatus.Accepted, revision = 2))))
        var state = CalendarState()
        val controller = CalendarController(api, sync, StandardTestDispatcher(testScheduler), { date }, { emptyList() },
            { state }, { state = state.it() }, {}, { backgroundScope.launch(block = it) })
        controller.dispatch(CalendarIntent.Start("sid", false))
        runCurrent()
        assertEquals(listOf(invitation), state.inbox)
        assertTrue(state.all.isEmpty())
        assertEquals(listOf(date), state.partnerDays)
        events.emit(Envelope("cycle.changed", couple_id = "pair"))
        runCurrent()
        assertTrue(state.partnerDays.isEmpty())
        repeat(2) { controller.dispatch(CalendarIntent.Remote(invitation, PlanAction.Accept)) }
        runCurrent()
        verify(api, times(1)).changeCalendar(confirmed, "sid")
        assertTrue(state.inbox.isEmpty())
        assertEquals(0, state.all.single().minutes)
        controller.stop()
        runCurrent()
        assertTrue(state.all.isEmpty())
        assertEquals(0, events.subscriptionCount.value)
    }

    private fun eqString(value: String): String = eq(value) ?: value
    private fun editMatcher(): (List<PersonalPlan>) -> List<PersonalPlan> =
        any<(List<PersonalPlan>) -> List<PersonalPlan>>() ?: { it }
}
