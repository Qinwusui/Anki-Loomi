package com.anki.loomi.anniversary

import com.anki.loomi.model.*
import java.time.LocalDate
import org.junit.Assert.*
import org.junit.Test

/** 真实时间比较、过期预览和本地引用均不依赖外部地图。 */
class TravelTest {
    private fun row(id: String, start: String, end: String, zone: String = "UTC"): TravelStop =
        TravelDraft(id, id, "2026-12-31", start, end, zone).stop()!!

    @Test fun travelCanBePinnedAndDraftFromCollectionDoesNotWrite(): Unit {
        assertEquals(LifeShortcut.Travel, LifePreferences(listOf("Travel")).quick(false).first())
        val draft = travelPreview("公园", LocalDate.of(2026, 12, 31), "UTC")
        assertEquals("公园", draft.title)
        assertTrue(draft.stop()!!.links.isEmpty())
    }

    @Test fun nestedOvernightAdjacentAndZonesUseActualInstants(): Unit {
        val early = row("a", "21:00", "01:00")
        val late = row("b", "23:30", "00:00")
        val middle = row("c", "17:00", "18:00", "-05:00")
        val next = row("d", "20:00", "21:00", "-05:00")
        val plan = itinerary(listOf(next, late, early, middle))
        assertEquals(listOf(early, middle, late, next), plan)
        assertEquals(setOf("a", "b", "c"), conflicts(plan))
        assertEquals(LocalDate.of(2027, 1, 1), early.localEnd.toLocalDate())
    }

    @Test fun invalidTimeGapOverlapAndCoordinatesAreRejected(): Unit {
        val draft = TravelDraft("id", "车站", "2026-03-08", "02:15", "03:15", "America/New_York")
        assertNull(draft.stop())
        assertNull(draft.copy(date = "2026-11-01", start = "01:00").stop())
        assertNull(draft.copy(zone = "bad").stop())
        assertNull(draft.copy(zone = "UTC", point = "181,0").stop())
        assertNull(draft.copy(zone = "UTC", point = "0,NaN").stop())
        assertNull(draft.copy(zone = "UTC", end = "02:15").stop())
        assertNotNull(draft.copy(zone = "UTC", point = "121.5,31.2").stop())
    }

    @Test fun missingOrChangedNeighbourInvalidatesRide(): Unit {
        val a = row("a", "10:00", "11:00")
        val b = row("b", "11:10", "12:00").copy(ride = TravelRide("a", 11))
        assertEquals(setOf("a","b"), conflicts(itinerary(listOf(a,b))))
        assertTrue(conflicts(itinerary(listOf(a,b.copy(ride = TravelRide("a", 10))))).isEmpty())
        assertNull(itinerary(listOf(b)).single().ride)
        assertNull(itinerary(listOf(a, row("c","11:01","11:02"), b)).last().ride)
    }
}
