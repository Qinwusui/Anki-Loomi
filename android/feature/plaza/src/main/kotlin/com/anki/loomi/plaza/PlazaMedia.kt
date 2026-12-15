package com.anki.loomi.plaza

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import com.anki.loomi.designsystem.isAnimatedImageFile
import java.io.File

/**
 * 将相册/相机图片按最长边 <= 2048px 智能压缩并修正 EXIF 方向，避免原图过大导致上传超时；
 * GIF 动图或本身小于 400KB 的图片尽量保留原格式。
 */
internal fun prepareImageForUpload(context: Context, uri: Uri): File {
    val mime = context.contentResolver.getType(uri).orEmpty().lowercase()
    val raw = File.createTempFile("plaza_raw", ".bin", context.cacheDir)
    context.contentResolver.openInputStream(uri)!!.use { input ->
        raw.outputStream().use { out -> input.copyTo(out) }
    }
    if (mime == "image/gif" || isAnimatedImageFile(raw) || (raw.length() in 1..409_600L && mime != "image/heic" && mime != "image/heif")) {
        return raw
    }
    return try {
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeFile(raw.absolutePath, bounds)
        val w = bounds.outWidth
        val h = bounds.outHeight
        if (w <= 0 || h <= 0) return raw

        var sample = 1
        while (w / sample > 2048 || h / sample > 2048) sample *= 2
        val opts = BitmapFactory.Options().apply { inSampleSize = sample }
        val decoded = BitmapFactory.decodeFile(raw.absolutePath, opts) ?: return raw

        val orientation = runCatching {
            ExifInterface(raw.absolutePath).getAttributeInt(
                ExifInterface.TAG_ORIENTATION,
                ExifInterface.ORIENTATION_NORMAL,
            )
        }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)

        val matrix = Matrix().apply {
            when (orientation) {
                ExifInterface.ORIENTATION_ROTATE_90 -> postRotate(90f)
                ExifInterface.ORIENTATION_ROTATE_180 -> postRotate(180f)
                ExifInterface.ORIENTATION_ROTATE_270 -> postRotate(270f)
                ExifInterface.ORIENTATION_FLIP_HORIZONTAL -> postScale(-1f, 1f)
                ExifInterface.ORIENTATION_FLIP_VERTICAL -> postScale(1f, -1f)
            }
            val maxDim = maxOf(decoded.width, decoded.height)
            if (maxDim > 2048) {
                val scale = 2048f / maxDim.toFloat()
                postScale(scale, scale)
            }
        }
        val finalBitmap = if (matrix.isIdentity) decoded else {
            Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, matrix, true).also {
                if (it !== decoded) decoded.recycle()
            }
        }
        val out = File.createTempFile("plaza_opt", ".jpg", context.cacheDir)
        out.outputStream().use { fos ->
            finalBitmap.compress(Bitmap.CompressFormat.JPEG, 86, fos)
        }
        finalBitmap.recycle()
        raw.delete()
        out
    } catch (_: Throwable) {
        raw
    }
}
