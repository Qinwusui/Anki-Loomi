package com.anki.loomi.home

import com.anki.loomi.model.Presence
import com.anki.loomi.model.SharingMode
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** 在固定 Unix 秒下验证首页两侧位置的合并、撤回及到期。 */
class HomeLocationTest {
    private val point = Presence(locationMode = "precise", locationRevision = 8, sampledAt = 1000,
        latitude = 31.2, longitude = 121.4, locationAccuracy = 24.0,
        city = "上海", geofenceLabel = "已到家", weatherSummary = "晴")
    private val both = State(locationShared = true, revision = 8, sharing = SharingMode.Precise)
        .receive(point, mine = false, statusOnly = false, at = 1000)
        .receive(point.copy(latitude = 31.3), mine = true, statusOnly = false, at = 1000)

    @Test fun statusCannotRefreshOrResurrectLocation() {
        val status = point.copy(batteryPct = 87, sampledAt = 1119, updatedAt = 1119)
        val live = both.receive(status, false, true, 1119)
        assertEquals(87, live.partner?.batteryPct)
        assertEquals(1000L, live.partner?.sampledAt)
        assertFalse(live.partnerStale)
        assertTrue(live.visibleAt(1120).partnerStale)
        val off = live.receive(Presence(locationRevision = 9), false, false, 1121)
        val after = off.receive(status, false, true, 1122).receive(point, false, false, 1123)
        assertNull(after.partner?.latitude)
        assertEquals("", after.partner?.city)
        assertEquals("距离未共享", after.distance)
    }

    @Test fun onlyLatestSampleOfCurrentRevisionSurvives() {
        val late = point.copy(sampledAt = 999, city = "旧值")
        assertEquals("上海", both.receive(late, false, false, 1001).partner?.city)
        val city = point.copy(locationMode = "city", locationRevision = 9, sampledAt = 1001)
        val downgraded = both.receive(city, false, false, 1001)
        assertEquals("上海", downgraded.partner?.city)
        assertNull(downgraded.partner?.longitude)
        assertEquals("", downgraded.partner?.geofenceLabel)
        assertEquals("距离未共享", downgraded.distance)
    }

    @Test fun expiryRemovesLocationDerivedValuesWithoutPolling() {
        assertTrue(both.visibleAt(1899).distance.startsWith("相距"))
        val expired = both.visibleAt(1900)
        assertNull(expired.partner?.latitude)
        assertNull(expired.myPresence?.longitude)
        assertEquals("", expired.myCity)
        assertEquals("", expired.partner?.weatherSummary)
        assertEquals("", expired.partner?.geofenceLabel)
        assertEquals("距离未共享", expired.distance)
    }

    @Test fun ownLocationRequiresLocalConsentWithMatchingVersionAndMode() {
        assertNull(State().receive(point, true, false, 1000).myPresence?.latitude)
        val remote = point.copy(locationRevision = 9)
        assertNull(both.receive(remote, true, false, 1000).myPresence?.latitude)
        val city = State(locationShared = true, revision = 8, sharing = SharingMode.City)
        assertNull(city.receive(point, true, false, 1000).myPresence?.latitude)
    }
}
