package com.anki.loomi.model

import androidx.compose.runtime.Immutable
import kotlinx.serialization.Serializable

/** 井字棋三连，五子棋自由规则，五连及以上都算胜。坐标均从左上角按行编号。 */
@Serializable enum class LineKind(val size: Int, val target: Int) {
    Three(3, 3), Five(15, 5);

    /** 每步只检查穿过落点的四条线。非法棋谱（含终局后续下）没有结果。 */
    fun result(moves: List<Int>): LinePhase? {
        if (moves.size > size * size) return null
        val cells = IntArray(size * size)
        for ((turn, cell) in moves.withIndex()) {
            if (cell !in cells.indices || cells[cell] != 0) return null
            val side = turn % 2 + 1
            cells[cell] = side
            fun count(dx: Int, dy: Int): Int {
                var x = cell % size + dx
                var y = cell / size + dy
                var n = 0
                while (x in 0 until size && y in 0 until size && cells[y * size + x] == side) {
                    n++
                    x += dx
                    y += dy
                }
                return n
            }
            fun wins(dx: Int, dy: Int): Boolean = count(dx, dy) + count(-dx, -dy) + 1 >= target
            if (wins(0,1) || wins(1,0) || wins(1,1) || wins(1,-1)) {
                if (turn != moves.lastIndex) return null
                return if (side == 1) LinePhase.FirstWon else LinePhase.SecondWon
            }
        }
        return if (moves.size == cells.size) LinePhase.Draw else LinePhase.Playing
    }
}

/** 同机永远不发送网络请求。 */
@Serializable enum class LineMode { Local, Async, Live }

/** 认输与棋盘判胜分开，复盘不改变原局。 */
@Serializable enum class LinePhase {
    Invited, Closed, Playing, FirstWon, SecondWon, Draw, FirstResigned, SecondResigned;
    val finished: Boolean get() = this != Invited && this != Closed && this != Playing
}

/** 悔棋的申请和应答都是独立的版本变更。 */
@Serializable enum class LineAction { Read, Invite, Accept, Decline, Cancel, Play, Undo, Approve, Reject, Withdraw, Resign }

/** 仅保留手动保存时的棋谱，不含对方身份、邀请或操作凭据。 */
@Immutable @Serializable
data class LineRecord(val kind: LineKind, val moves: List<Int>, val phase: LinePhase) {
    /** 认输发生在正常对局中。 */
    fun valid(): Boolean = kind.result(moves) == when (phase) {
        LinePhase.FirstResigned, LinePhase.SecondResigned -> LinePhase.Playing
        LinePhase.Invited, LinePhase.Closed, LinePhase.Playing, LinePhase.FirstWon, LinePhase.SecondWon, LinePhase.Draw -> phase
    }
    override fun toString(): String = "LineRecord($kind)"
}

/** first 是本人是否先手，undo 是申请人是否先手，空值表示没有申请。 */
@Immutable @Serializable
data class LineRound(
    val id: String, val kind: LineKind, val mode: LineMode, val phase: LinePhase,
    val first: Boolean, val moves: List<Int>, val undo: Boolean? = null,
) {
    val firstTurn: Boolean get() = moves.size % 2 == 0
    val canPlay: Boolean get() = phase == LinePhase.Playing && undo == null && (mode == LineMode.Local || firstTurn == first)
    val pending: Boolean get() = mode != LineMode.Local && (canPlay || (phase == LinePhase.Invited && !first) ||
        (undo != null && undo != first))
    val record: LineRecord get() = LineRecord(kind, moves, phase)
    val canUndo: Boolean get() = phase == LinePhase.Playing && undo == null &&
        moves.size >= if (first || mode == LineMode.Local) 1 else 2

    /** 棋谱移除后，手数自然决定下一手。 */
    fun undoCount(requester: Boolean): Int = if (requester == firstTurn) 2 else 1

    /** 联机投影不得伪装成同机绕过回合检查。 */
    fun valid(): Boolean {
        if (mode == LineMode.Local || id.isBlank()) return false
        if (undo != null && (phase != LinePhase.Playing || moves.size < undoCount(undo))) return false
        if (phase == LinePhase.Invited || phase == LinePhase.Closed) return moves.isEmpty()
        return record.valid()
    }

    /** 同机直接应用。联机只计算预期快照，用于发送前和回执后校验。 */
    fun change(action: LineAction, cell: Int? = null): LineRound? {
        if ((action == LineAction.Play) != (cell != null)) return null
        return when (action) {
            LineAction.Read, LineAction.Invite -> null
            LineAction.Accept, LineAction.Cancel, LineAction.Decline -> {
                if (phase != LinePhase.Invited || first != (action == LineAction.Cancel)) return null
                copy(phase = if (action == LineAction.Accept) LinePhase.Playing else LinePhase.Closed)
            }
            LineAction.Play -> {
                if (!canPlay || cell == null) return null
                val next = moves + cell
                copy(moves = next, phase = kind.result(next) ?: return null)
            }
            LineAction.Undo -> {
                if (!canUndo) return null
                if (mode == LineMode.Local) copy(moves = moves.dropLast(1)) else copy(undo = first)
            }
            LineAction.Approve, LineAction.Reject, LineAction.Withdraw -> {
                if (phase != LinePhase.Playing || undo == null || (first == undo) != (action == LineAction.Withdraw)) return null
                copy(undo = null, moves = if (action == LineAction.Approve) moves.dropLast(undoCount(undo)) else moves)
            }
            LineAction.Resign -> if (phase != LinePhase.Playing || mode == LineMode.Local) null
                else copy(phase = if (first) LinePhase.FirstResigned else LinePhase.SecondResigned, undo = null)
        }
    }

    override fun toString(): String = "LineRound($kind,$phase)"
}

/** 只发送当前意图。落点可为零，不能用默认零替代缺失值。 */
@Serializable
data class LineRequest(
    val couple: String, val action: LineAction, val revision: Long = 0, val id: String = "",
    val kind: LineKind? = null, val mode: LineMode? = null, val cell: Int? = null,
) {
    /** 防止同机棋局、旧局参数或无坐标落子进入联机请求。 */
    fun valid(): Boolean {
        if (couple.isBlank() || revision < 0 || (action == LineAction.Play) != (cell != null)) return false
        return when (action) {
            LineAction.Read -> this == LineRequest(couple, LineAction.Read)
            LineAction.Invite -> id.isEmpty() && kind != null && mode != null && mode != LineMode.Local
            LineAction.Accept, LineAction.Decline, LineAction.Cancel, LineAction.Play, LineAction.Undo,
            LineAction.Approve, LineAction.Reject, LineAction.Withdraw, LineAction.Resign ->
                revision > 0 && id.isNotBlank() && mode == null && kind == null && (cell == null || cell in 0..224)
        }
    }
    override fun toString(): String = "LineRequest($action)"
}

/** 联机只保留本局和上一局已结束的结果。配对版本跨局递增。 */
@Immutable @Serializable
data class LineBook(
    val couple: String, val viewer: String, val revision: Long, val round: LineRound? = null,
    val previous: LineRound? = null,
) {
    val canInvite: Boolean get() = round == null || round.phase.finished || round.phase == LinePhase.Closed

    /** 核对当前配对、座次、棋谱及最少已完成的操作数。 */
    fun validFor(member: Membership): Boolean {
        if (!member.writable || member.uid != viewer || member.pair.id != couple || couple.isBlank() ||
            member.pair.partnerId.isBlank() || member.pair.partnerId == viewer || revision < 0) return false
        if (round == null) return revision == 0L && previous == null
        if (previous != null && (!previous.valid() || !previous.phase.finished || previous.id == round.id)) return false
        val min = if (round.phase == LinePhase.Invited) 1 else 2 + round.moves.size + if (round.undo == null) 0 else 1
        return revision >= min && round.valid()
    }

    /** 只接受从当前版本发出的合法命令。 */
    fun accepts(q: LineRequest): Boolean {
        if (!q.valid() || couple != q.couple || revision != q.revision) return false
        if (q.action == LineAction.Invite) return canInvite
        return round?.id == q.id && round.change(q.action, q.cell) != null
    }

    /** 比较每一手和双方选择，版本前进本身不能证明本次操作成功。 */
    fun acknowledges(before: LineBook, q: LineRequest): Boolean {
        if (!before.accepts(q) || couple != before.couple || viewer != before.viewer ||
            revision != before.revision + 1 || round == null) return false
        if (q.action == LineAction.Invite) {
            val last = before.round?.takeIf { it.phase.finished } ?: before.previous
            return previous == last && round.id != before.round?.id && round.id != before.previous?.id &&
                round.first && round.phase == LinePhase.Invited && round.mode == q.mode && round.kind == q.kind
        }
        return before.previous == previous && before.round?.change(q.action, q.cell) == round
    }
}
