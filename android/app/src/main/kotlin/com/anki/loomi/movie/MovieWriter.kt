package com.anki.loomi.movie

import android.media.MediaCodec
import android.media.MediaCodecInfo
import android.media.MediaExtractor
import android.media.MediaFormat
import android.media.MediaMuxer
import java.io.File
import java.nio.ByteBuffer
import kotlin.coroutines.CoroutineContext
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** 唯一的音轨入口是可选的自备音乐。视频读取器只向编码器交付像素。 */
internal suspend fun MovieInputs.render(draft: MovieDraft, file: File, progress: (Int) -> Unit): Unit {
    val job = currentCoroutineContext()
    val durationUs = draft.seconds * 1_000_000L
    val music = draft.music?.let { uri -> local(uri) { fd -> readMusic(fd, draft.seconds, job) } }
    val muxer = MediaMuxer(file.path, MediaMuxer.OutputFormat.MUXER_OUTPUT_MPEG_4)
    val movie = MovieTracks(muxer, music, durationUs, job)
    try {
        MovieFrames().use { frames ->
            MovieCodec(videoFormat(), job, movie::write).use { encoder ->
                for (span in draft.timeline()) {
                    job.ensureActive()
                    withFrames(span) { index, bitmap ->
                        if (bitmap != null) {
                            frames.draw(bitmap, span.clip.caption)
                            frames.yuv()
                        }
                        encoder.feed(span.timeUs(index)) { codec, slot -> frames.fill(codec, slot) }
                        progress((span.start + index + 1) * 99 / (draft.seconds * FPS))
                    }
                }
                encoder.feed(durationUs) { _, _ -> -1 }
                encoder.drain()
                movie.finish(draft.seconds * FPS)
            }
        }
    } finally { muxer.release() }
    job.ensureActive()
    verifyMovie(file, durationUs, music != null)
}

/** 选择兼容的 AVC 基线配置，不使用需要重排序的 B 帧。 */
private fun videoFormat(): MediaFormat =
    MediaFormat.createVideoFormat(MediaFormat.MIMETYPE_VIDEO_AVC, MOVIE_WIDTH, MOVIE_HEIGHT).apply {
        setInteger(MediaFormat.KEY_COLOR_FORMAT, MediaCodecInfo.CodecCapabilities.COLOR_FormatYUV420Flexible)
        setInteger(MediaFormat.KEY_PROFILE, MediaCodecInfo.CodecProfileLevel.AVCProfileBaseline)
        setInteger(MediaFormat.KEY_COLOR_STANDARD, MediaFormat.COLOR_STANDARD_BT601_NTSC)
        setInteger(MediaFormat.KEY_COLOR_RANGE, MediaFormat.COLOR_RANGE_LIMITED)
        setInteger(MediaFormat.KEY_BIT_RATE, 2_600_000)
        setInteger(MediaFormat.KEY_FRAME_RATE, FPS)
        setInteger(MediaFormat.KEY_I_FRAME_INTERVAL, 1)
    }

/** 不预设设备的色度排列；队列接管之前结束对图像的访问。 */
private fun MovieFrames.fill(codec: MediaCodec, slot: Int): Int {
    val image = checkNotNull(codec.getInputImage(slot))
    check(image.width == MOVIE_WIDTH && image.height == MOVIE_HEIGHT && image.planes.size == 3)
    image.planes.forEachIndexed { index, plane ->
        copyPlane(index, plane.buffer, plane.rowStride, plane.pixelStride)
    }
    return MOVIE_WIDTH * MOVIE_HEIGHT * 3 / 2
}

/** 仅在拿到编码器实际格式后开始封装，音视频按时间交错写入。 */
private class MovieTracks(
    private val muxer: MediaMuxer, private val song: MovieMusic?, private val end: Long,
    private val job: CoroutineContext,
) {
    private var video = -1
    private var audio = -1
    private var videoCount = 0
    private var audioCount = 0
    private val info = MediaCodec.BufferInfo()

    /** 用帧序号归一化厂商编码器的起始偏移。 */
    fun write(format: MediaFormat, data: ByteBuffer, sample: MediaCodec.BufferInfo): Unit {
        if (video < 0) {
            video = muxer.addTrack(format)
            if (song != null) audio = muxer.addTrack(song.format)
            muxer.start()
        }
        sample.presentationTimeUs = videoCount++ * 1_000_000L / FPS
        require(sample.presentationTimeUs < end)
        muxer.writeSampleData(video, data, sample)
        audioUntil(sample.presentationTimeUs + 1)
    }

    /** 自备音乐短于成片时循环，末包播放截止到精确片长。 */
    private fun audioUntil(limit: Long): Unit {
        val music = song ?: return
        audioCount = music.emit(audioCount, limit) { time, packet ->
            job.ensureActive()
            info.set(0, packet.remaining(), time, MediaCodec.BUFFER_FLAG_KEY_FRAME)
            muxer.writeSampleData(audio, packet, info)
        }
    }

    /** MP4 使用空 EOS 样本明确指定最后一帧时长。 */
    fun finish(expected: Int): Unit {
        check(videoCount == expected)
        audioUntil(end)
        info.set(0, 0, end, MediaCodec.BUFFER_FLAG_END_OF_STREAM)
        val empty = ByteBuffer.allocateDirect(1)
        muxer.writeSampleData(video, empty, info)
        if (audio >= 0) muxer.writeSampleData(audio, empty, info)
        muxer.stop()
    }
}

/** 拒绝空壳、意外音轨及提前终止的封装文件。 */
private fun verifyMovie(file: File, end: Long, music: Boolean): Unit {
    val reader = MediaExtractor()
    try {
        reader.setDataSource(file.path)
        val expected = mutableSetOf(MediaFormat.MIMETYPE_VIDEO_AVC)
        if (music) expected.add(MediaFormat.MIMETYPE_AUDIO_AAC)
        for (track in 0 until reader.trackCount) {
            val type = reader.getTrackFormat(track)
            check(expected.remove(type.getString(MediaFormat.KEY_MIME)))
            check(type.getLong(MediaFormat.KEY_DURATION) in end - 100_000..end + 100_000)
        }
        check(expected.isEmpty())
    } finally { reader.release() }
}
