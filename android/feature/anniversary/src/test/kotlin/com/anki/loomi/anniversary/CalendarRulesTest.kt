package com.anki.loomi.anniversary

import com.anki.loomi.model.*
import org.junit.Assert.*
import org.junit.Test
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/** 同一期跨时区和单次改动后仍以源日为身份。 */
class CalendarRulesTest {
    private val day = LocalDate.parse("2026-01-31")
    private val zone = ZoneId.of("Asia/Shanghai")
    private val shift = Plan("夜班", day.toString(), "22:00", "06:00", zone.id, PlanKind.Shift, Rhythm.Monthly)

    @Test fun overnightAndMonthEndStayAnchored(): Unit {
        val window = shift.occurrences(day.plusDays(1), day.plusMonths(2), zone)
        assertEquals(listOf(day, day.plusMonths(1), day.plusMonths(2)), window.map { it.anchor })
        assertEquals("2026-02-01T06:00", window.first().end.toLocalDateTime().toString())
        assertEquals("2026-01-31T14:00", shift.occurrences(day, day, ZoneId.of("UTC")).single().start.toLocalDateTime().toString())
    }

    @Test fun rotationAndSingleChanges(): Unit {
        val pattern = shift.copy(rhythm = Rhythm.Rotation, rotation = "1100", end = "23:00")
        val edits = listOf(DayChange("2026-02-01"), DayChange("2026-01-31", "2026-02-08", "08:00", "10:00"))
        val changed = pattern.copy(changes = edits)
        val result = changed.occurrences(day, day.plusDays(8), zone)
        assertEquals(listOf(4L, 5L, 0L, 8L), result.map { it.anchor.toEpochDay() - day.toEpochDay() })
        assertEquals(8, changed.occurrences(day.plusDays(8), day.plusDays(8), zone).first().start.hour)
        assertFalse(pattern.copy(rotation = "000").valid())
        assertFalse(pattern.copy(changes = edits + edits).valid())
        assertFalse(pattern.copy(zone = "wrong").valid())
    }

    @Test fun weekdaysWeeklyAndDstGap(): Unit {
        val ny = ZoneId.of("America/New_York")
        val p = shift.copy(zone = ny.id, date = "2026-03-01", start = "02:30", end = "03:00", rhythm = Rhythm.Weekly)
        val first = LocalDate.parse(p.date)
        val weeks = p.occurrences(first, first.plusWeeks(2), ny)
        assertEquals(listOf(2, 3, 2), weeks.map { it.start.hour })
        assertEquals(4, weeks[1].end.hour)
        assertEquals(5, p.copy(rhythm = Rhythm.Weekdays).occurrences(first, first.plusWeeks(1), ny).size)
        assertTrue(p.occurrences(first, first, ZoneId.of("UTC")).single().start.toInstant() == Instant.parse("2026-03-01T07:30:00Z"))
    }

    @Test fun onlyExplicitPeriodDaysAreReadOnly(): Unit {
        val p = PartnerCycle(true, listOf(CyclePeriod("2026-01-29")), fields = listOf(CycleField.Period),
            visibleFrom = day.toString(), visibleThrough = "2026-02-01")
        assertEquals(listOf(day, day.plusDays(1)), p.periodDays(day.minusWeeks(1), day.plusWeeks(1)))
        assertTrue(p.copy(fields = listOf(CycleField.Expected)).periodDays(day, day).isEmpty())
        assertTrue(p.copy(authorized = false).periodDays(day, day).isEmpty())
        assertTrue(p.copy(visibleFrom = "bad").periodDays(day, day).isEmpty())
        assertTrue(p.copy(visibleThrough = "").periodDays(day, day).isEmpty())
        val ended = p.copy(visibleThrough = "", periods = listOf(CyclePeriod("2026-01-30", "2026-01-31")))
        assertEquals(listOf(day), ended.periodDays(day.minusWeeks(1), day))
    }

    @Test fun reminderWindowAndReentry(): Unit {
        val item = CalendarItem("id", "me", 0, PlanStatus.Private, shift)
        val alarm = PersonalPlan(item, 30)
        val now = Instant.parse("2026-01-31T13:30:00Z")
        assertNull(alarm.due(now.minusSeconds(1)))
        assertEquals(day, alarm.due(now))
        assertNull(alarm.copy(delivered = listOf(day.toString())).due(now))
        assertNull(alarm.due(now.plusSeconds(1801)))
        assertNull(alarm.copy(minutes = 0).due(now))
    }
}
