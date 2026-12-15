package com.anki.loomi.sync

import org.junit.Test
import org.junit.Assert.*
import com.anki.loomi.model.*
import kotlinx.coroutines.test.runTest
import java.time.LocalDate
import java.io.IOException

class ScheduleTest {
    @Test fun lunarNewYearAndAutumnFestival() {
        val spring = Entry(calendarType = "lunar", lunarMonth = 1, lunarDay = 1)
        assertEquals(1L, anniversaryDays(spring, LocalDate.parse("2025-01-28")))
        assertEquals(0L, anniversaryDays(spring, LocalDate.parse("2026-02-17")))
        val autumn = spring.copy(lunarMonth = 8, lunarDay = 15)
        assertEquals(0L, anniversaryDays(autumn, LocalDate.parse("2024-09-17")))
    }

    @Test fun leapDayUsesNextRealLeapDay() {
        val date = Entry(dateStr = "2020-02-29")
        assertEquals(366L, anniversaryDays(date, LocalDate.parse("2023-02-28")))
        assertEquals(0L, anniversaryDays(date, LocalDate.parse("2024-02-29")))
    }

    @Test fun rolloverAndIndividualOffsets() {
        val date = Entry(dateStr = "2018-01-01")
        for (d in 0L..9L) {
            val today = LocalDate.parse("2027-01-01").minusDays(d)
            assertEquals(if (d.toInt() in offsets) d else null, due(date, today))
            assertEquals(if (d == 3L) d else null, due(date.copy(remindDaysJson = "[3]"), today))
        }
    }

    @Test fun retryAfterLostResponsePreservesCommittedIdentity() = runTest {
        val server = mutableMapOf<String, Message>()
        val body = codec.encodeToString(Outgoing(messageKey(), "text", "a"))
        suspend fun send(value: Outgoing): Message = server.getOrPut(value.clientMsgId) {
            Message(clientMsgId = value.clientMsgId, seq = server.size + 1L)
        }
        try { deliver(codec.decodeFromString(body)) { send(it); throw IOException() }; fail() }
        catch (_: IOException) { assertEquals(1, server.size) }
        val row = deliver(codec.decodeFromString(body), ::send)
        assertEquals(1L, row.seq)
        assertEquals(1, server.size)
    }

    @Test fun rejectsUnrelatedAcknowledgement() = runTest {
        try { deliver(Outgoing("a", "text")) { Message(clientMsgId = "b") }; fail() }
        catch (e: IllegalStateException) { assertNotNull(e.message) }
    }
}
