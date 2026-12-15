package com.anki.loomi.webrtc

/**
 * 纯 Kotlin 立体声 IMA-ADPCM 帧编解码器。
 * 每帧头部自带左右声道的 predictor(2B) + stepIndex(1B)，共 6 字节，丢包不破坏后续帧状态。
 */
internal object ImaAdpcm {
    private val STEP_TABLE = intArrayOf(
        7, 8, 9, 10, 11, 12, 13, 14, 16, 17, 19, 21, 23, 25, 28, 31,
        34, 37, 41, 45, 50, 55, 60, 66, 73, 80, 88, 97, 107, 118, 130, 143,
        157, 173, 190, 209, 230, 253, 279, 307, 337, 371, 408, 449, 494, 544, 598, 658,
        724, 796, 876, 963, 1060, 1166, 1282, 1411, 1552, 1707, 1878, 2066, 2272, 2499, 2749, 3024,
        3327, 3660, 4026, 4428, 4871, 5358, 5894, 6484, 7132, 7845, 8630, 9493, 10442, 11487, 12635, 13899,
        15289, 16818, 18500, 20350, 22385, 24623, 27086, 29794, 32767,
    )
    private val INDEX_TABLE = intArrayOf(-1, -1, -1, -1, 2, 4, 6, 8, -1, -1, -1, -1, 2, 4, 6, 8)

    data class ChannelState(var predictor: Int = 0, var stepIndex: Int = 0)

    fun encodeStereo(pcm: ByteArray, lengthBytes: Int, left: ChannelState, right: ChannelState): ByteArray {
        val samplePairs = lengthBytes / 4
        val payloadBytes = samplePairs
        val out = ByteArray(6 + payloadBytes)
        // 写入头部状态（编码前状态）
        out[0] = (left.predictor and 0xFF).toByte()
        out[1] = ((left.predictor ushr 8) and 0xFF).toByte()
        out[2] = left.stepIndex.coerceIn(0, 88).toByte()
        out[3] = (right.predictor and 0xFF).toByte()
        out[4] = ((right.predictor ushr 8) and 0xFF).toByte()
        out[5] = right.stepIndex.coerceIn(0, 88).toByte()

        var inIdx = 0
        var outIdx = 6
        for (i in 0 until samplePairs) {
            val lSample = ((pcm[inIdx].toInt() and 0xFF) or (pcm[inIdx + 1].toInt() shl 8)).toShort().toInt()
            val rSample = ((pcm[inIdx + 2].toInt() and 0xFF) or (pcm[inIdx + 3].toInt() shl 8)).toShort().toInt()
            inIdx += 4
            val lNibble = encodeSample(lSample, left)
            val rNibble = encodeSample(rSample, right)
            out[outIdx++] = ((lNibble and 0x0F) or ((rNibble and 0x0F) shl 4)).toByte()
        }
        return out
    }

    fun decodeStereo(packet: ByteArray): ByteArray? {
        if (packet.size <= 6) return null
        val left = ChannelState(
            predictor = ((packet[0].toInt() and 0xFF) or (packet[1].toInt() shl 8)).toShort().toInt(),
            stepIndex = (packet[2].toInt() and 0xFF).coerceIn(0, 88),
        )
        val right = ChannelState(
            predictor = ((packet[3].toInt() and 0xFF) or (packet[4].toInt() shl 8)).toShort().toInt(),
            stepIndex = (packet[5].toInt() and 0xFF).coerceIn(0, 88),
        )
        val pairs = packet.size - 6
        val pcm = ByteArray(pairs * 4)
        var outIdx = 0
        for (i in 6 until packet.size) {
            val b = packet[i].toInt() and 0xFF
            val lSample = decodeNibble(b and 0x0F, left)
            val rSample = decodeNibble((b ushr 4) and 0x0F, right)
            pcm[outIdx++] = (lSample and 0xFF).toByte()
            pcm[outIdx++] = ((lSample ushr 8) and 0xFF).toByte()
            pcm[outIdx++] = (rSample and 0xFF).toByte()
            pcm[outIdx++] = ((rSample ushr 8) and 0xFF).toByte()
        }
        return pcm
    }

    private fun encodeSample(sample: Int, state: ChannelState): Int {
        var step = STEP_TABLE[state.stepIndex]
        var diff = sample - state.predictor
        var nibble = 0
        if (diff < 0) {
            nibble = 8
            diff = -diff
        }
        var delta = step shr 3
        if (diff >= step) {
            nibble = nibble or 4
            diff -= step
            delta += step
        }
        step = step shr 1
        if (diff >= step) {
            nibble = nibble or 2
            diff -= step
            delta += step
        }
        step = step shr 1
        if (diff >= step) {
            nibble = nibble or 1
            delta += step
        }
        state.predictor = (if ((nibble and 8) != 0) state.predictor - delta else state.predictor + delta)
            .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
        state.stepIndex = (state.stepIndex + INDEX_TABLE[nibble]).coerceIn(0, 88)
        return nibble
    }

    private fun decodeNibble(nibble: Int, state: ChannelState): Int {
        val step = STEP_TABLE[state.stepIndex]
        var delta = step shr 3
        if ((nibble and 4) != 0) delta += step
        if ((nibble and 2) != 0) delta += step shr 1
        if ((nibble and 1) != 0) delta += step shr 2
        state.predictor = (if ((nibble and 8) != 0) state.predictor - delta else state.predictor + delta)
            .coerceIn(Short.MIN_VALUE.toInt(), Short.MAX_VALUE.toInt())
        state.stepIndex = (state.stepIndex + INDEX_TABLE[nibble]).coerceIn(0, 88)
        return state.predictor
    }
}
