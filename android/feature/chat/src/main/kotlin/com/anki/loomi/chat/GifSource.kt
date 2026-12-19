package com.anki.loomi.chat

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.CancellationSignal
import android.os.ParcelFileDescriptor
import androidx.core.graphics.createBitmap
import com.anki.loomi.sync.decodeGifPhoto
import java.io.FileDescriptor
import java.io.IOException
import java.util.concurrent.atomic.AtomicReference
import kotlin.coroutines.resume
import kotlin.coroutines.resumeWithException
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.suspendCancellableCoroutine

/** 只在编辑页持有的成品。视频时长为零表示图片或图片序列。 */
internal class GifPreview(val bytes: ByteArray, val durationMs: Int, val frames: Int)

/** 在注入的 IO 调度器逐帧读取选择器的临时授权；不复制原件，也不取得长期权限。 */
internal suspend fun renderGif(context: Context, uris: List<Uri>, edit: GifEdit): GifPreview =
    suspendCancellableCoroutine { pending ->
        val signal = CancellationSignal()
        val active = AtomicReference<ParcelFileDescriptor>()
        pending.invokeOnCancellation {
            signal.cancel()
            try { active.get()?.close() } catch (_: IOException) { /* 文件已关闭。 */ }
        }
        val resolver = context.contentResolver
        fun <T> read(uri: Uri, action: (FileDescriptor) -> T): T {
            pending.context.ensureActive()
            val file = resolver.openFileDescriptor(uri, "r", signal) ?: throw IOException()
            return file.use {
                active.set(it)
                pending.context.ensureActive()
                require(it.statSize in 1..67_108_864L)
                try { action(it.fileDescriptor) } finally { active.set(null) }
            }
        }
        try {
            require(uris.size in 1..9 && uris.all {
                it.scheme == "content" && it.authority != "${context.packageName}.fileprovider"
            })
            val video = uris.size == 1 && resolver.getType(uris.first())?.startsWith("video/") == true
            val preview = if (video) {
                read(uris.single()) { fd ->
                    val retriever = MediaMetadataRetriever()
                    try {
                        retriever.setDataSource(fd)
                        retriever.extract(edit) { pending.context.ensureActive() }
                    } finally { retriever.release() }
                }
            } else {
                val bytes = edit.encode(uris.size, null) { index ->
                    read(uris[index]) { fd -> decodeGifPhoto(fd) }
                }
                GifPreview(bytes, 0, uris.size)
            }
            pending.context.ensureActive()
            pending.resume(preview)
        } catch (failure: Exception) {
            pending.resumeWithException(failure)
        }
    }

/** API 26 无缩放抽帧接口，只允许至 1080p。较新系统先限制源像素，再请求有界帧。 */
private fun MediaMetadataRetriever.extract(edit: GifEdit, checkActive: () -> Unit): GifPreview {
    val duration = requireNotNull(extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toIntOrNull())
    val width = requireNotNull(extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull())
    val height = requireNotNull(extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull())
    val limit = if (Build.VERSION.SDK_INT >= 27) 4096L * 2160 else 1920L * 1080
    require(width in 1..4096 && height in 1..4096 && width.toLong() * height <= limit && duration > 0)
    val length = minOf(duration - edit.startMs, edit.lengthMs)
    val times = edit.copy(lengthMs = length).videoTimes(duration)
    val bytes = edit.encode(times.size, length.coerceAtLeast(20)) { index ->
        checkActive()
        val us = times[index] * 1000L
        val frame = if (Build.VERSION.SDK_INT >= 27) {
            getScaledFrameAtTime(us, MediaMetadataRetriever.OPTION_CLOSEST, 960, 960)
        } else getFrameAtTime(us, MediaMetadataRetriever.OPTION_CLOSEST)
        frame ?: throw IOException()
    }
    return GifPreview(bytes, duration, times.size)
}

/** 复用一张输出画布和一个像素数组。透明区域铺白，原图逐帧立即释放。 */
private fun GifEdit.encode(count: Int, durationMs: Int?, source: (Int) -> Bitmap): ByteArray {
    val encoder = GifEncoder(edge, edge)
    val pixels = IntArray(edge * edge)
    val target = Rect(0, 0, edge, edge)
    val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    val output = createBitmap(edge, edge)
    try {
        val canvas = Canvas(output)
        val frame: (Int) -> IntArray = { index ->
            val input = source(index)
            try {
                val area = crop(input.width, input.height)
                canvas.drawColor(Color.WHITE)
                canvas.drawBitmap(input, Rect(area.left, area.top, area.right, area.bottom), target, paint)
                output.getPixels(pixels, 0, edge, 0, 0, edge, edge)
                pixels
            } finally { input.recycle() }
        }
        return if (durationMs == null) encoder.encode(count, interval, frame)
            else encoder.encodeTimed(count, durationMs, frame)
    } finally { output.recycle() }
}
