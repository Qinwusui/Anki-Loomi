package com.anki.loomi.webrtc

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.PI
import kotlin.math.sin

class ImaAdpcmTest {
    @Test
    fun stereoEncodeDecodePreservesWaveShape() {
        val samplePairs = 882 // 20ms @ 44.1kHz
        val pcm = ByteArray(samplePairs * 4)
        for (i in 0 until samplePairs) {
            val l = (sin(2.0 * PI * 440.0 * i / 44100.0) * 14000).toInt()
            val r = (sin(2.0 * PI * 880.0 * i / 44100.0) * 14000).toInt()
            pcm[i * 4] = (l and 0xFF).toByte()
            pcm[i * 4 + 1] = ((l ushr 8) and 0xFF).toByte()
            pcm[i * 4 + 2] = (r and 0xFF).toByte()
            pcm[i * 4 + 3] = ((r ushr 8) and 0xFF).toByte()
        }
        val packet = ImaAdpcm.encodeStereo(pcm, pcm.size, ImaAdpcm.ChannelState(), ImaAdpcm.ChannelState())
        assertEquals(6 + samplePairs, packet.size)
        val decoded = ImaAdpcm.decodeStereo(packet)
        assertNotNull(decoded)
        assertEquals(pcm.size, decoded!!.size)
        var nonZero = 0
        for (i in 0 until samplePairs) {
            val v = ((decoded[i * 4].toInt() and 0xFF) or (decoded[i * 4 + 1].toInt() shl 8)).toShort().toInt()
            if (v != 0) nonZero++
        }
        assertTrue(nonZero > samplePairs / 2)
    }
}
