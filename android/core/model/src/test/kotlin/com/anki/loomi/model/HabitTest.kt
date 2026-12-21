package com.anki.loomi.model

import java.time.Instant
import java.time.LocalDate
import org.junit.Assert.*
import org.junit.Test

/** 目标时区跨年，私人奖励、连续天数和共同记录各自独立。 */
class HabitTest {
    private val first = LocalDate.parse("2026-12-31")
    private val rule = HabitRule("走路", "Asia/Shanghai", reward = "电影")
    private val habit = Habit("id", "me", rule, first.toString())

    /** 实际服务端省略空频率字段。每日为默认值也要显式发给服务端。 */
    @Test fun wireKeepsDefaultDaysAndSkipsOtherModes(): Unit {
        val wire = codec.encodeToString(HabitChange("pair", "id", 0, HabitAction.Invite, rule = rule))
        assertTrue(wire.contains("\"weekdays\":[1,2,3,4,5,6,7]"))
        val book = codec.decodeFromString<HabitBook>("""{"couple":"pair","revision":1,"items":[
            {"id":"id","owner":"me","revision":1,"start":"","rule":{"title":"读书","zone":"UTC","weekly":3,"points":5}}
        ],"available":0,"pool":0,"chorePoints":0,"habitPoints":0}""")
        assertTrue(book.items.single().rule.valid(first))
    }

    /** 任一方暂停后保留共同连续，补签只能落在暂停区间外。 */
    @Test fun sharedPausesAndFixedSchedule(): Unit {
        val monday = first.plusDays(4)
        val friday = first.plusDays(1)
        val fixed = rule.copy(weekdays = listOf(1, 4, 5))
        val marks = listOf(first, monday).flatMap { day ->
            listOf("me", "other").map { who -> HabitMark(who, day.toString()) }
        }
        val plan = habit.copy(rule = fixed, revision = 7, marks = marks,
            pauses = listOf(HabitPause("other", friday.toString(), monday.toString())))
        assertFalse(plan.canMark("other", friday, monday))
        assertTrue(plan.canMark("me", friday, monday))
        assertEquals(2, plan.progress("me", monday).together)
        assertEquals(1, plan.progress("me", monday).streak)
        assertEquals(2, plan.progress("other", monday).streak)
        assertEquals(1, plan.copy(pauses = emptyList()).progress("other", monday).together)
        val weekly = plan.copy(rule = fixed.copy(weekdays = emptyList(), weekly = 1))
        assertEquals(2, weekly.progress("other", monday).weeks)
    }

    /** 暂停日不打断连续，恢复后允许补签从而修复过往间断。 */
    @Test fun pauseAndMakeup(): Unit {
        assertEquals(first, habit.day(Instant.parse("2026-12-30T16:01:00Z")))
        val tomorrow = first.plusDays(1)
        val last = first.plusDays(4)
        val paused = habit.localChange(HabitAction.Mark, first, first)
            .localChange(HabitAction.Pause, tomorrow, tomorrow)
        assertThrows(IllegalArgumentException::class.java) { paused.localChange(HabitAction.Mark, tomorrow, tomorrow) }
        val resumed = paused.localChange(HabitAction.Resume, first.plusDays(3), first.plusDays(3))
        val gap = resumed.localChange(HabitAction.Mark, last, last)
        assertEquals(1, gap.progress("me", last).streak)
        val fixed = gap.localChange(HabitAction.Mark, last.minusDays(1), last)
        assertEquals(3, fixed.progress("me", last).streak)
        assertEquals(1, fixed.progress("me", last).weekCount)
        assertEquals(0, fixed.marks.sumOf { it.delta })
        assertTrue(fixed.privateFor("me"))
        assertFalse(fixed.privateFor("other"))
        assertThrows(IllegalArgumentException::class.java) { fixed.localChange(HabitAction.Mark, last, last) }
        assertThrows(IllegalArgumentException::class.java) { fixed.localChange(HabitAction.Mark, last.plusDays(1), last) }
    }

    /** 不同日各自达标时，不能增加共同连续天数。 */
    @Test fun weeklySharedIntersectionAndMakeup(): Unit {
        val today = first.plusDays(5)
        fun mark(who: String, n: Long): HabitMark = HabitMark(who, first.plusDays(n).toString())
        val shared = habit.copy(rule = rule.copy(weekly = 2, weekdays = emptyList()), revision = 7,
            marks = listOf(mark("me", 0), mark("me", 2), mark("other", 1), mark("other", 3),
                mark("me", 4), mark("other", 4)))
        assertEquals(1, shared.progress("me", today).weekCount)
        assertEquals(1, shared.progress("me", today).weeks)
        assertEquals(1, shared.progress("me", today).together)
        val both = shared.copy(marks = shared.marks + mark("me", 3))
        assertEquals(2, both.progress("me", today).together)
        assertEquals(0, shared.progress("me", today.plusDays(1)).together)
        assertEquals(0, shared.progress("me", today.plusWeeks(1)).weeks)
    }

    /** 仅计划日参与计数，不允许休息日补签。 */
    @Test fun exactDatesAndWeekdays(): Unit {
        val monday = first.plusDays(4)
        val exact = rule.copy(weekdays = emptyList(), dates = listOf(first.toString(), monday.toString()))
        for (schedule in listOf(exact, rule.copy(weekdays = listOf(1, 4)))) {
            val plan = habit.copy(rule = schedule).localChange(HabitAction.Mark, first, monday)
            assertThrows(IllegalArgumentException::class.java) { plan.localChange(HabitAction.Mark, first.plusDays(1), monday) }
            assertEquals(2, plan.localChange(HabitAction.Mark, monday, monday).progress("me", monday).streak)
        }
        assertFalse(exact.copy(weekly = 1).valid(first))
        assertFalse(exact.copy(dates = listOf("2026-02-29")).valid(first))
    }
}
