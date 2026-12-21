package com.anki.loomi.model

import org.junit.Assert.*
import org.junit.Test
import kotlinx.serialization.encodeToString
import java.time.Instant

/** 日期以服务器完成时间和目标时区为准，私人目标只能在原设备重试。 */
class DuoFocusTest {
    private val day = Instant.parse("2026-12-19T16:01:00Z").epochSecond
    private val done = FocusFinish("run", day)
    private val habit = Habit("secret-id", "me", HabitRule("private-title", "Asia/Taipei"), "2026-12-18")

    @Test fun privateRecoveryNeverSelectsAnotherTarget(): Unit {
        val target = requireNotNull(done.target("me", habit, day + 86_400))
        assertEquals("2026-12-20", target.date)
        assertTrue(target.enabled)
        val cmd = target.command("pair")
        val payload = codec.encodeToString(cmd)
        assertFalse(payload.contains("private-title"))
        assertFalse(payload.contains("secret-id"))
        val reserved = done.copy(local = cmd.target)
        assertNull(reserved.target("me", habit.copy(id = "elsewhere"), day))
        assertNull(reserved.target("me", habit.copy(revision = 3), day))
        assertNull(reserved.target("other", habit, day))
        val retry = requireNotNull(reserved.target("me", habit, day))
        val saved = retry.markLocal(listOf(habit), "me", day + 86_400)
        assertEquals(listOf(HabitMark("me", "2026-12-20", day + 86_400)), saved.single().marks)
        assertEquals(saved, retry.markLocal(saved, "me", day + 86_400))
        assertFalse(requireNotNull(reserved.target("me", saved.single(), day)).enabled)
    }

    @Test fun sharedBackfillAndPauseCannotDuplicateRewards(): Unit {
        val row = habit.copy(revision = 8, owner = "peer", marks = listOf(HabitMark("peer", "2026-12-20")))
        val target = requireNotNull(done.target("me", row, day))
        assertEquals(DuoRequest("pair", DuoAction.Mark, "run", target = row.id, revision = 8), target.command("pair"))
        assertTrue(target.enabled)
        assertNull(done.target("me", row.copy(start = ""), day))
        val marked = row.copy(marks = row.marks + HabitMark("me", "2026-12-20"))
        assertFalse(requireNotNull(done.target("me", marked, day)).enabled)
        assertFalse(requireNotNull(done.target("me", row.copy(pauses = listOf(HabitPause("me", "2026-12-20"))), day)).enabled)
        assertFalse(requireNotNull(done.copy(marked = true).target("me", row, day)).enabled)
    }
}
