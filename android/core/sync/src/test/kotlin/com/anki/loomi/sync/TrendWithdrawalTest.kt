package com.anki.loomi.sync

import com.anki.loomi.model.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.test.*
import org.junit.Assert.*
import org.junit.Test
import java.io.IOException

/** 操作属于登录会话，观察者退出不可打断撤回，换号必须中断。 */
@OptIn(ExperimentalCoroutinesApi::class)
class TrendWithdrawalTest {
    private val member = MutableStateFlow(Membership("a", Couple(id = "ab", status = "active")))
    private val login = MutableStateFlow<Session?>(Session(User("a"), "login", "", "", 5000))
    private val active = MeetingState("ab", "a", "v", trendMine = true, trendPeer = true, trend = true, round = "one")
    private val off = MeetingState("ab", "a", "v2")
    private val command = active.command(MeetingAction.Disable)

    @Test fun leavingPageDoesNotCancelAndFailureRemainsUntilNewRead(): Unit = runTest {
        val gate = CompletableDeferred<Unit>()
        val calls = mutableListOf<MeetingRequest?>()
        val relay = TrendWithdrawal(backgroundScope, member, login) { _, _, request ->
            calls.add(request)
            gate.await()
            throw IOException()
        }
        val page = launch { relay.status.collect() }
        relay.stop("login", command)
        runCurrent()
        page.cancel()
        assertEquals(WithdrawalPhase.Sending, relay.status.value?.phase)
        gate.complete(Unit)
        runCurrent()
        assertEquals(listOf(command, null), calls)
        assertEquals(WithdrawalPhase.Unconfirmed, relay.status.value?.phase)
        relay.checked("login", active)
        assertEquals(WithdrawalPhase.Unconfirmed, relay.status.value?.phase)
        relay.checked("login", off)
        assertNull(relay.status.value)
    }

    @Test fun lostReceiptRechecksWithoutWritingAgain(): Unit = runTest {
        var attempts = 0
        val relay = TrendWithdrawal(backgroundScope, member, login) { _, _, request ->
            if (request != null) { attempts++; throw IOException() }
            off
        }
        relay.stop("login", command)
        runCurrent()
        assertEquals(1, attempts)
        assertNull(relay.status.value)
    }

    @Test fun oldSessionCannotProceedOrLeakFailureAfterLoginChanges(): Unit = runTest {
        var started = false
        var cancelled = false
        val relay = TrendWithdrawal(backgroundScope, member, login) { _, _, _ ->
            started = true
            try { awaitCancellation() } finally { cancelled = true }
        }
        relay.stop("stale", command)
        runCurrent()
        assertFalse(started)
        relay.stop("login", command)
        runCurrent()
        assertTrue(started)
        login.value = login.value?.copy(sessionId = "next")
        runCurrent()
        assertTrue(cancelled)
        assertNull(relay.status.value)
    }
}
