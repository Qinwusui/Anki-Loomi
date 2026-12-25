package com.anki.loomi.model

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.time.LocalDate

/** 验证节日时间窗口边界、无缝交接、重叠优先级、强制开关、自定义日期、跨年计算与未知标识容错。 */
class FestivalThemeTest {
    @Test fun defaultChristmasAndNewYearChainSeamlessly() {
        val cfg = defaultFestivalConfig()

        assertNull(FestivalSchedule.resolve(cfg, LocalDate.of(2026, 12, 21)))

        for (day in 22..28) {
            val active = FestivalSchedule.resolve(cfg, LocalDate.of(2026, 12, day))
            assertNotNull("Expected Christmas active on 2026-12-$day", active)
            assertEquals(FestivalId.Christmas, active?.id)
            assertFalse(active!!.forced)
            assertEquals(LocalDate.of(2026, 12, 29), active.restoreDate)
            assertEquals("元旦", active.nextFestivalName)
        }

        val newYearDates = listOf(
            LocalDate.of(2026, 12, 29),
            LocalDate.of(2026, 12, 30),
            LocalDate.of(2026, 12, 31),
            LocalDate.of(2027, 1, 1),
            LocalDate.of(2027, 1, 2),
            LocalDate.of(2027, 1, 3),
            LocalDate.of(2027, 1, 4),
        )
        for (date in newYearDates) {
            val active = FestivalSchedule.resolve(cfg, date)
            assertNotNull("Expected NewYear active on $date", active)
            assertEquals(FestivalId.NewYear, active?.id)
            assertFalse(active!!.forced)
            assertEquals(LocalDate.of(2027, 1, 5), active.restoreDate)
            assertNull(active.nextFestivalName)
        }

        assertNull(FestivalSchedule.resolve(cfg, LocalDate.of(2027, 1, 5)))
        // 下一年仍自动循环。
        val nextYear = FestivalSchedule.resolve(cfg, LocalDate.of(2027, 12, 29))
        assertEquals(FestivalId.NewYear, nextYear?.id)
        assertEquals(LocalDate.of(2028, 1, 5), nextYear?.restoreDate)
    }

    @Test fun christmasNextFestivalNameClearsWhenNewYearDisabled() {
        val cfg = FestivalConfig(
            festivals = listOf(
                defaultChristmasRule(),
                defaultNewYearRule().copy(mode = FestivalMode.Off),
            ),
        )
        val active = FestivalSchedule.resolve(cfg, LocalDate.of(2026, 12, 25))
        assertEquals(FestivalId.Christmas, active?.id)
        assertEquals(LocalDate.of(2026, 12, 29), active?.restoreDate)
        assertNull(active?.nextFestivalName)
    }

    @Test fun forceOnTakesPrecedenceOverAutoAndTiesFollowListOrder() {
        val forcedLater = FestivalConfig(
            festivals = listOf(
                defaultChristmasRule().copy(mode = FestivalMode.Auto),
                defaultNewYearRule().copy(mode = FestivalMode.ForceOn),
            ),
        )
        val forcedActive = FestivalSchedule.resolve(forcedLater, LocalDate.of(2026, 12, 25))
        assertEquals(FestivalId.NewYear, forcedActive?.id)
        assertTrue(forcedActive!!.forced)
        assertNull(forcedActive.nextFestivalName)

        val bothForced = FestivalConfig(
            festivals = listOf(
                defaultChristmasRule().copy(mode = FestivalMode.ForceOn),
                defaultNewYearRule().copy(mode = FestivalMode.ForceOn),
            ),
        )
        assertEquals(FestivalId.Christmas, FestivalSchedule.resolve(bothForced, LocalDate.of(2026, 12, 25))?.id)

        val overlappingAuto = FestivalConfig(
            festivals = listOf(
                defaultNewYearRule().copy(startDate = "2026-12-24", endDate = "2027-01-04"),
                defaultChristmasRule().copy(startDate = "2026-12-22", endDate = "2026-12-28"),
            ),
        )
        val dec25 = FestivalSchedule.resolve(overlappingAuto, LocalDate.of(2026, 12, 25))
        assertEquals(FestivalId.NewYear, dec25?.id)
        assertEquals(LocalDate.of(2027, 1, 5), dec25?.restoreDate)
    }

    @Test fun withBuiltInDefaultsBackfillsMissingWithoutOverridingOff() {
        val legacy = FestivalConfig(
            festivals = listOf(defaultChristmasRule().copy(mode = FestivalMode.ForceOn)),
        ).withBuiltInDefaults()
        assertEquals(2, legacy.festivals.size)
        assertEquals(FestivalMode.ForceOn, legacy.festivals[0].mode)
        assertEquals(FestivalId.NewYear.wire, legacy.festivals[1].id)
        assertEquals(FestivalMode.Auto, legacy.festivals[1].mode)

        val disabled = FestivalConfig(
            festivals = listOf(
                defaultNewYearRule().copy(mode = FestivalMode.Off),
                defaultChristmasRule(),
            ),
        ).withBuiltInDefaults()
        assertEquals(2, disabled.festivals.size)
        assertEquals(FestivalId.NewYear.wire, disabled.festivals[0].id)
        assertEquals(FestivalMode.Off, disabled.festivals[0].mode)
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

    @Test fun nextTransitionFindsEnterHandoffAndRestoreDates() {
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
            LocalDate.of(2027, 1, 5),
            FestivalSchedule.nextTransitionDate(cfg, LocalDate.of(2026, 12, 29)),
        )
        assertEquals(
            LocalDate.of(2027, 12, 22),
            FestivalSchedule.nextTransitionDate(cfg, LocalDate.of(2027, 1, 5)),
        )
    }
}
