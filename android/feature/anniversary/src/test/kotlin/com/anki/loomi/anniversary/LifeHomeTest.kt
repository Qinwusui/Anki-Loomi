package com.anki.loomi.anniversary

import com.anki.loomi.model.Couple
import com.anki.loomi.model.Entry
import com.anki.loomi.model.codec
import java.time.LocalDate
import org.junit.Assert.*
import org.junit.Test

/** 生活首页只列有效的未来日期，保留纪念日历规则。 */
class LifeHomeTest {
    @Test fun agendaIncludesTodayAndOnlyUpcomingMeetings(): Unit {
        val today = LocalDate.of(2026, 12, 31)
        val pair = Couple(loveStartDate = "2024-12-31", nextMeetingDate = "2027-01-02")
        val dates = listOf(
            Entry("later", title = "元旦", dateStr = "2022-01-01"),
            Entry("invalid", dateStr = "坏日期"),
            Entry("leap", dateStr = "2024-02-29"),
        )
        val rows = agenda(today, pair, dates)
        assertEquals(listOf("恋爱纪念日", "元旦", "下次见面", ""), rows.map { it.title })
        assertEquals(LocalDate.of(2028, 2, 29), rows.last().date)
        assertEquals(3, agenda(today, pair.copy(nextMeetingDate = "2026-01-01"), dates).size)
        val lunar = Entry("first", calendarType = "lunar", lunarMonth = 1, lunarDay = 1)
        assertEquals(LocalDate.of(2027, 2, 6), agenda(today, Couple(), listOf(lunar)).single().date)
    }

    @Test fun reorderAndSkipSurviveReloadWithoutUnavailablePins(): Unit {
        val options = LifePreferences().applyAction(LifeAction.Move(LifeShortcut.Chat, -1))
            .applyAction(LifeAction.Move(LifeShortcut.Shopping, -1)).applyAction(LifeAction.Skip)
        val restored = codec.decodeFromString<LifePreferences>(codec.encodeToString(options))
        assertTrue(restored.seen)
        assertEquals("Chat", restored.order.first())
        assertTrue(restored.order.indexOf("Shopping") < restored.order.indexOf("Todo"))
        assertEquals(listOf("Chat", "Calendar", "Decision"), restored.quick(true).map { it.name })
        assertFalse(restored.quick(false).contains(LifeShortcut.Decision))
        assertEquals(3, restored.applyAction(LifeAction.Pin(LifeShortcut.Finance)).quick(true).size)
        assertEquals(LifeShortcut.Finance, restored.applyAction(LifeAction.Pin(LifeShortcut.Finance)).quick(true).first())
        assertEquals(restored, restored.applyAction(LifeAction.Move(LifeShortcut.Chat, -1)))
    }
}
