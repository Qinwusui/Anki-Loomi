package com.anki.loomi.movie

import android.media.AudioFormat
import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import java.io.Closeable
import java.io.FileDescriptor
import java.nio.ByteBuffer
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.ensureActive

/** 使用短轮询，同时排空输出与喂入数据，避免编解码器背压卡死。所有缓冲仅在回调内有效。 */
internal class MovieCodec(
    format: MediaFormat, private val context: CoroutineContext,
    private val output: (MediaFormat, ByteBuffer, MediaCodec.BufferInfo) -> Unit,
    encode: Boolean = true,
) : Closeable {
    private val mime = requireNotNull(format.getString(MediaFormat.KEY_MIME))
    private val codec = if (encode) MediaCodec.createEncoderByType(mime) else MediaCodec.createDecoderByType(mime)
    private val info = MediaCodec.BufferInfo()
    private var ended = false
    init {
        try {
            codec.configure(format, null, null, if (encode) MediaCodec.CONFIGURE_FLAG_ENCODE else 0)
            codec.start()
        } catch (e: Exception) {
            codec.release()
            throw e
        }
    }

    /** 每次最多等待约 10 毫秒，连续五秒无进度退出。 */
    private fun receive(timeout: Long): Boolean {
        context.ensureActive()
        val index = codec.dequeueOutputBuffer(info, timeout)
        if (index < 0) return false
        try {
            if (info.size > 0 && info.flags and MediaCodec.BUFFER_FLAG_CODEC_CONFIG == 0)
                output(codec.getOutputFormat(index), requireNotNull(codec.getOutputBuffer(index)), info)
            ended = info.flags and MediaCodec.BUFFER_FLAG_END_OF_STREAM != 0
        } finally { codec.releaseOutputBuffer(index, false) }
        return true
    }

    /** 输入回调的返回值为字节数，负数表示输入结束。 */
    fun feed(us: Long, fill: (MediaCodec, Int) -> Int): Boolean {
        var idle = 0
        while (true) {
            while (receive(0)) idle = 0
            check(!ended && idle++ < 500)
            val index = codec.dequeueInputBuffer(10_000)
            if (index < 0) continue
            val size = fill(codec, index)
            val flags = if (size < 0) MediaCodec.BUFFER_FLAG_END_OF_STREAM else 0
            codec.queueInputBuffer(index, 0, size.coerceAtLeast(0), us, flags)
            return size >= 0
        }
    }

    /** 取出最后几个有延迟的输出帧。 */
    fun drain(): Unit {
        var idle = 0
        while (!ended) {
            check(idle++ < 500)
            if (receive(10_000)) idle = 0
        }
    }

    override fun close(): Unit = codec.release()
}

/** 仅缓存自备音乐经 AAC-LC 压缩后的短帧，短歌循环复用，绝不读源视频音轨。 */
internal class MovieMusic(val rate: Int) {
    lateinit var format: MediaFormat
    val packets = mutableListOf<ByteBuffer>()
    private var bytes = 0

    /** AAC-LC 每帧 1024 个样本，统一从零起步，忽略外部时间戳偏移。 */
    private fun timeUs(index: Int): Long = index * 1024_000_000L / rate

    /** 从上次写入位置继续，到当前视频时刻前截止。复制视图，保留下一轮的原始位置。 */
    fun emit(from: Int, limitUs: Long, write: (Long, ByteBuffer) -> Unit): Int {
        var index = from
        while (timeUs(index) < limitUs) {
            write(timeUs(index), packets[index % packets.size].duplicate())
            index++
        }
        return index
    }

    /** 排除配置包后复制数据，给压缩结果设置独立的内存上界。 */
    fun accept(type: MediaFormat, data: ByteBuffer, info: MediaCodec.BufferInfo): Unit {
        if (packets.isEmpty()) format = type
        require(info.size in 1..(3_000_000 - bytes))
        bytes += info.size
        packets.add(ByteBuffer.wrap(ByteArray(info.size).also { data.get(it) }))
    }
}

/** 只有系统音频选择器的独立输入可以到达这里。拒绝带视频的容器，避免误把原视频当音乐。 */
internal fun readMusic(fd: FileDescriptor, seconds: Int, context: CoroutineContext): MovieMusic {
    val source = MediaExtractor()
    try {
        source.setDataSource(fd)
        val tracks = (0 until source.trackCount).map { source.getTrackFormat(it) }
        val format = tracks.single()
        require(format.getString(MediaFormat.KEY_MIME)?.startsWith("audio/") == true)
        source.selectTrack(0)
        val rate = format.getInteger(MediaFormat.KEY_SAMPLE_RATE)
        val channels = format.getInteger(MediaFormat.KEY_CHANNEL_COUNT)
        require(rate in 8000..48000 && channels in 1..2)
        val song = MovieMusic(rate)
        val aac = MediaFormat.createAudioFormat(MediaFormat.MIMETYPE_AUDIO_AAC, rate, channels).apply {
            setInteger(MediaFormat.KEY_AAC_PROFILE, MediaCodecInfo.CodecProfileLevel.AACObjectLC)
            setInteger(MediaFormat.KEY_BIT_RATE, minOf(128_000, rate * channels * 3))
        }
        MovieCodec(aac, context, song::accept).use { encoder ->
            val frameSize = 2 * channels
            val limit = rate * seconds
            var frames = 0
            fun pcm(type: MediaFormat, buffer: ByteBuffer, info: MediaCodec.BufferInfo) {
                require(type.getInteger(MediaFormat.KEY_CHANNEL_COUNT) == channels &&
                    type.getInteger(MediaFormat.KEY_SAMPLE_RATE) == rate && info.size % frameSize == 0)
                if (type.containsKey(MediaFormat.KEY_PCM_ENCODING))
                    require(type.getInteger(MediaFormat.KEY_PCM_ENCODING) == AudioFormat.ENCODING_PCM_16BIT)
                while (buffer.hasRemaining() && frames < limit) {
                    encoder.feed(frames * 1_000_000L / rate) { codec, index ->
                        val input = requireNotNull(codec.getInputBuffer(index))
                        val count = minOf(input.remaining() / frameSize, buffer.remaining() / frameSize, limit - frames)
                        require(count > 0)
                        val end = buffer.limit()
                        buffer.limit(buffer.position() + count * frameSize)
                        input.put(buffer)
                        buffer.limit(end)
                        frames += count
                        count * frameSize
                    }
                }
            }
            MovieCodec(format, context, ::pcm, encode = false).use { decoder ->
                var more = true
                while (more) {
                    more = decoder.feed(source.sampleTime.coerceAtLeast(0)) { codec, index ->
                        if (frames >= limit) -1 else source.readSampleData(requireNotNull(codec.getInputBuffer(index)), 0)
                    }
                    if (more) source.advance()
                }
                decoder.drain()
            }
            require(frames > 0)
            encoder.feed(frames * 1_000_000L / rate) { _, _ -> -1 }
            encoder.drain()
        }
        require(song.packets.isNotEmpty())
        return song
    } finally { source.release() }
}
