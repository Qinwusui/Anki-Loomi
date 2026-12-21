package com.anki.loomi.model

import org.junit.Assert.*
import org.junit.Test

/** 截止日按原始日期循环。 */
class TodoTest {
    private val task = Todo("收拾", listOf(TodoStep("行李", true)), "2028-01-31", "12:00", "UTC", Rhythm.Monthly)
    @Test fun monthClampRestoresAndResetsSteps(): Unit {
        val first = task.complete()
        assertEquals("2028-02-29", first.date)
        assertFalse(first.steps.single().done)
        assertEquals("2028-03-31", first.complete().date)
        assertFalse(task.copy(time = "25:00").valid())
        assertFalse(task.copy(date = "").valid())
        assertFalse(task.copy(title = " ").valid())
        assertFalse(task.copy(steps = List(51) { TodoStep("行李") }).valid())
        assertEquals("2028-02-07", task.copy(repeat = Rhythm.Weekly).complete().date)
        assertEquals("2028-02-07", task.copy(date = "2028-02-04", repeat = Rhythm.Weekdays).complete().date)
        assertTrue(Todo("单次").complete().done)
        assertFalse(Todo("单次").complete().complete().done)
    }
}
