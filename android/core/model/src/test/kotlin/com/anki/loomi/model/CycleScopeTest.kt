package com.anki.loomi.model

import java.time.LocalDate
import org.junit.Assert.*
import org.junit.Test

/** 共享日期按自然月计算，私人备注从不随其他字段隐式开启。 */
class CycleScopeTest {
    private val today = LocalDate.of(2024, 5, 31)
    private val since = defaultCycleScope(today)
    private val notes = since.copy(fields = listOf(CycleField.Note))

    @Test fun initialChoiceHasOnlyDatesAndFixedStart() {
        assertEquals(listOf(CycleField.Period, CycleField.Expected), since.fields)
        assertEquals(today, since.visibleFrom(today.plusDays(12)))
        assertFalse(since.needsNoteConfirmation(null, today))
    }

    @Test fun calendarWindowsRollAndClampAcrossLeapYears() {
        val last3 = notes.copy(history = CycleHistory.Last3, start = "")
        assertEquals(LocalDate.of(2024, 2, 29), last3.visibleFrom(today))
        assertEquals(LocalDate.of(2024, 3, 1), last3.visibleFrom(today.plusDays(1)))
        assertEquals(LocalDate.of(2023, 11, 30), last3.copy(history = CycleHistory.Last6).visibleFrom(today))
    }

    @Test fun notesNeedConsentWhenHistoryExpandsOrCanGrowInFuture() {
        val last3 = notes.copy(history = CycleHistory.Last3, start = "")
        val last6 = last3.copy(history = CycleHistory.Last6)
        val all = last3.copy(history = CycleHistory.All)
        assertTrue(notes.needsNoteConfirmation(null, today))
        assertTrue(notes.needsNoteConfirmation(since, today))
        assertTrue(last6.needsNoteConfirmation(last3, today))
        assertTrue(notes.needsNoteConfirmation(last3, today))
        assertTrue(all.needsNoteConfirmation(last6, today))
        assertFalse(last3.needsNoteConfirmation(all, today))
        assertFalse(notes.needsNoteConfirmation(notes, today))
        assertFalse(since.needsNoteConfirmation(all, today))
        val custom = notes.copy(history = CycleHistory.Custom, start = "2024-05-20")
        assertTrue(custom.needsNoteConfirmation(notes, today))
        assertFalse(notes.needsNoteConfirmation(custom, today))
        assertTrue(notes.copy(offsetMinutes = notes.offsetMinutes + 60).needsNoteConfirmation(notes, today))
    }

    @Test fun allWireNamesMatchAndPreserveAuthorization() {
        assertEquals(11, CycleField.entries.size)
        for (field in CycleField.entries) {
            assertEquals("\"${field.wire}\"", codec.encodeToString(field))
        }
        for (history in CycleHistory.entries) {
            assertEquals("\"${history.wire}\"", codec.encodeToString(history))
        }
        val book = CycleBook(sharing = true, scope = since)
        assertEquals(book, codec.decodeFromString<CycleBook>(codec.encodeToString(book)))
    }
}
