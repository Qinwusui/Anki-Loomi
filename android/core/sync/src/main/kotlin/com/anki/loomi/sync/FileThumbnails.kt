package com.anki.loomi.sync

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.pdf.PdfRenderer
import android.media.MediaMetadataRetriever
import android.net.Uri
import android.os.Build
import android.os.ParcelFileDescriptor
import com.anki.loomi.model.MediaPick
import com.anki.loomi.model.PreparedMedia
import java.io.ByteArrayOutputStream
import java.io.File
import java.io.InputStream
import java.util.zip.ZipInputStream
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

/** 在约一秒处取视频关键帧。旧系统没有缩放取帧接口，跳过分辨率未知或过大的原帧。 */
private fun MediaMetadataRetriever.videoCover(durationMs: Long): Bitmap? {
    val timeUs = minOf(1_000L, durationMs / 2) * 1_000
    val option = MediaMetadataRetriever.OPTION_CLOSEST_SYNC
    if (Build.VERSION.SDK_INT >= 27) return getScaledFrameAtTime(timeUs, option, PREVIEW_EDGE, PREVIEW_EDGE)
    val width = extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_WIDTH)?.toIntOrNull() ?: return null
    val height = extractMetadata(MediaMetadataRetriever.METADATA_KEY_VIDEO_HEIGHT)?.toIntOrNull() ?: return null
    return if (imageSample(width, height, 2048) == 1) getFrameAtTime(timeUs, option) else null
}

/** 原生检索器会一次性返回整张封面，只对大小受控的音频尝试提取。 */
private fun MediaMetadataRetriever.audioCover(source: File): Bitmap? {
    if (source.length() > 8 * 1024 * 1024) return null
    val artwork = embeddedPicture ?: return null
    return decodeSampled(PREVIEW_EDGE) { artwork.inputStream() }
}

/** 在白底上按比例渲染 PDF 首页。加密或无法解析的文档保留文件占位。 */
private fun pdfCover(source: File): Bitmap? {
    ParcelFileDescriptor.open(source, ParcelFileDescriptor.MODE_READ_ONLY).use { fd ->
        PdfRenderer(fd).use { renderer ->
            if (renderer.pageCount == 0) return null
            renderer.openPage(0).use { page ->
                val (width, height) = scaledSize(page.width, page.height)
                val bitmap = Bitmap.createBitmap(width, height, Bitmap.Config.ARGB_8888)
                try {
                    bitmap.eraseColor(Color.WHITE)
                    page.render(bitmap, null, null, PdfRenderer.Page.RENDER_MODE_FOR_DISPLAY)
                    return bitmap
                } catch (failure: RuntimeException) {
                    bitmap.recycle()
                    throw failure
                }
            }
        }
    }
}

/** 在固定的解压预算内查找 OOXML / ODF 封面，不提取路径、不无限跳过大条目。 */
internal fun officeArtwork(input: InputStream): ByteArray? {
    val covers = setOf("docprops/thumbnail.jpeg", "docprops/thumbnail.jpg", "docprops/thumbnail.png", "thumbnails/thumbnail.png")
    ZipInputStream(input).use { zip ->
        val buffer = ByteArray(8192)
        var remaining = 2 * 1024 * 1024
        repeat(128) {
            val entry = zip.nextEntry ?: return null
            val output = if (entry.name.lowercase() in covers) ByteArrayOutputStream() else null
            while (remaining > 0) {
                val count = zip.read(buffer, 0, minOf(remaining, buffer.size))
                if (count <= 0) break
                remaining -= count
                if (output != null) {
                    if (output.size() + count > 512 * 1024) return null
                    output.write(buffer, 0, count)
                }
            }
            if (remaining <= 0) return null
            if (output != null) return output.toByteArray()
        }
    }
    return null
}

/** 只取短 UTF-8 片段，不解释脚本、标记或链接。 */
internal fun textExcerpt(input: InputStream): String? {
    val chars = CharArray(1024)
    val count = input.reader(Charsets.UTF_8).read(chars)
    if (count <= 0) return null
    val text = String(chars, 0, count).removePrefix("\uFEFF")
    if (text.any { it == '\uFFFD' || (it.isISOControl() && it !in "\r\n\t") }) return null
    return text.replace("\t", "    ").trim().ifBlank { null }
}

/** 按实际字宽折行生成文本首页预览。 */
private fun textCover(source: File): Bitmap? {
    val text = source.inputStream().use(::textExcerpt) ?: return null
    val bitmap = Bitmap.createBitmap(300, PREVIEW_EDGE, Bitmap.Config.ARGB_8888)
    val canvas = Canvas(bitmap)
    canvas.drawColor(Color.WHITE)
    val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        color = Color.BLACK
        textSize = 17f
    }
    var y = 30f
    for (line in text.lineSequence()) {
        var start = 0
        do {
            if (y > bitmap.height - 12) return bitmap
            val count = paint.breakText(line, start, line.length, true, 270f, null)
            if (count > 0) canvas.drawText(line, start, start + count, 15f, y, paint)
            y += 23f
            start += maxOf(1, count)
        } while (start < line.length)
    }
    return bitmap
}

/** 系统提供方无预览时，按已选文件类型尝试本地只读预览。 */
private fun documentCover(source: File, pick: MediaPick): Bitmap? {
    val ext = pick.name.substringAfterLast('.', "").lowercase()
    return when {
        pick.mime == "application/pdf" || ext == "pdf" -> pdfCover(source)
        ext in setOf("docx", "xlsx", "pptx", "odt", "ods", "odp", "docm", "xlsm", "pptm") -> {
            val data = officeArtwork(source.inputStream().buffered()) ?: return null
            decodeSampled(PREVIEW_EDGE) { data.inputStream() }
        }
        pick.mime.startsWith("text/") || ext in setOf("txt", "md", "csv", "json", "xml", "log") -> textCover(source)
        else -> null
    }
}

/** 视频生成真实封面并提取时长。普通文件先请求系统预览，失败时尝试本地解析。 */
internal suspend fun prepareDocument(context: Context, uri: Uri, pick: MediaPick, source: File, thumb: File): PreparedMedia {
    val video = pick.kind == "video"
    if (!video) writeThumbnail(loadPickerThumbnail(context, uri), thumb)
    currentCoroutineContext().ensureActive()
    var duration = 0L
    if (video || pick.mime.startsWith("audio/")) {
        previewOrNull {
            val media = MediaMetadataRetriever()
            try {
                media.setDataSource(source.absolutePath)
                duration = media.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)
                    ?.toLongOrNull()?.coerceAtLeast(0) ?: 0L
                if (!thumb.exists()) {
                    writeThumbnail(if (video) media.videoCover(duration) else media.audioCover(source), thumb)
                }
            } finally {
                media.release()
            }
        }
    } else if (!thumb.exists()) {
        writeThumbnail(previewOrNull { documentCover(source, pick) }, thumb)
    }
    return PreparedMedia(source.absolutePath, "", pick.name, pick.mime, pick.kind, source.length(), duration)
}
