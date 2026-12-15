package com.anki.loomi.anniversary

import java.time.LocalDate
import org.junit.Assert.*
import org.junit.Test

class DisplayTest {
    @Test fun dateMatchesHomeAndHandlesInvalidData() {
        val today = LocalDate.of(2026, 12, 15)
        assertEquals(1L, loveDays(today.toString(), today))
        assertEquals(529L, loveDays("2025-07-05", today))
        assertNull(loveDays("", today))
        assertNull(loveDays("2026-02-29", today))
    }

    @Test fun remindersMatchScheduler() {
        assertEquals("提前 7 天 / 提前 3 天 / 提前 1 天 / 当天", reminderLabel("null"))
        assertEquals("未开启提醒", reminderLabel("[]"))
        assertEquals("提前 3 天 / 当天", reminderLabel("[3,0]"))
        assertEquals("提醒待核对", reminderLabel("???"))
    }
}
