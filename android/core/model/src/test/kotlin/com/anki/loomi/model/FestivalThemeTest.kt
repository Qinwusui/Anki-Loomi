package com.anki.loomi.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

/** 验证节日时间窗口边界、强制开关、自定义日期、跨年计算与未知标识容错。 */
class FestivalThemeTest {
    @Test fun defaultChristmasWindowMatchesThreeDaysBeforeAndAfter() {
        val cfg = defaultFestivalConfig()

        assertNull(FestivalSchedule.resolve(cfg, LocalDate.of(2026, 12, 21)))

        for (day in 22..28) {
            val active = FestivalSchedule.resolve(cfg, LocalDate.of(2026, 12, day))
            assertNotNull("Expected active on 2026-12-$day", active)
            assertEquals(FestivalId.Christmas, active?.id)
            assertFalse(active!!.forced)
            assertEquals(LocalDate.of(2026, 12, 29), active.restoreDate)
        }

        assertNull(FestivalSchedule.resolve(cfg, LocalDate.of(2026, 12, 29)))
        // 下一年仍自动循环。
        assertEquals(
            LocalDate.of(2027, 12, 29),
            FestivalSchedule.resolve(cfg, LocalDate.of(2027, 12, 24))?.restoreDate,
        )
    }

    @Test fun forceOnAndOffOverrideDateWindow() {
        val forced = FestivalConfig(
            festivals = listOf(defaultChristmasRule().copy(mode = FestivalMode.ForceOn)),
        )
        val active = FestivalSchedule.resolve(forced, LocalDate.of(2026, 6, 1))
        assertEquals(FestivalId.Christmas, active?.id)
        assertTrue(active!!.forced)
        assertNull(active.restoreDate)
        assertNull(FestivalSchedule.nextTransitionDate(forced, LocalDate.of(2026, 6, 1)))

        val disabled = FestivalConfig(
            festivals = listOf(defaultChristmasRule().copy(mode = FestivalMode.Off)),
        )
        assertNull(FestivalSchedule.resolve(disabled, LocalDate.of(2026, 12, 25)))
        assertNull(FestivalSchedule.nextTransitionDate(disabled, LocalDate.of(2026, 12, 25)))
    }

    @Test fun customDatesAndYearCrossingWorkCorrectly() {
        val custom = FestivalConfig(
            festivals = listOf(
                defaultChristmasRule().copy(
                    startDate = "2026-12-20",
                    endDate = "2026-12-26",
                ),
            ),
        )
        assertNull(FestivalSchedule.resolve(custom, LocalDate.of(2026, 12, 19)))
        assertEquals(
            LocalDate.of(2026, 12, 27),
            FestivalSchedule.resolve(custom, LocalDate.of(2026, 12, 20))?.restoreDate,
        )
        assertNull(FestivalSchedule.resolve(custom, LocalDate.of(2026, 12, 27)))

        val crossYear = FestivalConfig(
            festivals = listOf(
                defaultChristmasRule().copy(month = 1, day = 1, daysBefore = 3, daysAfter = 2),
            ),
        )
        assertEquals(
            LocalDate.of(2027, 1, 4),
            FestivalSchedule.resolve(crossYear, LocalDate.of(2026, 12, 30))?.restoreDate,
        )
    }

    @Test fun unknownFestivalIdIsIgnoredWithoutCrash() {
        val cfg = codec.decodeFromString<FestivalConfig>(
            """{"version":1,"updated_at":123,"festivals":[{"id":"lunar_new_year","name":"春节","mode":"force_on","month":2,"day":17,"days_before":3,"days_after":3},{"id":"christmas","name":"圣诞节","mode":"auto","month":12,"day":25,"days_before":3,"days_after":3}]}""",
        )
        assertNull(FestivalSchedule.resolve(cfg, LocalDate.of(2026, 12, 21)))
        assertEquals(FestivalId.Christmas, FestivalSchedule.resolve(cfg, LocalDate.of(2026, 12, 24))?.id)
    }

    @Test fun nextTransitionFindsEnterAndRestoreDates() {
        val cfg = defaultFestivalConfig()
        assertEquals(
            LocalDate.of(2026, 12, 22),
            FestivalSchedule.nextTransitionDate(cfg, LocalDate.of(2026, 12, 21)),
        )
        assertEquals(
            LocalDate.of(2026, 12, 29),
            FestivalSchedule.nextTransitionDate(cfg, LocalDate.of(2026, 12, 24)),
        )
        assertEquals(
            LocalDate.of(2027, 12, 22),
            FestivalSchedule.nextTransitionDate(cfg, LocalDate.of(2026, 12, 29)),
        )
    }
}
