package com.anki.loomi.home

import java.time.LocalDate
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Test

class HomeDatesTest {
    private val today = LocalDate.of(2026, 12, 15)

    @Test fun meetingDefaultsAndExpiredDatesUseToday() {
        assertEquals(today, initialMeetingDate("", today))
        assertEquals(today, initialMeetingDate("2026-12-14", today))
        assertEquals(today, initialMeetingDate("not-a-date", today))
        assertEquals(today, initialMeetingDate("2026-12-15", today))
        assertEquals(LocalDate.of(2026, 12, 29), initialMeetingDate("2026-12-29", today))
    }

    @Test fun capsuleRequiresTomorrowOrLater() {
        assertEquals(LocalDate.of(2026, 12, 16), initialCapsuleDate("", today))
        assertEquals(LocalDate.of(2026, 12, 16), initialCapsuleDate("2026-12-15", today))
        assertEquals(LocalDate.of(2026, 12, 16), initialCapsuleDate("2026-12-01", today))
        assertEquals(LocalDate.of(2026, 12, 30), initialCapsuleDate("2026-12-30", today))
    }

    @Test fun materialDatePickerMillisRoundTripInUtc() {
        val date = LocalDate.of(2027, 3, 1)
        assertEquals(date, pickerMillisToDate(dateToPickerMillis(date)))
        assertEquals(0L, dateToPickerMillis(date) % 86_400_000L)
    }

    @Test fun selectableDatesEnforceMinimum() {
        val range = FromDateSelectableDates(today)
        assertEquals(false, range.isSelectableDate(dateToPickerMillis(today.minusDays(1))))
        assertEquals(true, range.isSelectableDate(dateToPickerMillis(today)))
        assertEquals(true, range.isSelectableDate(dateToPickerMillis(today.plusDays(1))))
        assertEquals(false, range.isSelectableYear(2025))
        assertEquals(true, range.isSelectableYear(2026))
    }

    @Test fun displayDateIncludesWeekday() {
        assertEquals("2026年12月15日 周二", displayDate(today))
        assertNotEquals("2026年12月15日", displayDate(today))
    }
}
