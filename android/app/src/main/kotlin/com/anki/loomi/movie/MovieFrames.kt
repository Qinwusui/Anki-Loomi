package com.anki.loomi.movie

import android.graphics.Bitmap
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Rect
import android.text.Layout
import android.text.StaticLayout
import android.text.TextPaint
import androidx.core.graphics.createBitmap
import java.io.Closeable
import java.nio.ByteBuffer
import kotlin.math.roundToInt

internal const val MOVIE_WIDTH = 576
internal const val MOVIE_HEIGHT = 1024

/** 单画布逐帧复用，输入图像已应用 EXIF 或视频方向。字幕直接写入像素。 */
internal class MovieFrames : Closeable {
    private val bitmap = createBitmap(MOVIE_WIDTH, MOVIE_HEIGHT)
    private val canvas = Canvas(bitmap)
    private val paint = Paint(Paint.FILTER_BITMAP_FLAG)
    private val text = TextPaint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 32f
        color = Color.WHITE
    }
    private val strip = Paint().apply { color = 0xb0000000.toInt() }
    private var last = ""
    private var layout: StaticLayout? = null
    private val pixels = IntArray(MOVIE_WIDTH * MOVIE_HEIGHT)
    private val planes = arrayOf(ByteArray(pixels.size), ByteArray(pixels.size / 4), ByteArray(pixels.size / 4))

    /** 等比完整显示，不拉伸横图，预览使用与成片完全相同的画面。 */
    fun draw(input: Bitmap, caption: String): Bitmap {
        val scale = minOf(MOVIE_WIDTH.toFloat() / input.width, MOVIE_HEIGHT.toFloat() / input.height)
        val width = (input.width * scale).roundToInt().coerceAtLeast(1)
        val height = (input.height * scale).roundToInt().coerceAtLeast(1)
        val x = (MOVIE_WIDTH - width) / 2
        val y = (MOVIE_HEIGHT - height) / 2
        canvas.drawColor(Color.BLACK)
        canvas.drawBitmap(input, null, Rect(x, y, x + width, y + height), paint)
        if (caption != last) {
            last = caption
            val line = caption.replace('\n', ' ').replace('\r', ' ').trim()
            layout = if (line.isEmpty()) null else StaticLayout.Builder.obtain(line, 0, line.length, text, MOVIE_WIDTH - 48)
                .setAlignment(Layout.Alignment.ALIGN_CENTER).build()
        }
        layout?.let {
            val top = MOVIE_HEIGHT - 84f - it.height
            canvas.drawRect(0f, top - 12f, MOVIE_WIDTH.toFloat(), MOVIE_HEIGHT - 72f, strip)
            canvas.save()
            canvas.translate(24f, top)
            it.draw(canvas)
            canvas.restore()
        }
        return bitmap
    }

    /** BT.601 有限范围。静态图片整段只转换一次。 */
    fun yuv(): Unit {
        bitmap.getPixels(pixels, 0, MOVIE_WIDTH, 0, 0, MOVIE_WIDTH, MOVIE_HEIGHT)
        val (luma, u, v) = planes
        var chroma = 0
        for (i in pixels.indices) {
            val rgb = pixels[i]
            val r = rgb shr 16 and 255
            val g = rgb shr 8 and 255
            val b = rgb and 255
            luma[i] = (16 + ((66 * r + 129 * g + 25 * b + 128) shr 8)).toByte()
            if (i and 1 == 0 && i / MOVIE_WIDTH and 1 == 0) {
                u[chroma] = (128 + ((-38 * r - 74 * g + 112 * b + 128) shr 8)).toByte()
                v[chroma++] = (128 + ((112 * r - 94 * g - 18 * b + 128) shr 8)).toByte()
            }
        }
    }

    /** 按平台 Image 实际偏移、行跨度和像素跨度写入，兼容交错和独立色度平面。 */
    fun copyPlane(index: Int, target: ByteBuffer, stride: Int, step: Int): Unit {
        val width = if (index == 0) MOVIE_WIDTH else MOVIE_WIDTH / 2
        val src = planes[index]
        val start = target.position()
        for (row in 0 until src.size / width) {
            val offset = start + row * stride
            if (step == 1) {
                target.position(offset)
                target.put(src, row * width, width)
            } else for (x in 0 until width) target.put(offset + step * x, src[row * width + x])
        }
    }

    override fun close(): Unit = bitmap.recycle()
}
