package com.anki.loomi.model

import java.time.LocalDate
import org.junit.Assert.*
import org.junit.Test

/** 固定起点计算，星期天换班不改变下周二轮值。 */
class ChoreTest {
    private val day = LocalDate.parse("2026-12-27")
    private val plan = Chore("id", "me", "倒垃圾", "Asia/Shanghai", 1, day.toString())

    @Test fun localRecordsNeverMintPointsAndRejectReplays(): Unit {
        val skipped = plan.record(ChoreAction.Skip, day, day.plusDays(2))
        val done = skipped.record(ChoreAction.Done, day, day.plusDays(2))
        assertEquals(listOf(0, 0), done.entries.map { it.delta })
        assertEquals(ChoreAction.Done, done.last(day)?.action)
        assertThrows(IllegalArgumentException::class.java) { done.record(ChoreAction.Done, day, day) }
        assertThrows(IllegalArgumentException::class.java) { plan.record(ChoreAction.Done, day.plusDays(1), day) }
        assertThrows(IllegalArgumentException::class.java) { plan.record(ChoreAction.Swap, day, day) }
        val undo = done.record(ChoreAction.Undo, day, day.plusDays(3))
        assertEquals(ChoreAction.Undo, undo.last(day)?.action)
        assertEquals(undo, codec.decodeFromString<Chore>(codec.encodeToString(undo)))
    }

    @Test fun rotationUsesAnchorAndAgreedSwapAcrossWeeks(): Unit {
        val shared = plan.copy(revision = 4, swaps = listOf(day.toString(), day.plusDays(1).toString()))
        assertFalse(shared.mine(day, "me"))
        assertTrue(shared.mine(day.plusDays(1), "me"))
        assertTrue(shared.mine(day.plusDays(2), "me"))
        assertTrue(shared.mine(day.plusDays(3), "other"))
        assertFalse(shared.copy(interval = 7).mine(day.plusDays(2), "me"))
        assertEquals(1, shared.week(day).size)
        assertEquals(7, shared.week(day.plusDays(1)).size)
    }
}
