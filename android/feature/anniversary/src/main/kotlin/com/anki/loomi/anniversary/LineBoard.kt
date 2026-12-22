package com.anki.loomi.anniversary

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.anki.loomi.designsystem.*
import com.anki.loomi.model.*

/** 从左上角按先行后列编号，方向操作和读屏共用一个位置。 */
internal fun LineKind.location(cell: Int): String = "${cell / size + 1} 行 ${cell % size + 1} 列"

/** 棋色之外再用形状区分先后手。 */
internal fun LineKind.side(first: Boolean): String = when (this) {
    LineKind.Three -> if (first) "先手叉" else "后手圈"
    LineKind.Five -> if (first) "先手实心" else "后手空心"
}

/** 只负责选点，绝不在棋盘触摸回调中落子。可用方向键按钮逐点浏览五子棋。 */
@Composable
internal fun LineBoard(record: LineRecord, playable: Boolean, ready: Boolean, place: (Int) -> Unit): Unit {
    val kind = record.kind
    val n = kind.size
    val cells = remember(record) {
        IntArray(n * n).apply { record.moves.forEachIndexed { turn, cell -> this[cell] = turn + 1 } }
    }
    var selected by remember(record, playable) { mutableStateOf<Int?>(null) }
    val cursor = selected ?: (n * n / 2)
    fun describe(cell: Int): String {
        val turn = cells[cell]
        val name = if (turn == 0) "空位" else "${kind.side(turn % 2 == 1)} · 第 ${turn} 手"
        return "${kind.location(cell)} · $name"
    }
    val palette = LocalFluentPalette.current
    val ink = palette.textPrimary
    val accent = palette.primary
    val paper = palette.cardSurface
    val aim = selected
    Box(Modifier.fillMaxWidth().aspectRatio(1f).background(paper, RoundedCornerShape(16.dp)).testTag("lines.board")) {
        // 换手会创建新的选点状态，手势也要重新绑定，以免点击仍写入上一手。
        val point = if (kind == LineKind.Five) Modifier.pointerInput(record, playable) {
            detectTapGestures { tap ->
                val x = (tap.x * n / size.width).toInt()
                val y = (tap.y * n / size.height).toInt()
                if (x in 0 until n && y in 0 until n) selected = y * n + x
            }
        } else Modifier
        Canvas(Modifier.fillMaxSize().then(point)) {
            val step = size.width / n
            val radius = step * .36f
            val grid = ink.copy(alpha = .28f)
            val offset = if (kind == LineKind.Five) .5f else 0f
            val from = step * (if (offset == 0f) .16f else offset)
            val to = size.width - from
            for (i in (if (offset == 0f) 1 else 0) until n) {
                val axis = (i + offset) * step
                drawLine(grid, Offset(axis, from), Offset(axis, to), 1.dp.toPx())
                drawLine(grid, Offset(from, axis), Offset(to, axis), 1.dp.toPx())
            }
            cells.forEachIndexed { cell, turn ->
                val center = Offset((cell % n + .5f) * step, (cell / n + .5f) * step)
                if (kind == LineKind.Five && cell % n in stars && cell / n in stars) drawCircle(ink, step * .09f, center)
                if (turn > 0) {
                    val first = turn % 2 == 1
                    if (kind == LineKind.Three && first) {
                        for (slope in listOf(-1, 1)) {
                            val d = Offset(radius * .65f, slope * radius * .65f)
                            drawLine(accent, center - d, center + d, radius * .22f, StrokeCap.Round)
                        }
                    } else {
                        drawCircle(if (first) ink else paper, radius, center)
                        drawCircle(ink, radius, center, style = Stroke(radius * .2f))
                    }
                    if (turn == record.moves.size) {
                        drawCircle(if (first) paper else accent, radius * .25f, center)
                    }
                }
                if (aim == cell) drawCircle(accent, step * .46f, center, style = Stroke(2.dp.toPx()))
            }
        }
        if (kind == LineKind.Three) {
            Column(Modifier.fillMaxSize()) {
                repeat(n) { row ->
                    Row(Modifier.fillMaxWidth().weight(1f)) {
                        repeat(n) { col ->
                            val cell = row * n + col
                            Box(Modifier.weight(1f).fillMaxHeight().testTag("lines.cell.$cell").semantics {
                                contentDescription = describe(cell)
                                this.selected = cell == aim
                            }.clickable(playable && cells[cell] == 0) { selected = cell })
                        }
                    }
                }
            }
        }
    }
    if (kind == LineKind.Five) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            fun shift(dx: Int, dy: Int) {
                val current = selected ?: (n * n / 2)
                val x = current % n + dx
                val y = current / n + dy
                if (x in 0 until n && y in 0 until n) selected = y * n + x
            }
            FluentButton("左", ButtonStyle.Ghost, Modifier.widthIn(min = 48.dp).testTag("lines.left"), enabled = cursor % n > 0) { shift(-1, 0) }
            FluentButton("上", ButtonStyle.Ghost, Modifier.widthIn(min = 48.dp).testTag("lines.up"), enabled = cursor >= n) { shift(0, -1) }
            FluentButton("下", ButtonStyle.Ghost, Modifier.widthIn(min = 48.dp).testTag("lines.down"), enabled = cursor < n * (n - 1)) { shift(0, 1) }
            FluentButton("右", ButtonStyle.Ghost, Modifier.widthIn(min = 48.dp).testTag("lines.right"), enabled = cursor % n < n - 1) { shift(1, 0) }
        }
    }
    if (aim != null || kind == LineKind.Five) {
        Muted((if (aim == null) "从中心微调 · " else "选中 · ") + describe(cursor),
            Modifier.semantics { liveRegion = LiveRegionMode.Polite })
    }
    if (playable) {
        // 慢网只禁用确认，选点和手势仍绑定同一盘面。
        FluentButton(if (ready) "确认落子" else "正在同步棋局…", ButtonStyle.Primary,
            Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag("lines.place"),
            enabled = ready && aim != null && cells[aim] == 0) {
            // 若选点和确认在同一帧发生，拒绝尚未展示的新坐标。
            if (ready && aim != null && selected == aim && cells[aim] == 0) place(aim)
        }
    }
}

private val stars = setOf(3, 7, 11)

@Preview
@Composable
private fun LineBoardPreview(): Unit {
    FluentGlassTheme {
        Column { LineBoard(LineRecord(LineKind.Five, listOf(112, 127, 113), LinePhase.Playing), playable = true, ready = true) {} }
    }
}
