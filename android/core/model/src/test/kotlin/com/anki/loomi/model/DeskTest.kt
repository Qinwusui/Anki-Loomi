package com.anki.loomi.model

import java.time.ZoneOffset
import org.junit.Assert.*
import org.junit.Test

class DeskTest {
    private val member = Membership("me", Couple("pair", status = "active"))
    private val note = DeskNote("id", 3, "me", true, 1, "private")
    private val open = DeskSettings(reveal = true, hours = MarkerSettings(quiet = true))

    @Test fun desktopRedactsOnEveryInvalidation(): Unit {
        val target = deskTarget(member, "s")
        fun visible(settings: DeskSettings = open, session: String = "s", active: Membership = member,
            online: Boolean = true, hour: Int = 7, row: DeskNote = note): DeskNote? =
            settings.preview(target, active, session, online, hour * 3600L, ZoneOffset.UTC, row)
        assertEquals(note, visible())
        assertNull(visible(DeskSettings()))
        assertNull(visible(open.copy(hours = MarkerSettings(enabled = false))))
        assertNull(visible(session = "new"))
        assertNull(visible(active = member.copy(uid = "other")))
        assertNull(visible(active = member.copy(pair = member.pair.copy(id = "new"))))
        assertNull(visible(active = member.copy(pair = member.pair.copy(status = "cooling_off"))))
        assertNull(visible(active = Membership()))
        assertNull(visible(online = false))
        assertNull(visible(hour = 22))
        assertNull(visible(hour = 6))
        assertNull(visible(row = note.copy(active = false)))
        assertFalse(note.toString().contains("private"))
    }

    @Test fun boundedDraftAndPersistentCursor(): Unit {
        val point = deskPoint(1f, 1f)
        assertEquals(1002000, point)
        assertTrue(DeskDraft(ink = listOf(listOf(point))).valid)
        assertFalse(DeskDraft(ink = listOf(List(2049) { point })).valid)
        assertFalse(DeskDraft(text = "  ").valid)
        assertTrue(DeskDraft(text = "🌙".repeat(240)).valid)
        assertFalse(DeskDraft(text = "🌙".repeat(241)).valid)
        val rotation = DeskRotation(slot = 3, before = 8, current = 5)
        assertEquals(8L, rotation.cursor(3))
        assertEquals(5L, rotation.cursor(4))
        assertEquals(0L, DeskRotation().cursor(4))
    }
}
