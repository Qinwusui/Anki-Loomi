package com.anki.loomi.chat

import androidx.compose.runtime.Immutable
import kotlin.math.roundToInt

/** 源像素边界，右下端点不包含在成品中。 */
internal data class GifBounds(val left: Int, val top: Int, val right: Int, val bottom: Int)

/** 方形裁剪以短边为基准，x、y 分别表示在剩余可移动空间中的相对位置。 */
@Immutable
internal data class GifEdit(
    val edge: Int = 240,
    val zoom: Float = 1f,
    val x: Float = .5f,
    val y: Float = .5f,
    val startMs: Int = 0,
    val lengthMs: Int = 2000,
    val interval: Int = 50,
) {
    /** 每帧单独计算源矩形，兼容同批照片尺寸不同。 */
    fun crop(width: Int, height: Int): GifBounds {
        require(width > 0 && height > 0 && zoom in 1f..3f && x in 0f..1f && y in 0f..1f)
        val side = (minOf(width, height) / zoom).roundToInt().coerceAtLeast(1)
        val left = ((width - side) * x).roundToInt()
        val top = ((height - side) * y).roundToInt()
        return GifBounds(left, top, left + side, top + side)
    }

    /** 最多四秒，每秒八帧，严格在用户选择的半开区间取样。 */
    fun videoTimes(durationMs: Int): List<Long> {
        require(lengthMs in 1..4000 && startMs in 0..(durationMs - lengthMs))
        val count = (lengthMs + 124) / 125
        return List(count) { startMs.toLong() + it * lengthMs / count }
    }
}
