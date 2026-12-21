package com.anki.loomi.home

import com.anki.loomi.model.*
import org.junit.Assert.*
import org.junit.Test

/** 从服务响应到位置卡的授权、精度、撤回与过期边界。 */
class MeetingTest {
    @Test fun onlyAutofilledPointAndMapDependOnAnAvailableSource() {
        val empty = state.copy(myPresence = null).meetingMapScope()
        val fresh = state.meetingMapScope()
        assertEquals(empty.manual, fresh.manual)
        assertNotEquals(empty, fresh)
        assertNotEquals(fresh, state.copy(myPresence = mine.copy(latitude = null)).meetingMapScope())
        assertNotEquals(fresh, state.copy(myStale = true).meetingMapScope())
        assertNotEquals(fresh.manual, state.copy(memberKey = "b/ab").meetingMapScope().manual)
        assertNotEquals(fresh.manual, state.copy(finePermission = false).meetingMapScope().manual)
        assertNotEquals(fresh.manual, state.copy(revision = 2).meetingMapScope().manual)
    }
    @Test fun meetingCameraAndDraftShareOnlyTheCurrentFixAuthorization() {
        val identity = state.meetingMapScope()
        assertEquals(identity, state.copy(meetingBusy = true).meetingMapScope())
        assertNotEquals(identity, state.copy(finePermission = false).meetingMapScope())
        assertNotEquals(identity, state.copy(revision = 3).meetingMapScope())
        assertNotEquals(identity, state.copy(memberKey = "b/ab").meetingMapScope())
        assertNotEquals(identity, state.copy(sharing = SharingMode.City).meetingMapScope())
        assertNotEquals(identity, state.copy(myPresence = null).meetingMapScope())
    }
    @Test fun staleWriteAfterInvalidationCannotRepopulateEitherPlaceOrHistory() {
        val active = agreed.copy(trend = true, trendMine = true, trendPeer = true,
            round = "r1", samples = listOf(DistanceSample(1000, 800)))
        val stale = state.copy(meeting = active, meetingBusy = true).visibleAt(1001)
        val invalidated = stale.acceptMeeting(active, superseded = true, at = 1001)
        assertNull(invalidated.meeting)
        assertNull(invalidated.myArrival)
        assertNull(invalidated.peerArrival)
        assertFalse(invalidated.meetingBusy)
        val stopped = stale.acceptMeeting(agreed, superseded = false, at = 1001)
        assertTrue(stopped.meeting?.samples.orEmpty().isEmpty())
        assertEquals("r1", active.command(MeetingAction.Disable).round)
        assertEquals("", active.command(MeetingAction.Remove).round)
    }
    @Test fun sharedDaysUseTheSameMidnightEvenWhenPhonesHaveDifferentTimeZones() {
        // 相差一小时的两个时间点恰好跨 UTC+8 的零点。
        val days = agreed.copy(samples = listOf(DistanceSample(57599, 1200), DistanceSample(61199, 1100)))
            .dailyDistances()
        assertEquals(2, days.size)
        assertTrue(days.first().contains("1970-01-02") && days.first().contains("00:59"))
        assertTrue(days.last().contains("1970-01-01") && days.last().contains("23:59"))
    }

    @Test fun fillingFromExistingFixRequiresPermissionCurrentRevisionAndFreshPoint() {
        assertEquals(0.0, state.freshMeetingPoint(1119)?.latitude)
        assertNull(state.freshMeetingPoint(1120))
        assertNull(state.copy(finePermission = false).freshMeetingPoint(1001))
        assertNull(state.copy(revision = 3).freshMeetingPoint(1001))
        assertNull(state.copy(memberKey = "b/ab").freshMeetingPoint(1001))
        assertNull(state.copy(myPresence = mine.copy(locationAccuracy = 0.0)).freshMeetingPoint(1001))
    }
    private val place = MeetingPlace("车站", 0.0, 0.0, 100)
    private val mine = Presence(userId = "a", coupleId = "ab", locationMode = "precise",
        locationRevision = 1, latitude = 0.0, longitude = 0.0, sampledAt = 1000, locationAccuracy = 10.0)
    private val peer = mine.copy(userId = "b", latitude = .002)
    private val agreed = MeetingState("ab", "a", "v", place = place, confirmed = true)
    private val state = State(memberKey = "a/ab", finePermission = true, sharing = SharingMode.Precise,
        locationShared = true, revision = 1, meeting = agreed, partner = peer, myPresence = mine)

    @Test fun arrivalNeedsBothApprovalsAndFreshPreciseFixes() {
        assertEquals(Arrival.Inside, state.visibleAt(1119).myArrival)
        assertEquals(Arrival.Outside, state.visibleAt(1119).peerArrival)
        assertEquals(Arrival.Stale, state.visibleAt(1120).myArrival)
        assertEquals(Arrival.Stale, state.visibleAt(1120).peerArrival)
        assertNull(state.copy(meeting = agreed.copy(confirmed = false)).visibleAt(1000).myArrival)
        assertNull(state.copy(memberKey = "c/cd").visibleAt(1000).peerArrival)
        assertEquals(Arrival.Unknown, state.copy(revision = 2).visibleAt(1000).myArrival)
        assertEquals(Arrival.Unknown, state.copy(sharing = SharingMode.City).visibleAt(1000).myArrival)
        assertEquals(Arrival.Unknown, state.receive(peer.copy(locationRevision = 2, locationMode = "off"),
            false, false, 1000).peerArrival)
        assertEquals(Arrival.Unknown, state.copy(myPresence = mine.copy(sampledAt = 1031)).visibleAt(1000).myArrival)
    }

    @Test fun uncertainAccuracyCannotProduceArrival() {
        for (fix in listOf(mine.copy(locationAccuracy = 0.0), mine.copy(latitude = .0009),
            mine.copy(locationAccuracy = 210.0, latitude = .005))) {
            assertEquals(Arrival.Uncertain, state.copy(myPresence = fix).visibleAt(1001).myArrival)
        }
    }

    @Test fun trendAgesOutWithoutRefreshAndCannotCrossAccounts() {
        val samples = listOf(DistanceSample(1000, 1200), DistanceSample(5000, 1100))
        val active = state.copy(meeting = agreed.copy(trend = true, trendMine = true, trendPeer = true, samples = samples))
        assertEquals(listOf(samples.last()), active.visibleAt(605800).meeting?.samples)
        assertNull(active.copy(memberKey = "b/ab").visibleAt(5000).meeting)
        assertTrue(active.copy(sharing = SharingMode.Off).visibleAt(5000).meeting?.samples.orEmpty().isEmpty())
    }

    @Test fun placeDraftRequiresExplicitBoundedCoordinates() {
        assertNull(PlaceDraft("站", "", "", "100").value())
        assertNull(PlaceDraft("站", "NaN", "30", "100").value())
        assertNull(PlaceDraft("站", "30", "181", "100").value())
        assertEquals(place, PlaceDraft("车站", "0", "0", "100").value())
    }
}
