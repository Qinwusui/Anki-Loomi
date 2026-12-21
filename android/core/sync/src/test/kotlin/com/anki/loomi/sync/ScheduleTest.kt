package com.anki.loomi.sync

import org.junit.Test
import org.junit.Assert.*
import com.anki.loomi.model.*
import kotlinx.coroutines.test.runTest
import java.time.LocalDate
import java.time.Instant
import java.io.IOException

class ScheduleTest {
    /** 09:00 准点提醒不提前，延迟时在日程内最多一次，旧的关闭状态保持关闭。 */
    @Test fun atStartAlarmUsesTheRequestedMinute(): Unit {
        val plan = Plan("取件", "2026-12-21", "09:00", "10:00", "Asia/Taipei")
        val legacy = PersonalPlan(CalendarItem("id", "me", 0, PlanStatus.Private, plan))
        val encoded = codec.encodeToString(legacy).dropLast(1) + ""","atStart":true}"""
        val row = codec.decodeFromString<PersonalPlan>(encoded)
        val due = Instant.parse("2026-12-21T01:00:00Z")
        assertNull(nextPlanReminder(listOf(legacy), due.minusSeconds(100)))
        assertEquals(due, nextPlanReminder(listOf(row), due.minusSeconds(100)))
        assertNull(row.due(due.minusSeconds(1)))
        assertEquals(LocalDate.parse("2026-12-21"), row.due(due))
        val delivered = deliverPlanReminders(listOf(row), due.plusSeconds(63)) { it == 1 }
        assertEquals(listOf("2026-12-21"), delivered.single().delivered)
        assertNull(delivered.single().due(due.plusSeconds(64)))
        assertNull(row.due(due.plusSeconds(3600)))
    }

    /** 一次登记全部已到期锚点，不影响几分钟后另一个提醒。 */
    @Test fun everyDueOccurrenceIsMergedAndFutureAlarmIsStillQueued(): Unit {
        val now = Instant.parse("2026-12-21T08:00:00Z")
        val weekdays = Plan("排班", "2026-12-21", "09:00", "10:00", "UTC", rhythm = Rhythm.Weekdays)
        val item = CalendarItem("first", "me", 0, PlanStatus.Private, weekdays)
        val once = item.copy(id = "second", plan = weekdays.copy(start = "08:06", rhythm = Rhythm.Once))
        val rows = listOf(PersonalPlan(item, 10080), PersonalPlan(once, 1))
        val times = mutableListOf<Int>()
        val delivered = deliverPlanReminders(rows, now) { times.add(it) }
        assertEquals(listOf(5), times)
        assertEquals(listOf("2026-12-21", "2026-12-22", "2026-12-23", "2026-12-24", "2026-12-25"),
            delivered.first().delivered)
        assertEquals(delivered, deliverPlanReminders(delivered, now) { fail("重复投递"); false })
        val next = Instant.parse("2026-12-21T08:05:00Z")
        assertEquals(next, nextPlanReminder(delivered, now))
        assertEquals(rows, deliverPlanReminders(rows, now) { false })
        assertEquals(next, nextPlanReminder(rows, now))
        assertEquals(listOf("2026-12-21"), deliverPlanReminders(delivered, next) { it == 1 }.last().delivered)
    }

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
