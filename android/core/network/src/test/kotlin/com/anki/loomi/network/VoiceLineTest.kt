package com.anki.loomi.network

import com.anki.loomi.model.Couple
import com.anki.loomi.model.Membership
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.test.runTest
import kotlinx.serialization.json.JsonPrimitive
import org.junit.Assert.*
import org.junit.Test

/** 只允许当前连接、当前会话及同配对另一人发来的信令。 */
class VoiceLineTest {
    @Test fun staleConnectionsCannotSendOrReceive(): Unit = runTest {
        val me = Membership("me", Couple("pair", status = "active", partnerId = "other"))
        val event = Envelope("webrtc.signal", "other", "pair", JsonPrimitive("data"))
        val sent = mutableListOf<Envelope>()
        var live = true
        val line = VoiceLine(me, "login", MutableSharedFlow(), { live }) { sent.add(it) }
        assertTrue(line.belongs(me, "login"))
        assertTrue(sameSocketOwner(me, me.copy(pair = me.pair.copy(partnerOnline = true, partnerNickname = "updated"))))
        assertFalse(sameSocketOwner(me, me.copy(pair = me.pair.copy(status = "cooling_off"))))
        assertFalse(sameSocketOwner(me, me.copy(pair = me.pair.copy(partnerId = "changed"))))
        assertFalse(sameSocketOwner(me, me.copy(uid = "someone")))
        assertFalse(line.belongs(me, "new"))
        assertFalse(line.belongs(me.copy(pair = me.pair.copy(status = "cooling_off")), "login"))
        assertFalse(line.belongs(me.copy(pair = me.pair.copy(partnerId = "new")), "login"))
        assertTrue(line.accepts(event))
        assertFalse(line.accepts(event.copy(user_id = "me")))
        assertFalse(line.accepts(event.copy(user_id = "someone")))
        assertFalse(line.accepts(event.copy(couple_id = "new")))
        assertTrue(line.send(event.data))
        live = false
        assertFalse(line.accepts(event))
        assertFalse(line.send(event.data))
        assertEquals(listOf(Envelope("webrtc.signal", data = event.data)), sent)
    }
}
