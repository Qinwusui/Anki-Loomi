package com.anki.loomi.sync

import com.anki.loomi.model.*
import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate
import java.time.ZoneId

/** 双向比对使用原始日期锚点，不能用标题或当前月份代替身份。 */
class DeviceCalendarTest {
    private val date = LocalDate.parse("2026-12-18")
    private val ny = ZoneId.of("America/New_York")
    private val plan = Plan("夜班", date.toString(), "22:00", "07:00", ny.id)
    private val item = CalendarItem("one", "me", 0, PlanStatus.Private, plan)
    private val local = PersonalPlan(item, 30)
    private val first = deviceChanges("me", listOf(local), emptyList(), emptyList(), date, ny).single()
    private val event = DeviceEvent(5, first.token, first.app!!)
    private val base = DeviceLink(item.id, first.anchor, event.id, event.tag, event.slot!!)
    private fun compare(rows: List<PersonalPlan>, events: List<DeviceEvent>, links: List<DeviceLink> = listOf(base)) =
        deviceChanges("me", rows, events, links, date, ny)

    @Test fun importedOnceAndLostExportReceiptNeverDuplicate(): Unit {
        assertTrue(compare(listOf(local), listOf(event)).isEmpty())
        val lost = compare(listOf(local), listOf(event), emptyList()).single()
        assertEquals(event, lost.event)
        assertEquals(DeviceDifference.Recover, lost.difference)
        val offer = compare(emptyList(), listOf(event.copy(tag = null)), emptyList()).single()
        assertEquals(DeviceDifference.Import, offer.difference)
        assertEquals(plan, offer.importPlan(null))
        assertEquals(9 * 3600000L, event.slot!!.end - event.slot.start)
    }

    @Test fun bothChangedShowsBothAndStaleSlotCannotBeMistakenForDeletion(): Unit {
        val moved = event.copy(slot = event.slot!!.copy(title = "系统", start = event.slot.start + 31 * 86400000L,
            end = event.slot.end + 31 * 86400000L))
        val mine = local.copy(item = item.copy(plan = plan.copy(title = "本机")))
        val change = compare(listOf(mine), listOf(moved)).single()
        assertEquals(DeviceDifference.Conflict, change.difference)
        assertEquals("本机", change.app!!.title)
        assertEquals("系统", change.event!!.slot!!.title)
        assertEquals("2027-01-18", change.importPlan(mine.item)!!.date)
        assertTrue(compare(listOf(local), listOf(event.copy(slot = null))).isEmpty())
    }

    /** 系统删除后重建即使丢回执，唯一稳定标识也能重新核对。 */
    @Test fun recreatedRowRecoversWithOrWithoutPriorSystemToken(): Unit {
        for (previous in listOf(base, base.copy(tag = null), base.copy(tag = "previous-id"))) {
            val restored = compare(listOf(local), listOf(event.copy(id = 8)), listOf(previous)).single()
            assertEquals(DeviceDifference.Recover, restored.difference)
            assertEquals(8L, restored.event!!.id)
        }
        assertTrue(compare(listOf(local), listOf(event.copy(id = 8), event.copy(id = 9))).isEmpty())
        val changed = compare(listOf(local), listOf(event.copy(id = 8, slot = event.slot!!.copy(title = "变更"))))
        assertEquals(DeviceDifference.Import, changed.single().difference)
    }

    /** 旧期次不能覆盖同 ID 的新单次安排，也不能改变另一种不兼容的循环规则。 */
    @Test fun staleSeriesAnchorNeverOverwritesSinglePlan(): Unit {
        val series = item.copy(plan = plan.copy(rhythm = Rhythm.Weekly))
        val firstWeek = compare(listOf(PersonalPlan(series)), emptyList(), emptyList()).first()
        val link = base.copy(anchor = firstWeek.anchor, tag = firstWeek.token)
        val previous = event.copy(tag = firstWeek.token)
        val current = item.copy(plan = plan.copy(title = "保留单次"))
        val offer = compare(listOf(PersonalPlan(current)), listOf(previous), listOf(link))
            .single { it.anchor.isNotEmpty() }
        assertFalse(offer.importable)
        assertThrows(IllegalArgumentException::class.java) { offer.importPlan(current) }
    }

    @Test fun deletedOnEitherSideIsAnExplicitDecision(): Unit {
        val system = compare(listOf(local), emptyList()).single()
        assertEquals(DeviceDifference.Delete, system.difference)
        assertNull(system.importPlan(item))
        assertEquals(DeviceDifference.Delete, compare(emptyList(), listOf(event)).single().difference)
        assertEquals(DeviceDifference.Conflict,
            compare(emptyList(), listOf(event.copy(slot = event.slot!!.copy(title = "edited")))).single().difference)
    }

    @Test fun repeatMovesAndCancellationsLeaveSeriesIntact(): Unit {
        val weekly = item.copy(plan = plan.copy(rhythm = Rhythm.Weekly))
        val week = compare(listOf(PersonalPlan(weekly)), emptyList(), emptyList()).first()
        val row = event.copy(tag = week.token)
        val link = base.copy(anchor = week.anchor, tag = week.token)
        val moved = row.copy(slot = row.slot!!.copy(start = row.slot.start + 3600000))
        val edit = compare(listOf(PersonalPlan(weekly)), listOf(moved), listOf(link)).first { it.anchor == week.anchor }
        val changed = edit.importPlan(weekly)!!
        assertEquals(listOf(DayChange("2026-12-18", "2026-12-18", "23:00", "07:00")), changed.changes)
        val cancel = compare(listOf(PersonalPlan(weekly)), emptyList(), listOf(link)).first { it.anchor == week.anchor }
        assertEquals(listOf(DayChange("2026-12-18")), cancel.importPlan(weekly)!!.changes)
    }

    @Test fun pendingPartnerOrAmbiguousEventIsExcluded(): Unit {
        for (row in listOf(item.copy(owner = "partner"), item.copy(status = PlanStatus.Pending))) {
            assertTrue(compare(listOf(PersonalPlan(row)), listOf(event)).isEmpty())
        }
        assertTrue(compare(listOf(local), listOf(event, event.copy(id = 7))).isEmpty())
        assertTrue(compare(listOf(local), listOf(event.copy(tag = "other"))).isEmpty())
        assertTrue(compare(listOf(local), listOf(event.copy(slot = event.slot!!.copy(end = event.slot.end + 1)))).single()
            .let { runCatching { it.importPlan(item) }.isFailure })
    }
}
