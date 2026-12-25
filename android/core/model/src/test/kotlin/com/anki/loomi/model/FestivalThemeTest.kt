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
        val legacyTwo = FestivalConfig(
            festivals = listOf(
                defaultChristmasRule().copy(mode = FestivalMode.ForceOn),
                defaultNewYearRule(),
            ),
        ).withBuiltInDefaults()
        assertEquals(4, legacyTwo.festivals.size)
        assertEquals(FestivalMode.ForceOn, legacyTwo.festivals[0].mode)
        assertEquals(FestivalId.NewYear.wire, legacyTwo.festivals[1].id)
        assertEquals(FestivalId.Valentines.wire, legacyTwo.festivals[2].id)
        assertEquals(FestivalId.SpringFestival.wire, legacyTwo.festivals[3].id)
        assertEquals(FestivalCalendar.Lunar, legacyTwo.festivals[3].calendar)

        val disabled = FestivalConfig(
            festivals = listOf(
                defaultSpringFestivalRule().copy(mode = FestivalMode.Off),
                defaultChristmasRule(),
            ),
        ).withBuiltInDefaults()
        assertEquals(4, disabled.festivals.size)
        assertEquals(FestivalId.SpringFestival.wire, disabled.festivals[0].id)
        assertEquals(FestivalMode.Off, disabled.festivals[0].mode)
    }

    @Test fun lunarCalendarMatchesKnownSpringFestivals() {
        assertEquals(LocalDate.of(2025, 1, 29), ChineseLunarCalendar.toGregorian(2025, 1, 1))
        assertEquals(LocalDate.of(2026, 2, 17), ChineseLunarCalendar.toGregorian(2026, 1, 1))
        assertEquals(LocalDate.of(2027, 2, 6), ChineseLunarCalendar.toGregorian(2027, 1, 1))
        assertEquals(LocalDate.of(2028, 1, 26), ChineseLunarCalendar.toGregorian(2028, 1, 1))
        assertEquals(LocalDate.of(2029, 2, 13), ChineseLunarCalendar.toGregorian(2029, 1, 1))
        assertEquals(LocalDate.of(2048, 2, 14), ChineseLunarCalendar.toGregorian(2048, 1, 1))
        assertNull(ChineseLunarCalendar.toGregorian(2023, 1, 1))
    }

    @Test fun valentinesAndSpringFestivalOverlapAndSeparateYears() {
        val cfg = defaultFestivalConfig()

        // 2026 重叠年：情人节 (2/11..2/17) 优先于春节 (2/14..2/20)，之后无缝衔接春节至 2/20
        assertNull(FestivalSchedule.resolve(cfg, LocalDate.of(2026, 2, 10)))
        for (day in 11..17) {
            val active = FestivalSchedule.resolve(cfg, LocalDate.of(2026, 2, day))
            assertEquals("2026-02-$day", FestivalId.Valentines, active?.id)
            assertEquals(LocalDate.of(2026, 2, 18), active?.restoreDate)
            assertEquals("春节", active?.nextFestivalName)
        }
        for (day in 18..20) {
            val active = FestivalSchedule.resolve(cfg, LocalDate.of(2026, 2, day))
            assertEquals("2026-02-$day", FestivalId.SpringFestival, active?.id)
            assertEquals(LocalDate.of(2026, 2, 21), active?.restoreDate)
            assertNull(active?.nextFestivalName)
        }
        assertNull(FestivalSchedule.resolve(cfg, LocalDate.of(2026, 2, 21)))

        // 2027 独立年：春节 (2/3..2/9) 结束恢复一天后进入情人节 (2/11..2/17)
        val sf2027 = FestivalSchedule.resolve(cfg, LocalDate.of(2027, 2, 6))
        assertEquals(FestivalId.SpringFestival, sf2027?.id)
        assertEquals(LocalDate.of(2027, 2, 10), sf2027?.restoreDate)
        assertNull(sf2027?.nextFestivalName)
        assertNull(FestivalSchedule.resolve(cfg, LocalDate.of(2027, 2, 10)))
        val val2027 = FestivalSchedule.resolve(cfg, LocalDate.of(2027, 2, 14))
        assertEquals(FestivalId.Valentines, val2027?.id)
        assertEquals(LocalDate.of(2027, 2, 18), val2027?.restoreDate)
        assertNull(val2027?.nextFestivalName)

        // 2029 提前插播年：春节 (2/10..2/16) 首日命中春节，次日 2/11 切至情人节 (2/11..2/17)
        val sf2029 = FestivalSchedule.resolve(cfg, LocalDate.of(2029, 2, 10))
        assertEquals(FestivalId.SpringFestival, sf2029?.id)
        assertEquals(LocalDate.of(2029, 2, 11), sf2029?.restoreDate)
        assertEquals("情人节", sf2029?.nextFestivalName)
        val val2029 = FestivalSchedule.resolve(cfg, LocalDate.of(2029, 2, 11))
        assertEquals(FestivalId.Valentines, val2029?.id)
        assertEquals(LocalDate.of(2029, 2, 18), val2029?.restoreDate)
        assertNull(val2029?.nextFestivalName)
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
            LocalDate.of(2027, 2, 3),
            FestivalSchedule.nextTransitionDate(cfg, LocalDate.of(2027, 1, 5)),
        )
    }
}
