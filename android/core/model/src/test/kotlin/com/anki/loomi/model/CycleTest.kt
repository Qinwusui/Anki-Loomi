package com.anki.loomi.model

import java.time.LocalDate
import kotlinx.serialization.SerializationException
import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.encodeToJsonElement
import kotlinx.serialization.json.jsonObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test

/** 只用固定的日历日期与虚构记录，避免设备时区或实际日期影响结果。 */
class CycleTest {
    private val today = LocalDate.of(2024, 3, 27)
    private val sample = listOf(
        CyclePeriod("2024-01-01", "2024-01-04"),
        CyclePeriod("2024-01-29", "2024-01-31"),
        CyclePeriod("2024-02-29", "2024-02-29"),
        CyclePeriod("2024-03-27"),
    )

    /** 同一天开始和结束算一天，未结束的记录只贡献开始日期。 */
    @Test fun usesCalendarDaysIncludingLeapDayAndSortsBackfills(): Unit {
        val stats = cycleStats(sample.reversed(), today)
        assertEquals(listOf(28, 31, 27), stats.intervals)
        assertEquals(86.0 / 3, stats.averageLength)
        assertEquals(8.0 / 3, stats.averageDuration)
        assertEquals(april(23, 27), stats.expected)
        assertEquals(april(7, 17), stats.ovulation)
        assertEquals(april(2, 18), stats.fertile)
        assertEquals("", stats.reason)
    }

    /** 将四月的日期数字转为固定的闭区间。 */
    private fun april(first: Int, last: Int): DayRange =
        DayRange(LocalDate.of(2024, 4, first), LocalDate.of(2024, 4, last))

    /** 少于四次开始日时仍展示已有统计，点滴出血不能补足样本。 */
    @Test fun doesNotGuessMissingStarts(): Unit {
        val empty = cycleStats(emptyList(), today)
        assertNull(empty.averageLength)
        assertNull(empty.averageDuration)
        assertNull(empty.expected)
        val book = CycleBook(periods = sample.take(3), days = listOf(CycleDay(today.toString(), spotting = true)))
        assertNull(cycleError(book.periods, book.days, today))
        val stats = cycleStats(book.periods, today)
        assertEquals(29.5, stats.averageLength)
        assertNull(stats.expected)
        assertNull(stats.ovulation)
        assertNull(stats.fertile)
        assertTrue(stats.reason.isNotBlank())
        assertNull(nextReminder(book.periods, today, false, 1))
    }

    /** 生成指定开始日间隔，所有记录均持续一天。 */
    private fun history(vararg intervals: Int): List<CyclePeriod> =
        intervals.runningFold(today.minusDays(intervals.sum().toLong())) { start, length ->
            start.plusDays(length.toLong())
        }.map { CyclePeriod(it.toString(), it.toString()) }

    /** 更早的长间隔或长记录不会改变最近六次统计。 */
    @Test fun usesOnlyLatestSixIntervalsAndCompletedPeriods(): Unit {
        val periods = history(60, 28, 28, 28, 28, 28, 28).toMutableList()
        periods[1] = periods[1].copy(end = LocalDate.parse(periods[1].start).plusDays(8).toString())
        val stats = cycleStats(periods, today)
        assertEquals(List(6) { 28 }, stats.intervals)
        assertEquals(28.0, stats.averageLength)
        assertEquals(1.0, stats.averageDuration)
        assertEquals(april(24, 24), stats.expected)
        assertNotNull(stats.ovulation)
        assertNotNull(stats.fertile)
    }

    /** 阈值只约束推算，不限制用户记下实际长短。 */
    @Test fun keepsActualDatesButLimitsEstimatesForIrregularIntervals(): Unit {
        for (periods in listOf(history(21, 28, 24), history(35, 30, 28))) {
            val stats = cycleStats(periods, today)
            assertNotNull(stats.ovulation)
            assertNotNull(stats.fertile)
        }
        for (periods in listOf(history(20, 21, 22), history(36, 35, 34), history(22, 30, 25))) {
            assertNull(cycleError(periods, emptyList(), today))
            val stats = cycleStats(periods, today)
            assertNotNull(stats.expected)
            assertNull(stats.ovulation)
            assertNull(stats.fertile)
            assertTrue(stats.reason.isNotBlank())
        }
    }

    /** 超过最晚一天后不外推新周期，手动暂停时隐藏全部推算。 */
    @Test fun expiryAndPauseRetainMeasuredHistory(): Unit {
        val last = LocalDate.of(2024, 4, 27)
        assertNotNull(cycleStats(sample, last).ovulation)
        val expired = cycleStats(sample, last.plusDays(1))
        assertEquals(april(23, 27), expired.expected)
        assertNull(expired.fertile)
        assertNull(expired.ovulation)
        assertTrue(expired.reason.isNotBlank())
        val paused = cycleStats(sample, today, paused = true)
        assertEquals(expired.intervals, paused.intervals)
        assertNull(paused.expected)
        assertNull(paused.ovulation)
        assertNull(paused.fertile)
        assertTrue(paused.reason.isNotBlank())
    }

    /** 提醒始终以预计最早日期为基准，错过后不补发。 */
    @Test fun remindersMustBeEnabledAndNotInPast(): Unit {
        val due = LocalDate.of(2024, 4, 20)
        assertEquals(due, nextReminder(sample, today, false, 3))
        assertEquals(due, nextReminder(sample, due, false, 3))
        assertEquals(due.plusDays(2), nextReminder(sample, today, false, 1))
        assertNull(nextReminder(sample, due.plusDays(1), false, 3))
        assertNull(nextReminder(sample, today, true, 3))
        assertNull(nextReminder(sample, today, false, 0))
        assertNull(nextReminder(sample, today, false, 4))
    }

    /** 不容忍重叠、未结束旧记录、无效日或未来日期，也不悄悄跳过坏记录推算。 */
    @Test fun rejectsInvalidRangesWithoutCrashingOrLeakingInput(): Unit {
        val first = sample.first()
        val bad = listOf(
            CyclePeriod("2023-02-29"), CyclePeriod("2024-3-02"), CyclePeriod("0000-01-01"),
            CyclePeriod("2024-03-28"), CyclePeriod("2024-03-01", "2024-03-28"),
            CyclePeriod("2024-03-05", "2024-03-04"), CyclePeriod("2024-03-04", "private"),
            first, first.copy(end = ""), CyclePeriod("2024-01-04", "2024-01-05"),
            CyclePeriod("2024-02-12"),
        )
        for (period in bad) {
            val periods = sample + period
            assertNotNull(cycleError(periods, emptyList(), today))
            val stats = cycleStats(periods, today)
            assertNull(stats.expected)
            assertTrue(stats.reason.isNotBlank() && !stats.reason.contains("private"))
            assertNull(nextReminder(periods, today, false, 2))
        }
        assertNull(cycleError(sample + CyclePeriod("2024-01-05", "2024-01-28"), emptyList(), today))
    }

    /** 字符上限按 Unicode 码点计算，与服务端一致。 */
    @Test fun validatesDailyEntriesSeparately(): Unit {
        val valid = CycleDay(today.toString(), pain = 0, symptoms = List(20) { "症状$it" }, note = "🌙".repeat(1000))
        assertNull(cycleError(emptyList(), listOf(valid), today))
        assertNull(cycleError(sample, listOf(valid.copy(pain = 10)), today))
        assertNotNull(cycleError(sample, listOf(valid, valid), today))
        val long = "字".repeat(41)
        for (day in listOf(
            valid.copy(date = "2024-02-30"), valid.copy(date = "2024-03-28"),
            valid.copy(pain = -1), valid.copy(pain = 11), valid.copy(note = valid.note + "字"),
            valid.copy(symptoms = valid.symptoms + "多"), valid.copy(symptoms = listOf(long)),
            valid.copy(flow = long), valid.copy(mood = long), valid.copy(impact = long),
        )) {
            assertNotNull(cycleError(sample, listOf(day), today))
        }
    }

    /** 全量保存显式传空数组及 false，缺失列表的请求不能反序列化为清空。 */
    @Test fun writesExplicitReplacementAndSharingFields(): Unit {
        val update = CycleUpdate("me", 0, emptyList(), emptyList(), false)
        val json = codec.encodeToJsonElement(update).jsonObject
        assertEquals(codec.parseToJsonElement(
            """{"owner_id":"me","revision":0,"periods":[],"days":[],"paused":false}"""
        ), json)
        for (key in listOf("periods", "days", "paused")) {
            assertThrows(SerializationException::class.java) {
                codec.decodeFromString<CycleUpdate>(JsonObject(json - key).toString())
            }
        }
        assertEquals(codec.parseToJsonElement(
            """{"owner_id":"me","couple_id":"pair","revision":0,"enabled":false}"""
        ), codec.encodeToJsonElement(ShareCycle("me", "pair", 0, false)))
    }

    /** 读取空记录与未授权响应时保持私密，伴侣协议不含每日记录。 */
    @Test fun readsSparseOwnerAndPartnerPayloads(): Unit {
        assertEquals(CycleBook(), codec.decodeFromString<CycleBook>("{}"))
        assertEquals(PartnerCycle(), codec.decodeFromString<PartnerCycle>("{}"))
        val book = CycleBook(periods = sample, days = listOf(CycleDay(today.toString(), pain = 0)))
        assertEquals(book, codec.decodeFromString<CycleBook>(codec.encodeToString(book)))
        val partner = codec.decodeFromString<PartnerCycle>(
            """{"authorized":true,"periods":[{"start":"2024-03-27"}],"prediction_allowed":true}"""
        )
        assertEquals(PartnerCycle(true, listOf(sample.last()), true), partner)
        assertEquals(setOf("authorized", "periods", "prediction_allowed"), codec.encodeToJsonElement(partner).jsonObject.keys)
    }
}
