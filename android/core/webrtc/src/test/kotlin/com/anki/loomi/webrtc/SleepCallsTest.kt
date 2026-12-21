package com.anki.loomi.webrtc

import com.anki.loomi.model.*
import com.anki.loomi.network.Envelope
import com.anki.loomi.network.VoiceLine
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.*
import kotlinx.serialization.json.*
import org.junit.Assert.*
import org.junit.Test

/** 模拟实时服务器的多设备广播，媒体与 Android 服务由测试端显式确认。 */
@OptIn(ExperimentalCoroutinesApi::class)
class SleepCallsTest {
    private class Phone(val scope: TestScope, val me: String, val other: String) : SleepMedia, SleepForeground {
        val member = Membership(me, Couple("pair", partnerId = other, status = "active"))
        var live = true
        var permission = true
        var ready = false
        var starts = 0
        var releases = 0
        var connections = 0
        var answers = 0
        var peerOffer: String? = null
        var id = ""
        val sent = ArrayDeque<JsonElement>()
        val incoming = MutableSharedFlow<Envelope>(extraBufferCapacity = 16)
        val line = VoiceLine(member, "login", incoming, { live }) { sent.add(it.data) }
        override var call = Call()
        val sleep = SleepCalls(this) { scope.testScheduler.currentTime }
        val job: Job = scope.backgroundScope.launch { sleep.listen(line, this@Phone) { false } }
        override fun start(id: String, end: (String) -> Unit): Boolean {
            starts++
            this.id = id
            return permission
        }
        override fun status(id: String): VoiceStatus = when {
            !permission || this.id != id -> VoiceStatus.Failed
            ready -> VoiceStatus.Ready
            else -> VoiceStatus.Starting
        }
        override fun stop(id: String): Unit { releases++ }
        override fun open(offer: String?): Unit { connections++; peerOffer = offer }
        override fun answer(sdp: String): Unit { answers++ }
        override fun ice(signal: Signal): Unit = Unit
        override fun release(error: String): Unit { call = Call(error = error) }
        fun take(): JsonElement = sent.removeFirst().also {
            // 旧版 Calls 在 call_id 为空时直接丢弃，任何阶段都不能出现普通来电。
            assertEquals("", codec.decodeFromJsonElement<Signal>(it).callId)
        }
        fun receive(data: JsonElement): Unit {
            assertTrue(incoming.tryEmit(Envelope("webrtc.signal", other, "pair", data)))
            scope.runCurrent()
        }
        fun invite(): Unit { sleep.invite(member, "login"); scope.runCurrent() }
        fun accept(): Unit { sleep.accept(call.sleepId, member, "login"); scope.runCurrent() }
    }

    @Test fun onlySelectedDeviceCanNegotiateAfterBothForegroundServicesAreReady(): Unit = runTest {
        val host = Phone(this, "a", "b")
        val first = Phone(this, "b", "a")
        val second = Phone(this, "b", "a")
        runCurrent()
        host.invite()
        val invite = host.take()
        first.receive(invite)
        second.receive(invite)
        assertEquals(Phase.Ringing, first.call.phase)
        assertEquals(0, host.starts + first.starts)
        first.sleep.accept(first.call.sleepId, first.member, "new")
        assertEquals(Phase.Ringing, first.call.phase)
        first.accept()
        second.accept()
        val consent = first.take()
        host.receive(consent)
        host.receive(second.take())
        val selected = host.take()
        first.receive(selected)
        second.receive(selected)
        assertEquals(Phase.Idle, second.call.phase)
        assertEquals(0, second.starts)
        assertEquals(0, host.connections + first.connections)
        first.ready = true
        advanceTimeBy(1001)
        host.receive(first.take())
        assertEquals(1, host.starts)
        assertEquals(0, host.connections)
        host.ready = true
        advanceTimeBy(1001)
        assertEquals(1, host.connections)
        assertEquals(0, first.connections)
        host.sleep.signal(Signal(host.call.sleepId, "sleep", sdp = "offer"))
        runCurrent()
        val offer = host.take()
        first.receive(offer)
        first.receive(offer)
        assertEquals(1, first.connections)
        assertEquals("offer", first.peerOffer)
        first.sleep.signal(Signal(first.call.sleepId, "answer", sdp = "answer"))
        runCurrent()
        host.receive(first.take())
        assertEquals(1, host.answers)
        assertTrue(host.sleep.connected(host.call.sleepId))
        assertEquals(Phase.Connected, host.call.phase)
        host.sleep.timer(host.call.sleepId, 1)
        host.sleep.timer(host.call.sleepId, 0)
        assertEquals(0L, host.call.endAt)
        host.sleep.end()
        runCurrent()
        first.receive(host.take())
        assertEquals(1, host.releases)
        assertEquals(1, first.releases)
        host.receive(consent)
        first.receive(invite)
        assertEquals(Phase.Idle, host.call.phase)
        assertEquals(Phase.Idle, first.call.phase)
    }

    @Test fun rejectTimeoutAndDetachedOwnerInvalidateConsent(): Unit = runTest {
        val host = Phone(this, "a", "b")
        val guest = Phone(this, "b", "a")
        runCurrent()
        host.invite()
        guest.receive(host.take())
        val old = guest.call.sleepId
        guest.sleep.end()
        runCurrent()
        host.receive(guest.take())
        assertEquals(Phase.Idle, host.call.phase)
        val withdrawn = host.take()
        host.invite()
        guest.receive(host.take())
        guest.receive(withdrawn)
        guest.sleep.accept(old, guest.member, "login")
        assertEquals(Phase.Ringing, guest.call.phase)
        advanceTimeBy(60001)
        assertEquals(Phase.Idle, host.call.phase)
        assertEquals(Phase.Idle, guest.call.phase)
        assertEquals(0, guest.starts + host.starts)
        host.invite()
        host.job.cancel()
        runCurrent()
        assertEquals(Phase.Idle, host.call.phase)
    }

    @Test fun lossOfPermissionOrConnectionAndServiceFailureReleaseBothSides(): Unit = runTest {
        for (failure in listOf("permission", "service", "socket", "heartbeat", "timer", "owner")) {
            val host = Phone(this, "a", "b")
            val guest = Phone(this, "b", "a")
            runCurrent()
            host.invite()
            guest.receive(host.take())
            guest.accept()
            host.receive(guest.take())
            guest.ready = true
            guest.receive(host.take())
            advanceTimeBy(1001)
            host.ready = failure != "service"
            host.receive(guest.take())
            advanceTimeBy(1001)
            if (failure != "service") {
                host.sleep.signal(Signal(host.call.sleepId, "sleep", sdp = "offer"))
                runCurrent()
                guest.receive(host.take())
                guest.call = guest.call.copy(phase = Phase.Connected)
                host.call = host.call.copy(phase = Phase.Connected)
                when (failure) {
                    "permission" -> host.permission = false
                    "socket" -> host.live = false
                    "owner" -> host.job.cancel()
                    "timer" -> {
                        host.sleep.timer(host.call.sleepId, 1)
                        repeat(6) {
                            advanceTimeBy(9999)
                            while (guest.sent.isNotEmpty()) host.receive(guest.take())
                            while (host.sent.isNotEmpty()) guest.receive(host.take())
                            assertEquals(Phase.Connected, host.call.phase)
                        }
                    }
                }
            }
            advanceTimeBy(if (failure == "heartbeat") 30000 else if (failure == "service") 6000 else 1100)
            assertEquals(failure, Phase.Idle, host.call.phase)
            assertEquals(failure, 1, host.releases)
            if (failure == "service") assertEquals(0, host.connections)
            advanceTimeBy(61000)
            assertEquals(1, guest.releases)
        }
    }

    /** 即使对端发送拼接的过期同意、错误配对或越序协商，也不能借机开麦。 */
    @Test fun invalidAndPrematurePacketsNeverOpenMicrophone(): Unit = runTest {
        val host = Phone(this, "a", "b")
        val guest = Phone(this, "b", "a")
        runCurrent()
        host.sleep.invite(host.member, "stale")
        assertTrue(host.sent.isEmpty())
        host.invite()
        val invite = host.take().jsonObject
        guest.receive(JsonObject(invite + ("pair" to JsonPrimitive("other"))))
        assertEquals(Phase.Idle, guest.call.phase)
        guest.receive(invite)
        guest.accept()
        val accepted = guest.take().jsonObject
        val early = JsonObject(accepted + mapOf("sleep" to JsonPrimitive("Offer"), "sdp" to JsonPrimitive("early")))
        guest.receive(early)
        host.receive(early)
        host.receive(JsonObject(accepted + ("invitation" to JsonPrimitive("x".repeat(36)))))
        assertTrue(host.sent.isEmpty())
        assertEquals(0, guest.starts + host.starts + host.connections + guest.connections)
        host.receive(accepted)
        guest.permission = false
        guest.receive(host.take())
        assertTrue(guest.call.error.isNotEmpty())
        assertEquals(0, guest.connections)
        assertEquals(1, guest.releases)
        host.receive(guest.take())
        assertEquals(Phase.Idle, host.call.phase)
        assertEquals(0, host.starts)
    }

    /** 启动后双方同时取消，仅释放自己的一次服务，旧定时器不影响新邀请。 */
    @Test fun simultaneousHangupAndStaleCallbackAreIdempotent(): Unit = runTest {
        val host = Phone(this, "a", "b")
        val guest = Phone(this, "b", "a")
        runCurrent()
        host.invite()
        guest.receive(host.take())
        guest.accept()
        host.receive(guest.take())
        guest.ready = true
        guest.receive(host.take())
        advanceTimeBy(1000)
        host.receive(guest.take())
        val old = host.call.sleepId
        host.sleep.end()
        guest.sleep.end()
        runCurrent()
        host.invite()
        host.receive(guest.take())
        guest.receive(host.take())
        host.sleep.timer(old, 10)
        assertEquals(0L, host.call.endAt)
        assertEquals(Phase.Connecting, host.call.phase)
        assertEquals(1, host.releases)
        assertEquals(1, guest.releases)
    }

    /** 故意让接通回调在 60 秒边界排在计时任务之前，不能跳过超时门禁。 */
    @Test fun lateConnectedCallbackCannotReviveTimedOutCall(): Unit = runTest {
        val host = Phone(this, "a", "b")
        val guest = Phone(this, "b", "a")
        runCurrent()
        host.invite()
        guest.receive(host.take())
        guest.accept()
        host.receive(guest.take())
        guest.ready = true
        guest.receive(host.take())
        advanceTimeBy(1000)
        host.ready = true
        host.receive(guest.take())
        advanceTimeBy(1000)
        val id = host.call.sleepId
        assertFalse(host.sleep.connected(id))
        host.sleep.signal(Signal(id, "sleep", sdp = "offer"))
        runCurrent()
        guest.receive(host.take())
        guest.sleep.signal(Signal(guest.call.sleepId, "answer", sdp = "answer"))
        runCurrent()
        host.receive(guest.take())
        advanceTimeBy(58000)
        assertEquals(Phase.Connecting, host.call.phase)
        assertFalse(host.sleep.connected(id))
        assertEquals(Phase.Idle, host.call.phase)
        assertEquals(1, host.releases)
    }
}
