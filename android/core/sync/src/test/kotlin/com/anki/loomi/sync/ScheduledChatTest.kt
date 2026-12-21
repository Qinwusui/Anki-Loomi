package com.anki.loomi.sync

import com.anki.loomi.model.*
import org.junit.Assert.*
import org.junit.Test

class ScheduledChatTest {
    @Test fun voiceAlwaysUsesPrivatePartsOnLegacy(): Unit {
        val voice = ScheduledChat("id", 13, "voice", "clip.m4a", media = "part")
        assertEquals(Outgoing("id", "file", mediaId = "part"), voice.localMessage())
        assertTrue(voice.usesParts)
        assertEquals(Delivery.Confirm, voice.copy(awaitingReceipt = true).delivery(14))
    }

    @Test fun restartAndLostAcknowledgement(): Unit {
        val local = ScheduledChat("id", 100L, "text", "private")
        assertEquals(Delivery.Wait, local.delivery(99))
        assertEquals(Delivery.Send, local.delivery(1900))
        assertEquals(Delivery.Confirm, local.delivery(1901))
        for (row in listOf(local.copy(delegating = true), local.copy(revision = 1))) {
            val restored = codec.decodeFromString<ScheduledChat>(codec.encodeToString(row))
            assertEquals(Delivery.Server, restored.delivery(101))
        }
    }
}
