package com.anki.loomi.sync

import com.anki.loomi.model.*
import kotlinx.coroutines.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test

/** 真实同步入口使用虚拟单调时钟，不以设备日期和消息帧作为双人计时依据。 */
class FocusRelayTest {
    private val who = Membership("me", Couple("pair", status = "active", partnerId = "peer"))
    private val read = DuoRequest("pair", DuoAction.Read)
    private val clock = Entry("mine", "me", title = "阅读", endsAt = 1900, active = 1)
    private val peer = clock.copy(id = "other", userId = "peer")
    private val running = DuoState("pair", 1000, "key", listOf(clock, peer), DuoMode.Together, "mine")

    @Test fun disconnectedClockExpiresWithoutIssuingCredit(): Unit = runTest {
        var stamp = 0L
        var remote = running
        val relay = FocusRelay({ _, _ -> remote }, { _, _ -> true }, { stamp })
        relay.reset(who, "s")
        relay.refreshLive("s", "pair")
        assertEquals(2, relay.focus.value.size)
        relay.offline()
        stamp = 300
        assertFalse(relay.view.value.online)
        assertEquals(1300L, relay.view.value.now(stamp))
        remote = running.copy(now = 1300, active = listOf(clock), mode = DuoMode.Choice)
        relay.submit("s", read)
        assertEquals(DuoMode.Choice, relay.view.value.state?.mode)
        stamp = 901
        assertTrue(relay.tick())
        assertTrue(relay.focus.value.isEmpty())
        assertNull(relay.view.value.state?.finished)
        assertTrue(relay.view.value.state?.mine.isNullOrBlank())
    }

    @Test fun staleResultAndOldServerCannotRestoreOrAccept(): Unit = runTest {
        val block = CompletableDeferred<Unit>()
        val started = CompletableDeferred<Unit>()
        val relay = FocusRelay({ session, _ ->
            if (session == "s2") throw RequestFailure(404, "")
            started.complete(Unit)
            block.await()
            running
        }, { _, _ -> true }, { 10L })
        relay.reset(who, "s")
        val old = launch { try { relay.submit("s", read); fail() } catch (_: CancellationException) { } }
        started.await()
        relay.reset(who.copy(uid = "new"), "s2")
        block.complete(Unit)
        old.join()
        assertTrue(relay.focus.value.isEmpty())
        relay.submit("s2", read)
        assertTrue(relay.view.value.missing)
        assertNull(relay.view.value.state)
        relay.reset(null, "")
        assertFalse(relay.view.value.missing)
    }

    @Test fun peerFrameAndOfflineWritesCannotChangeTheClock(): Unit = runTest {
        var writes = 0
        val relay = FocusRelay({ _, command ->
            if (command.action != DuoAction.Read) writes++
            running
        }, { _, _ -> true }, { 10L })
        relay.reset(who, "s")
        relay.refreshLive("s", "pair")
        relay.legacy(listOf(clock.copy(endsAt = Long.MAX_VALUE)))
        assertEquals(running.active, relay.focus.value)
        relay.offline()
        try { relay.submit("s", DuoRequest("pair", DuoAction.Stop, "mine")); fail() }
        catch (_: IllegalStateException) { }
        relay.submit("s", read)
        assertEquals(0, writes)
    }

    /** A successful manual HTTP read does not subscribe the device to future exits. */
    @Test fun manualReadWhileDisconnectedKeepsWritesClosedUntilReconnect(): Unit = runTest {
        var remote = running
        val relay = FocusRelay({ _, _ -> remote }, { _, _ -> true }, { 100L })
        relay.reset(who, "s")
        relay.refreshLive("s", "pair")
        relay.offline()
        relay.submit("s", read)
        assertFalse(relay.view.value.online)
        remote = running.copy(now = 1100, active = listOf(clock), mode = DuoMode.Choice)
        relay.submit("s", read)
        assertEquals(DuoMode.Choice, relay.view.value.state?.mode)
        assertFalse(relay.view.value.online)
        try { relay.submit("s", DuoRequest("pair", DuoAction.Continue, "mine")); fail() }
        catch (_: IllegalStateException) { }
        relay.refreshLive("s", "pair")
        assertTrue(relay.view.value.online)
        assertEquals(DuoMode.Choice, relay.view.value.state?.mode)
        remote = remote.copy(mode = DuoMode.Solo)
        relay.submit("s", DuoRequest("pair", DuoAction.Continue, "mine"))
        assertEquals(DuoMode.Solo, relay.view.value.state?.mode)
    }
}
