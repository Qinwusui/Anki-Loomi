package com.anki.loomi

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.Bitmap
import androidx.compose.foundation.Canvas as InkCanvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.nativeCanvas
import androidx.compose.ui.graphics.drawscope.drawIntoCanvas
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.unit.dp
import androidx.core.graphics.createBitmap
import com.anki.loomi.model.*
import java.io.ByteArrayOutputStream

/** 笔色是持久化图像内容，浅深主题、导出和对方设备都呈现相同颜色。 */
internal enum class BoardColor(val label: String, val rgb: Int) {
    Ink("墨黑", 0x263147), Berry("莓红", 0xc23255), Sea("海蓝", 0x126dca),
    Leaf("叶绿", 0x138157), Sun("暖橙", 0xe27718), Iris("鸢紫", 0x8452bb),
}

/** 屏幕、导出和发到聊天共用同一画笔，单点也会留下圆形笔触。 */
private fun Canvas.stroke(paint: Paint, points: List<Int>, width: Int, color: Int): Unit {
    paint.color = BoardColor.entries[color].rgb or Color.BLACK
    paint.strokeWidth = width.toFloat()
    points.forEachIndexed { i, p ->
        val x = (p / 1001).toFloat()
        val y = (p % 1001).toFloat()
        if (i == 0) drawCircle(x, y, width / 2f, paint)
        else {
            val prev = points[i - 1]
            drawLine((prev / 1001).toFloat(), (prev % 1001).toFloat(), x, y, paint)
        }
    }
}

/** 画布裁切和缩放均按实际边长，防止在父级绘制范围之外留下白底。 */
private fun Canvas.paintBoard(side: Float, rows: List<BoardRow>, line: List<Int> = emptyList(),
    width: Int = 0, color: Int = 0): Unit {
    val state = save()
    try {
        clipRect(0f, 0f, side, side)
        drawColor(Color.WHITE)
        scale(side / 1000f, side / 1000f)
        val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply { strokeCap = Paint.Cap.ROUND }
        for (row in rows) stroke(paint, row.op.points, row.op.width, row.op.color)
        if (line.isNotEmpty()) stroke(paint, line, width, color)
    } finally { restoreToCount(state) }
}

/** 仅编码可见笔画，不向成品注入姓名、标题、版本或路径。 */
internal fun boardPng(ink: List<BoardRow>): ByteArray {
    val image = createBitmap(1280, 1280)
    try {
        Canvas(image).paintBoard(1280f, ink)
        return ByteArrayOutputStream().use {
            check(image.compress(Bitmap.CompressFormat.PNG, 100, it))
            it.toByteArray()
        }
    } finally { image.recycle() }
}

/** 只在抬手时提交完整笔画；远端增量刷新不打断手势，原画面版本始终取按下时的值。 */
@Composable
internal fun BoardPad(ink: List<BoardRow>, width: Int = 0, color: Int = 0, erase: Boolean = false,
    draw: ((List<Int>) -> Unit)? = null): Unit {
    val line = remember { mutableStateListOf<Int>() }
    val callback by rememberUpdatedState(draw)
    val input = if (draw == null) Modifier else Modifier.pointerInput(width, color, erase) {
        try {
            awaitEachGesture {
                val down = awaitFirstDown()
                val finish = callback
                down.consume()
                line.clear()
                line.add(deskPoint(down.position.x / size.width, down.position.y / size.height))
                while (true) {
                    val point = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                    point.consume()
                    val value = deskPoint(point.position.x / size.width, point.position.y / size.height)
                    if (line.size < 2048 && value != line.last()) line.add(value)
                    if (!point.pressed) break
                }
                finish?.invoke(line.toList())
                line.clear()
            }
        } finally { line.clear() }
    }
    InkCanvas(Modifier.widthIn(max = 540.dp).fillMaxWidth().aspectRatio(1f).testTag("board.pad")
        .semantics { contentDescription = "白板 · ${ink.size} 笔" }.then(input)) {
        drawIntoCanvas { it.nativeCanvas.paintBoard(size.width, ink, if (erase) emptyList() else line, width, color) }
    }
}
