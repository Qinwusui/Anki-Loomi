package com.anki.loomi.model

import androidx.compose.runtime.Immutable
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** 笔画、橡皮、撤销和双方投票独立记名。 */
@Serializable
enum class BoardKind {
    @SerialName("create") Create,
    @SerialName("draw") Draw,
    @SerialName("erase") Erase,
    @SerialName("undo") Undo,
    @SerialName("ask") Ask,
    @SerialName("clear") Clear,
    @SerialName("reject") Reject,
}

/** epoch 为最近一次清空的序号，base 为投票所见版本或另存来源版本。 */
@Immutable @Serializable
data class BoardOp(
    val kind: BoardKind, val id: String, val board: String,
    val epoch: Long = 0, val base: Long = 0, val name: String = "", val source: String = "",
    val target: String = "", val color: Int = 0, val width: Int = 0, val points: List<Int> = emptyList(),
) {
    override fun toString(): String = "BoardOp($kind)"
}

/** 仅服务端分配正序号。待发笔画以 0 暂时叠加到本机画面。 */
@Immutable @Serializable
data class BoardRow(val seq: Long, val actor: String, val op: BoardOp)

/** 读写共用同一增量游标，拒绝遗漏中间的清空事件。 */
@Serializable
data class BoardRequest(val couple: String, val after: Long, val op: BoardOp? = null)

@Serializable
data class BoardPage(val couple: String, val rows: List<BoardRow>, val more: Boolean)

/** 不把本机草稿当作服务端版本，来源版本始终为已确认的历史。 */
@Serializable
data class BoardDraft(val row: BoardRow, val anchor: Long, val local: Boolean)

/** 画面仅保留当前可见线条。点编码沿用便签，命中测试覆盖相邻采样点之间的线段。 */
@Immutable
data class BoardView(val name: String, val ink: List<BoardRow>, val version: Long, val epoch: Long,
    val proposal: BoardRow?) {
    /** 只撤销本人最新的可见笔画。 */
    fun undo(uid: String): BoardRow? = ink.lastOrNull { it.actor == uid }

    /** 优先擦最上层，单点和重复点均按圆点计算。 */
    fun hit(point: Int): BoardRow? = ink.lastOrNull { row ->
        val x = point / 1001
        val y = point % 1001
        val line = row.op.points
        val radius = 22 + row.op.width / 2
        line.indices.any { i ->
            val start = line[(i - 1).coerceAtLeast(0)]
            val dx = line[i] / 1001 - start / 1001
            val dy = line[i] % 1001 - start % 1001
            val px = x - start / 1001
            val py = y - start % 1001
            val t = ((dx * px + dy * py).toFloat() / (dx * dx + dy * dy).coerceAtLeast(1)).coerceIn(0f, 1f)
            val ex = px - dx * t
            val ey = py - dy * t
            ex * ex + ey * ey <= radius * radius
        }
    }
    override fun toString(): String = "BoardView(***)"
}

/** 服务端按 Unicode 码点计数。孤立代理在 UTF-8 传输中会被替换，必须在排队前拒绝。 */
fun String.validBoardName(): Boolean {
    if (isBlank() || codePointCount(0, length) > 40) return false
    var index = 0
    while (index < length) {
        val point = codePointAt(index)
        if (point in 0xD800..0xDFFF) return false
        index += Character.charCount(point)
    }
    return true
}

/** 保留前 30 个完整码点，尾部留给副本或旧稿标记。 */
fun String.boardNamePrefix(): String = substring(0, offsetByCodePoints(0, minOf(30, codePointCount(0, length))))
