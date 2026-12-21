package com.anki.loomi.sync

import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import androidx.exifinterface.media.ExifInterface as PhotoExif
import com.anki.loomi.model.MediaPick
import com.anki.loomi.model.PreparedMedia
import com.anki.loomi.model.safeAttachmentName
import java.io.File
import java.io.FileDescriptor
import java.io.InputStream
import java.io.RandomAccessFile
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

private const val PHOTO_EDGE = 2048
private const val THUMB_LIMIT = 512 * 1024L

/** PNG 动画标志必须在首个 IDAT 之前。只跳过块体，块数异常时保守地保留原件。 */
private fun RandomAccessFile.animatedPng(): Boolean {
    seek(8)
    repeat(512) {
        val bytes = readInt().toLong() and 0xffffffffL
        when (readInt()) {
            0x6163544C -> return true // acTL
            0x49444154 -> return false // IDAT
        }
        val next = filePointer + bytes + 4
        if (next > length()) return true
        seek(next)
    }
    return true
}

/** 保留原图、GIF、动态 WebP、APNG 和图像序列；HEIC/HEIF 即使很小也遵循旧版转码策略。 */
internal fun shouldCompress(file: File, mime: String, original: Boolean): Boolean {
    if (original || mime == "image/gif" || mime == "image/apng" || mime.endsWith("-sequence")) return false
    if (file.length() <= 409_600 && mime != "image/heic" && mime != "image/heif") return false
    return previewOrNull {
        RandomAccessFile(file, "r").use { input ->
            val header = ByteArray(32)
            input.readFully(header)
            val tag = String(header, Charsets.ISO_8859_1)
            when {
                tag.startsWith("GIF8") -> false
                tag.startsWith("\u0089PNG") -> !input.animatedPng()
                tag.startsWith("RIFF") && tag.startsWith("WEBPVP8X", 8) -> header[20].toInt() and 2 == 0
                tag.startsWith("ftyp", 4) -> tag.substring(8, 12) !in setOf("avis", "msf1", "hevc", "hevx")
                else -> true
            }
        }
    } ?: false
}

/** 先检查源图像素和长边，计算二次幂采样，避免在堆中创建原尺寸位图。 */
internal fun imageSample(width: Int, height: Int, edge: Int): Int? {
    if (width !in 1..65535 || height !in 1..65535 || width.toLong() * height > 160_000_000 || edge <= 0) return null
    var sample = 1
    while (maxOf(width, height) > edge.toLong() * sample) sample *= 2
    return sample
}

/** 两次独立开流，支持原件及 Office、音频中的有界封面。 */
internal fun decodeSampled(edge: Int, open: () -> InputStream): Bitmap? {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    open().use { BitmapFactory.decodeStream(it, null, bounds) }
    val sample = imageSample(bounds.outWidth, bounds.outHeight, edge) ?: return null
    val options = BitmapFactory.Options().apply { inSampleSize = sample }
    return open().use { BitmapFactory.decodeStream(it, null, options) }
}

/** JPEG 转码会去除 EXIF，在此之前应用其方向及镜像信息。 */
internal fun orient(source: File, decoded: Bitmap): Bitmap {
    val orientation = previewOrNull {
        ExifInterface(source.absolutePath).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
    }
    return orient(orientation, decoded)
}

/** GIF 输入复用图片发送的采样上限和 EXIF 矫正。仅读取同一个可定位的只读描述符。 */
fun decodeGifPhoto(fd: FileDescriptor): Bitmap {
    val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
    BitmapFactory.decodeFileDescriptor(fd, null, bounds)
    val sample = requireNotNull(imageSample(bounds.outWidth, bounds.outHeight, 960))
    val options = BitmapFactory.Options().apply { inSampleSize = sample }
    val raw = requireNotNull(BitmapFactory.decodeFileDescriptor(fd, null, options))
    var result: Bitmap? = null
    try {
        require(raw.width in 1..1024 && raw.height in 1..1024)
        // EXIF 阅读器可能改变共享文件偏移，安排在最后一次像素解码之后。
        val orientation = previewOrNull {
            PhotoExif(fd).getAttributeInt(PhotoExif.TAG_ORIENTATION, PhotoExif.ORIENTATION_NORMAL)
        }
        result = orient(orientation, raw)
        return result
    } finally { if (result !== raw) raw.recycle() }
}

/** 输入仍归调用方所有；无需旋转时直接复用同一位图。 */
private fun orient(orientation: Int?, decoded: Bitmap): Bitmap {
    val transform = Matrix()
    when (orientation) {
        ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> transform.setScale(-1f, 1f)
        ExifInterface.ORIENTATION_FLIP_VERTICAL -> transform.setScale(1f, -1f)
        ExifInterface.ORIENTATION_ROTATE_180 -> transform.setRotate(180f)
        ExifInterface.ORIENTATION_ROTATE_90 -> transform.setRotate(90f)
        ExifInterface.ORIENTATION_ROTATE_270 -> transform.setRotate(-90f)
        ExifInterface.ORIENTATION_TRANSPOSE -> {
            transform.setRotate(90f)
            transform.postScale(-1f, 1f)
        }
        ExifInterface.ORIENTATION_TRANSVERSE -> {
            transform.setRotate(-90f)
            transform.postScale(-1f, 1f)
        }
    }
    if (transform.isIdentity) return decoded
    return Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, transform, true)
}

/** 保持比例并避免极窄的图像缩为零像素。 */
internal fun scaledSize(width: Int, height: Int): Pair<Int, Int> {
    val edge = maxOf(width, height, PREVIEW_EDGE)
    val scale = PREVIEW_EDGE.toLong()
    return maxOf(1, (width * scale / edge).toInt()) to maxOf(1, (height * scale / edge).toInt())
}

/** 仅在编码和大小检查都通过后发布文件。 */
private fun saveJpeg(bitmap: Bitmap, file: File, quality: Int, limit: Long): Boolean {
    val partial = File(file.parentFile, file.name + ".part")
    return try {
        val encoded = partial.outputStream().use { bitmap.compress(Bitmap.CompressFormat.JPEG, quality, it) }
        encoded && partial.length() in 1..limit && partial.renameTo(file)
    } finally {
        partial.delete()
    }
}

/** 接收位图所有权，缩放并写入 JPEG，失败时也释放位图。 */
internal fun writeThumbnail(bitmap: Bitmap?, thumb: File): Unit {
    if (bitmap == null) return
    try {
        previewOrNull {
            val (width, height) = scaledSize(bitmap.width, bitmap.height)
            val preview = Bitmap.createScaledBitmap(bitmap, width, height, true)
            try {
                saveJpeg(preview, thumb, 80, THUMB_LIMIT)
            } finally {
                if (preview !== bitmap) preview.recycle()
            }
        }
    } finally {
        bitmap.recycle()
    }
}

/** 预览和重编码共用同一份已校正的位图。无法解码或转换的原件仍可上传。 */
internal suspend fun prepareImage(pick: MediaPick, source: File, thumb: File): PreparedMedia {
    val original = PreparedMedia(source.absolutePath, "", pick.name, pick.mime, pick.kind, source.length())
    val compress = shouldCompress(source, pick.mime, pick.original)
    val edge = if (compress) PHOTO_EDGE else PREVIEW_EDGE
    val raw = previewOrNull { decodeSampled(edge) { source.inputStream() } } ?: return original
    val bitmap = try {
        orient(source, raw)
    } catch (failure: RuntimeException) {
        raw.recycle()
        throw failure
    }
    if (bitmap !== raw) raw.recycle()
    try {
        currentCoroutineContext().ensureActive()
        if (!compress) return original
        val file = File(source.parentFile, "upload.jpg")
        if (previewOrNull { saveJpeg(bitmap, file, 86, MAX_ATTACHMENT_BYTES) } != true) return original
        val name = safeAttachmentName(pick.name.substringBeforeLast('.') + ".jpg")
        return original.copy(path = file.absolutePath, name = name, mime = "image/jpeg", sizeBytes = file.length())
    } finally {
        writeThumbnail(bitmap, thumb)
    }
}
