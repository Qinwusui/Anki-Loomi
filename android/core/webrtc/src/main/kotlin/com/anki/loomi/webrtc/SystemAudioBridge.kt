package com.anki.loomi.webrtc

import android.annotation.SuppressLint
import android.media.AudioAttributes
import android.media.AudioFormat
import android.media.AudioPlaybackCaptureConfiguration
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.projection.MediaProjection
import android.os.Build
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 通过 WebRTC DataChannel 传输系统音频（Android 10+ AudioPlaybackCapture），
 * 避开 stream-webrtc-android 1.3.10 AudioRecordDataCallback 未接线的问题，且支持独立音量调节。
 */
internal class SystemAudioBridge {
    private val running = AtomicBoolean(false)
    private var captureThread: Thread? = null
    private var record: AudioRecord? = null
    private var track: AudioTrack? = null

    @Volatile
    private var volume = 1f

    @SuppressLint("MissingPermission")
    fun startCapture(projection: MediaProjection, sendPacket: (ByteArray) -> Unit): Boolean {
        if (Build.VERSION.SDK_INT < 29 || running.getAndSet(true)) return false
        return try {
            val config = AudioPlaybackCaptureConfiguration.Builder(projection)
                .addMatchingUsage(AudioAttributes.USAGE_MEDIA)
                .addMatchingUsage(AudioAttributes.USAGE_GAME)
                .addMatchingUsage(AudioAttributes.USAGE_UNKNOWN)
                .build()
            val sampleRate = 44100
            val format = AudioFormat.Builder()
                .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                .setSampleRate(sampleRate)
                .setChannelMask(AudioFormat.CHANNEL_IN_STEREO)
                .build()
            val frameBytes = 882 * 2 * 2 // 20ms @ 44.1kHz stereo 16-bit
            val minBuf = AudioRecord.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_IN_STEREO, AudioFormat.ENCODING_PCM_16BIT)
            val audioRecord = AudioRecord.Builder()
                .setAudioFormat(format)
                .setAudioPlaybackCaptureConfig(config)
                .setBufferSizeInBytes(maxOf(minBuf, frameBytes * 4))
                .build()
            if (audioRecord.state != AudioRecord.STATE_INITIALIZED) {
                audioRecord.release()
                running.set(false)
                return false
            }
            record = audioRecord
            audioRecord.startRecording()
            captureThread = Thread({
                val buf = ByteArray(frameBytes)
                val left = ImaAdpcm.ChannelState()
                val right = ImaAdpcm.ChannelState()
                while (running.get()) {
                    val read = audioRecord.read(buf, 0, buf.size, AudioRecord.READ_BLOCKING)
                    if (read >= 4) {
                        val aligned = read - (read % 4)
                        val encoded = ImaAdpcm.encodeStereo(buf, aligned, left, right)
                        sendPacket(encoded)
                    } else if (read < 0) {
                        break
                    }
                }
            }, "LoomiSysAudioCap").apply { isDaemon = true; start() }
            true
        } catch (_: Throwable) {
            stop()
            false
        }
    }

    fun startPlayback() {
        if (track != null) return
        val sampleRate = 44100
        val minBuf = AudioTrack.getMinBufferSize(sampleRate, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_16BIT)
        val audioTrack = AudioTrack.Builder()
            .setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_MEDIA)
                    .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
                    .build(),
            )
            .setAudioFormat(
                AudioFormat.Builder()
                    .setEncoding(AudioFormat.ENCODING_PCM_16BIT)
                    .setSampleRate(sampleRate)
                    .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO)
                    .build(),
            )
            .setBufferSizeInBytes(maxOf(minBuf, 3528 * 4))
            .setTransferMode(AudioTrack.MODE_STREAM)
            .build()
        audioTrack.setVolume(volume)
        audioTrack.play()
        track = audioTrack
    }

    fun feedPacket(packet: ByteArray) {
        val t = track ?: return
        val pcm = ImaAdpcm.decodeStereo(packet) ?: return
        t.write(pcm, 0, pcm.size, AudioTrack.WRITE_NON_BLOCKING)
    }

    fun setVolume(v: Float) {
        volume = v.coerceIn(0f, 1f)
        runCatching { track?.setVolume(volume) }
    }

    fun stop() {
        running.set(false)
        runCatching { record?.stop() }
        runCatching { captureThread?.join(300) }
        captureThread = null
        runCatching { record?.release() }
        record = null
        runCatching {
            track?.pause()
            track?.flush()
            track?.release()
        }
        track = null
    }
}
