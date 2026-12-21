package com.anki.loomi

import android.app.NotificationManager
import android.media.AudioManager
import com.anki.loomi.model.*
import com.anki.loomi.network.Api
import com.anki.loomi.network.Envelope
import com.anki.loomi.network.LivePat
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.launch
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test
import org.mockito.Mockito.*

/** A pat can only be consumed by the same pair, session and socket before its ticket expires. */
@OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)
class MomentTest {
    private val who = Membership("me", Couple("pair", status = "active", partnerId = "you"))
    private val login = MutableStateFlow<Session?>(Session(User("me", gender = "female"), "s", "", "", 0))
    private val online = MutableStateFlow(true)
    private val events = MutableSharedFlow<Envelope>()
    private val api = mock(Api::class.java).also {
        `when`(it.sessions).thenReturn(login)
        `when`(it.cardOnline).thenReturn(online)
        `when`(it.events).thenReturn(events)
    }

    @Test fun claimGatesAndSystemSilence(): Unit = runTest {
        var current = true
        val ticket = LivePat("pair", "you", "s", "id") { current }
        val request = MomentRequest("pair", MomentOp.Claim, ticket = "id")
        `when`(api.moment("s", request)).thenAnswer {
            current = false
            MomentReply("pair", now = 100, pat = PatResult.Accepted, patExpires = 105)
        }.thenReturn(MomentReply("pair", now = 100, pat = PatResult.Accepted, patExpires = 105))
        assertFalse(acceptPat(api, ticket, { testScheduler.currentTime }) { who })
        current = true
        assertTrue(acceptPat(api, ticket, { testScheduler.currentTime }) { who })
        assertFalse(acceptPat(api, ticket, { testScheduler.currentTime }) { who.copy(pair = who.pair.copy(status = "cooling_off")) })
        val nearExpiry = MomentReply("pair", now = 104, pat = PatResult.Accepted, patExpires = 105)
        `when`(api.moment("s", request)).thenReturn(nearExpiry)
        assertFalse(acceptPat(api, ticket, { testScheduler.currentTime }) { who })
        login.value = null
        assertFalse(acceptPat(api, ticket, { testScheduler.currentTime }) { who })
        assertFalse(patAudible(AudioManager.RINGER_MODE_SILENT, NotificationManager.INTERRUPTION_FILTER_ALL))
        assertFalse(patAudible(AudioManager.RINGER_MODE_NORMAL, NotificationManager.INTERRUPTION_FILTER_PRIORITY))
        assertTrue(patAudible(AudioManager.RINGER_MODE_VIBRATE, NotificationManager.INTERRUPTION_FILTER_ALL))
    }

    /** A stale timer must not restore the other user's body following a rejected write. */
    @Test fun deniedWhileShowingTwoDeadlines(): Unit = runTest {
        val get = MomentRequest("pair", MomentOp.Get)
        val reply = MomentReply("pair", 100, true, Moment("mine", "", 102), Moment("partner", "", 150))
        `when`(api.moment("s", get)).thenReturn(reply)
        `when`(api.moment("s", MomentRequest("pair", MomentOp.Clear))).thenAnswer { throw RequestFailure(403, "denied") }
        val controller = MomentController(backgroundScope, api, who, "s", { who }) { testScheduler.currentTime }
        backgroundScope.launch { controller.observe() }
        runCurrent()
        assertNotNull(controller.state.value.partner)
        controller.accept(MomentAction.Clear)
        runCurrent()
        assertNull(controller.state.value.partner)
        advanceTimeBy(2100)
        runCurrent()
        assertNull(controller.state.value.partner)
    }

    /** Server timestamps are truncated to seconds. Never show a body during the uncertain last second. */
    @Test fun hidesBothMomentsAtConservativeSecondBoundary(): Unit = runTest {
        val reply = MomentReply("pair", 100, true, Moment("mine", "", 101), Moment("partner", "", 102))
        `when`(api.moment("s", MomentRequest("pair", MomentOp.Get))).thenReturn(reply)
        val controller = MomentController(backgroundScope, api, who, "s", { who }) { testScheduler.currentTime }
        backgroundScope.launch { controller.observe() }
        runCurrent()
        assertNull(controller.state.value.mine)
        advanceTimeBy(999)
        runCurrent()
        assertNotNull(controller.state.value.partner)
        advanceTimeBy(1)
        runCurrent()
        assertNull(controller.state.value.partner)
        assertEquals(true, controller.state.value.receiving)
    }

    @Test fun expiryReconnectionLogoutAndFailureDoNotReplay(): Unit = runTest {
        val get = MomentRequest("pair", MomentOp.Get)
        val reply = MomentReply("pair", 100, true, partner = Moment("private", "company", 102))
        `when`(api.moment("s", get)).thenReturn(reply, reply.copy(partner = null))
        val controller = MomentController(backgroundScope, api, who, "s", { who }) { testScheduler.currentTime }
        backgroundScope.launch { controller.observe() }
        runCurrent()
        assertEquals("private", controller.state.value.partner?.mood)
        advanceTimeBy(2000)
        runCurrent()
        assertNull(controller.state.value.partner)
        online.value = false
        runCurrent()
        controller.accept(MomentAction.Pat)
        runCurrent()
        online.value = true
        runCurrent()
        assertNull(controller.state.value.partner)
        verify(api, never()).moment("s", MomentRequest("pair", MomentOp.Pat))
        val share = MomentRequest("pair", MomentOp.Share, mood = "draft", hours = 4)
        `when`(api.moment("s", share)).thenAnswer { throw RequestFailure(404, "old") }
        controller.accept(MomentAction.Share("draft", "", 4))
        runCurrent()
        assertTrue(controller.state.value.status.contains("暂不支持"))
        assertNull(controller.state.value.mine)
        login.value = null
        runCurrent()
        controller.accept(MomentAction.Share("draft", "", 4))
        runCurrent()
        verify(api, times(1)).moment("s", share)
    }
}
