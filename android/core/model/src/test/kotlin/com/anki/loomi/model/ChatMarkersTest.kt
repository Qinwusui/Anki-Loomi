package com.anki.loomi.model

import java.time.Instant
import java.time.ZoneId
import org.junit.Assert.*
import org.junit.Test

/** Scheduled instants and execution instants are independent, including after an offline restart. */
class ChatMarkersTest {
    private val zone = ZoneId.of("Asia/Taipei")
    private val midnight = Instant.parse("2026-12-18T16:00:00Z").epochSecond
    private val quiet = MarkerSettings(quiet = true, start = 22, end = 7)

    @Test fun quietNeverReplaysAfterMidnightOrRecovery(): Unit {
        val due = Marker("night", 1, midnight - 1)
        val book = ChatMarkers(snoozes = listOf(due), settings = quiet)
        val wake = midnight + 7 * 3600
        val result = book.consume("me", wake, zone, emptySet())
        assertTrue(result.alerts.isEmpty())
        assertTrue(result.book.snoozes.single().done)
        assertTrue(result.book.copy(settings = MarkerSettings()).consume("me", wake, zone, emptySet()).alerts.isEmpty())
        assertFalse(quiet.permits(midnight - 3 * 3600, midnight, zone))
        assertTrue(quiet.permits(wake, wake, zone))
        assertFalse(quiet.copy(start = 7, end = 8).permits(wake, wake, zone))
        assertFalse(quiet.copy(enabled = false).permits(wake, wake, zone))
    }

    @Test fun acceptedRecipientOnlyWithSingleClaimAndMergedOwnReminder(): Unit {
        val row = Marker("m", 1, midnight)
        val remote = MarkerBoard(emptyList(), listOf(
            MarkerInvite("m", 1, midnight, "other", MarkerStatus.Accepted),
            MarkerInvite("other", 2, midnight, "me", MarkerStatus.Accepted),
            MarkerInvite("pending", 3, midnight, "other", MarkerStatus.Pending),
        ), false)
        val before = ChatMarkers(snoozes = listOf(row), remote = remote)
        assertEquals(listOf("m"), before.claimable("me", midnight).map { it.message })
        val result = before.consume("me", midnight, zone, setOf("m"))
        assertEquals(setOf("m"), result.alerts)
        assertTrue(result.book.consume("me", midnight, zone, emptySet()).alerts.isEmpty())
        assertTrue(before.copy(settings = quiet).consume("me", midnight + 30000, zone, setOf("m")).alerts.isEmpty())
        assertTrue(before.copy(snoozes = emptyList()).consume("me", midnight, zone, emptySet()).alerts.isEmpty())
    }

    @Test fun offlineInviteRemainsSilentWhenSettingsChangeBeforeClaim(): Unit {
        val row = MarkerInvite("m", 1, midnight, "other", MarkerStatus.Accepted)
        val before = ChatMarkers(settings = quiet, remote = MarkerBoard(emptyList(), listOf(row), false))
        val offline = before.consume("me", midnight, zone, emptySet()).book
        val recovered = offline.copy(settings = MarkerSettings(),
            remote = before.remote.copy(invites = listOf(row.copy(state = MarkerStatus.Claimed))))
        assertTrue(recovered.consume("me", midnight + 30000, zone, setOf("m")).alerts.isEmpty())
    }

    @Test fun expiredPinAndRecallRemoveOnlyMatchingReferences(): Unit {
        val gone = Marker("m", 1, midnight)
        val keep = Marker("n", 2, 0)
        val initial = ChatMarkers(pins = listOf(gone, keep), snoozes = listOf(gone),
            remote = MarkerBoard(listOf(gone), listOf(MarkerInvite("m", 1, midnight, "other", MarkerStatus.Pending)), false))
        assertEquals(listOf(keep), initial.prune(midnight).pins)
        assertTrue(initial.prune(midnight).remote.pins.isEmpty())
        assertEquals(ChatMarkers(pins = listOf(keep)), initial.without("m"))
    }
}
