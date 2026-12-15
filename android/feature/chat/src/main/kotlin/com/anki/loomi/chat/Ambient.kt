package com.anki.loomi.chat

import android.media.AudioFormat
import android.media.AudioTrack
import androidx.compose.runtime.Composable
import androidx.lifecycle.compose.LifecycleResumeEffect
import kotlin.random.Random

/** 低振幅静态 PCM 循环，无需持续占用音频写线程。 */
@Composable
internal fun Noise(ambience: Ambience) {
    LifecycleResumeEffect(ambience) {
        // 雨声为持续的宽频噪声，壁炉用低通底噪与衰减的爆裂声。
        var low = 0f
        var crackle = 0f
        val samples = ShortArray(22050 * 4) {
            val noise = Random.nextFloat() * 2f - 1f
            low += (noise - low) * .08f
            if (Random.nextInt(3800) == 0) crackle = 1f
            crackle *= .985f
            when (ambience) {
                Ambience.Rain -> (noise * 850 + low * 1100).toInt().toShort()
                Ambience.Fire -> (low * 2200 + crackle * noise * 3700).toInt().toShort()
            }
        }
        val format = AudioFormat.Builder().setSampleRate(22050)
            .setEncoding(AudioFormat.ENCODING_PCM_16BIT).setChannelMask(AudioFormat.CHANNEL_OUT_MONO).build()
        val track = AudioTrack.Builder().setAudioFormat(format).setTransferMode(AudioTrack.MODE_STATIC)
            .setBufferSizeInBytes(samples.size * 2).build()
        track.write(samples, 0, samples.size)
        track.setLoopPoints(0, samples.size, -1)
        track.play()
        onPauseOrDispose { track.stop(); track.release() }
    }
}
