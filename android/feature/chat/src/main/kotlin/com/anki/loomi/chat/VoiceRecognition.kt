package com.anki.loomi.chat

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaExtractor
import android.media.MediaFormat
import com.anki.loomi.model.codec
import java.io.File
import java.io.IOException
import java.io.FileDescriptor
import java.nio.ByteBuffer
import java.nio.ByteOrder
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable
import org.vosk.LibVosk
import org.vosk.Model
import org.vosk.Recognizer

/** 只取识别结束的段落，不能用最后一个片段覆盖之前的语句。 */
internal class SpeechSegments {
    @Serializable private class Segment(val text: String)
    private val content = StringBuilder()

    /** 解析 Vosk 默认 JSON，跳过静音片段。 */
    fun add(json: String): Unit {
        val text = codec.decodeFromString<Segment>(json).text.trim()
        if (text.isBlank()) return
        if (content.isNotEmpty()) content.appendLine()
        content.append(text)
    }

    /** 没有有效片段时允许重试。 */
    fun result(): VoiceText = if (content.isEmpty()) VoiceText.Empty else VoiceText.Found(content.toString())
}

/** PCM16 保留单声道，双声道先以 Int 相加避免短整型溢出。返回单声道样本数。 */
internal fun mixPcm(buffer: ByteBuffer, offset: Int, size: Int, channels: Int, samples: ShortArray): Int {
    require(channels in 1..2 && size >= 0 && size % (channels * 2) == 0)
    require(offset >= 0 && offset <= buffer.limit() - size)
    val frames = size / (channels * 2)
    require(frames <= samples.size)
    buffer.order(ByteOrder.LITTLE_ENDIAN).position(offset)
    if (channels == 1) buffer.asShortBuffer().get(samples, 0, frames)
    else for (i in 0 until frames) samples[i] = ((buffer.short + buffer.short) / 2).toShort()
    return frames
}

/** 避免快速切换原件时同时驻留两份原生模型。 */
private val recognition = Mutex()

/** 仅处理本机录制的 MP4/AAC 格式，解码器和原生识别对象按次释放。 */
internal suspend fun transcribeSpeech(fd: FileDescriptor, directory: File): VoiceText = recognition.withLock {
    val extractor = MediaExtractor()
    try {
        extractor.setDataSource(fd)
        val track = (0 until extractor.trackCount).firstOrNull {
            extractor.getTrackFormat(it).getString(MediaFormat.KEY_MIME) == MediaFormat.MIMETYPE_AUDIO_AAC
        } ?: return@withLock VoiceText.Decode
        extractor.selectTrack(track)
        val format = extractor.getTrackFormat(track)
        val decoder = MediaCodec.createDecoderByType(MediaFormat.MIMETYPE_AUDIO_AAC)
        try {
            decoder.configure(format, null, null, 0)
            decoder.start()
            recognize(decoder, extractor, directory)
        } finally {
            decoder.release()
        }
    } catch (cancelled: CancellationException) {
        throw cancelled
    } catch (_: Exception) {
        VoiceText.Decode
    } finally {
        extractor.release()
    }
}

/** 在 IO 线程加载本机模型，原生调用不可抢占，调用前后均检查宿主取消。 */
private suspend fun recognize(decoder: MediaCodec, extractor: MediaExtractor, directory: File): VoiceText {
    val context = currentCoroutineContext()
    context.ensureActive()
    LibVosk.vosk_set_log_level(-2)
    val model = try { Model(directory.absolutePath) } catch (_: IOException) { return VoiceText.Engine }
    return model.use {
        context.ensureActive()
        val text = SpeechSegments()
        var recognizer: Recognizer? = null
        var rate = 0
        try {
            decodeAudio(decoder, extractor) { samples, count, sampleRate ->
                if (recognizer == null) {
                    // 录制目标为 44100 Hz。小模型允许上、下采样，实际频率以解码输出为准。
                    rate = sampleRate
                    recognizer = Recognizer(model, rate.toFloat())
                }
                require(sampleRate == rate)
                val active = requireNotNull(recognizer)
                if (active.acceptWaveForm(samples, count)) text.add(active.result)
            }
            context.ensureActive()
            val active = recognizer ?: return VoiceText.Decode
            text.add(active.finalResult)
            text.result()
        } catch (_: IOException) {
            VoiceText.Engine
        } finally {
            recognizer?.close()
        }
    }
}

/** 逐帧抽取、解码、混音。输入结束后仍需排空解码器，空转超时防止坏文件持续占用。 */
private suspend fun decodeAudio(
    decoder: MediaCodec, extractor: MediaExtractor, accept: (ShortArray, Int, Int) -> Unit,
): Unit {
    val context = currentCoroutineContext()
    val info = MediaCodec.BufferInfo()
    val samples = ShortArray(32_768)
    var ended = false
    var idle = 0
    while (true) {
        context.ensureActive()
        check(idle++ < 500)
        if (!ended) {
            val input = decoder.dequeueInputBuffer(5_000)
            if (input >= 0) {
                val buffer = requireNotNull(decoder.getInputBuffer(input))
                val size = extractor.readSampleData(buffer, 0)
                if (size < 0) {
                    decoder.queueInputBuffer(input, 0, 0, 0, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
                    ended = true
                } else {
                    decoder.queueInputBuffer(input, 0, size, extractor.sampleTime, 0)
                    extractor.advance()
                }
                idle = 0
            }
        }
        val output = decoder.dequeueOutputBuffer(info, 10_000)
        if (output < 0) continue
        try {
            if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0) {
                val format = decoder.getOutputFormat(output)
                if (format.containsKey(MediaFormat.KEY_PCM_ENCODING)) {
                    require(format.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_16BIT)
                }
                val channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
                val rate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
                require(rate in 8_000..96_000)
                val buffer = requireNotNull(decoder.getOutputBuffer(output))
                val count = mixPcm(buffer, info.offset, info.size, channels, samples)
                context.ensureActive()
                accept(samples, count, rate)
                idle = 0
            }
            if (info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0) return
        } finally {
            decoder.releaseOutputBuffer(output, false)
        }
    }
}
