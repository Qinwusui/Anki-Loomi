package com.anki.loomi.model

import org.junit.Assert.*
import org.junit.Test

/** 授权迁移和派生数据的边界不依赖手机定位或网络。 */
class LocationSharingTest {
    private val active = Membership("me", Couple(id = "pair", status = "active"))

    @Test fun legacyPreferenceDoesNotAuthorizeNewSharing() {
        val old = codec.decodeFromString<Privacy>("""{"location":true,"weather":true,"fence":true,"latitude":1.0}""")
        assertEquals(Privacy(sharingKey = active.key), old.forMember(active))
    }

    @Test fun changingPartnerOrCoolingLosesConsentAndFence() {
        val p = Privacy(sharing = SharingMode.Precise, sharingKey = active.key, sharingRevision = 3,
            latitude = 1.0, longitude = 2.0, weather = true, fence = true, battery = true)
        assertEquals(p, p.forMember(active))
        for (member in listOf(active.copy(uid = "other"), active.copy(pair = active.pair.copy(id = "new")),
            active.copy(pair = active.pair.copy(status = "cooling_off")))) {
            assertEquals(Privacy(sharingKey = member.key, battery = true), p.forMember(member))
        }
    }

    @Test fun cityNeverExposesCoordinatesOrFenceAndExpiresAtFifteenMinutes() {
        assertEquals(-12.3, SharingMode.City.coordinate(-12.321), 0.0)
        val point = Presence(locationMode = "city", sampledAt = 100, latitude = 1.0, longitude = 2.0,
            city = "城市", weatherSummary = "晴", geofenceLabel = "围栏", locationAccuracy = 20.0,
            updatedAt = 999, batteryPct = 50)
        val city = point.visibleLocation(999)
        assertEquals("城市", cityLabel(city))
        assertNull(city.latitude)
        assertNull(city.longitude)
        assertEquals("", city.geofenceLabel)
        val expired = city.visibleLocation(1000)
        assertEquals("off", expired.locationMode)
        assertEquals("", expired.weatherSummary)
        assertEquals("", expired.city)
        assertEquals(50, expired.batteryPct)
        assertNull(point.copy(locationMode = "off").visibleLocation(101).latitude)
    }

    @Test fun exactFixUsesSampleTimeEvenIfStatusWasJustUpdated() {
        val exact = Presence(locationMode = "precise", sampledAt = 100, latitude = 1.0, longitude = 2.0, updatedAt = 1050)
        assertEquals(exact, exact.visibleLocation(219))
        assertNull(exact.visibleLocation(1050).latitude)
        assertNull(exact.visibleLocation(69).latitude)
    }
}
