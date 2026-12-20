package com.anki.loomi.sync

import com.anki.loomi.model.*
import kotlinx.serialization.encodeToString
import org.junit.Assert.*
import org.junit.Test

/** 核对跨设备变更、断线持久化及过期边界。 */
class LifeEditsTest {
    private val plan = Plan("看展", "2026-12-20", "23:00", "01:00", "UTC")
    private val event = CalendarItem("e", "me", 5, PlanStatus.Private, plan)
    private val row = TodoItem("t", "other", 2, Todo("共享原文", listOf(TodoStep("受限内容"))))

    /** 前一天开始的跨夜事项到结束时刻才需确认。 */
    @Test fun overnightExpiryAndEditedOccurrence(): Unit {
        val edit = EventEdit(event, plan.copy(title = "换展厅"))
        assertFalse(edit.expired(1797814799L))
        assertTrue(edit.expired(1797814800L))
        val weekly = plan.copy(rhythm = Rhythm.Weekly)
        assertFalse(EventEdit(event.copy(plan = weekly), weekly.copy(title = "重复")).expired(1797814801L))
        val cancelled = weekly.copy(changes = listOf(DayChange(plan.date)))
        assertTrue(EventEdit(event.copy(plan = weekly), cancelled).expired(1797814801L))
    }

    /** 编辑只带本人键入的差异，重启后只能还原到授权版本。 */
    @Test fun noSharedTextOrShiftedCheckboxInJournal(): Unit {
        val next = row.task.copy(title = "共享原文！")
        val change = taskEdit(row, next, row.task.title.changesTo(next.title), null)
        val json = codec.encodeToString(change)
        assertFalse(json.contains("共享原文") || json.contains("受限内容"))
        assertEquals(next, codec.decodeFromString<TaskEdit>(json).apply(row))
        val toggle = taskEdit(row, row.task.copy(steps = listOf(TodoStep("受限内容", true))), null, null)
        assertTrue(toggle.apply(row)!!.steps.single().done)
        assertNull(toggle.apply(row.copy(revision = 3, task = Todo("更改", listOf(TodoStep("新任务"))))))
    }
}
