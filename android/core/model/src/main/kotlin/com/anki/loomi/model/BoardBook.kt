package com.anki.loomi.model

import androidx.compose.runtime.Immutable

/** 本机只缓存当前登录和配对的事件。历史不可改，另存只记录来源，不复制或改写他人署名。 */
@Immutable
data class BoardBook(
    val rows: List<BoardRow> = emptyList(),
    val drafts: List<BoardDraft> = emptyList(),
    val supported: Boolean = rows.isNotEmpty(),
    val example: Boolean = true,
    val blocked: Set<String> = emptySet(),
    /** 已送达的离线前缀按画板和清空代次共享，避免每次回执重写后续笔画。 */
    val prefixes: Map<String, Long> = emptyMap(),
) {
    val cursor: Long get() = rows.lastOrNull()?.seq ?: 0
    val boards: List<BoardOp> get() = (rows + drafts.map { it.row }).map { it.op }.filter { it.kind == BoardKind.Create }

    /** 已清空的旧稿单独保留，不参加当前代次的确认、迁移或投票。 */
    fun pending(board: String): List<BoardDraft> {
        val epoch = rows.lastOrNull { it.op.board == board && it.op.kind == BoardKind.Clear }?.seq ?: 0
        return drafts.filter { it.row.op.board == board && it.row.op.epoch == epoch }
    }

    /** 按稳定操作编号预览未同步的中间状态，包括随后被擦除或撤销的线条。 */
    fun preview(board: String, row: BoardRow): BoardView {
        require(row.op.board == board)
        if (row.seq > 0) return view(board, row.seq)
        return copy(drafts = through(board, row)).view(board)
    }

    private fun through(board: String, row: BoardRow): List<BoardDraft> {
        val edits = pending(board)
        val index = edits.indexOfFirst { it.row == row }
        require(index >= 0)
        return edits.take(index + 1)
    }

    /** 历史页不叠加本机待发。另存链按严格递减的已提交版本迭代展开，避免深递归。 */
    fun view(board: String, at: Long? = null): BoardView {
        val history = rows.filter { it.op.board == board && (at == null || it.seq <= at) }
        val epoch = history.lastOrNull { it.op.kind == BoardKind.Clear }?.seq ?: 0
        val pending = if (at == null) drafts.filter { it.row.op.board == board && it.row.op.epoch == epoch }
            .map { it.row } else emptyList()
        val all = history + pending
        val layers = mutableListOf(all)
        var first = all.firstOrNull()?.op
        while (first != null && first.source.isNotEmpty()) {
            val origin = first
            val layer = rows.filter { it.op.board == origin.source && it.seq <= origin.base }
            require(layer.isNotEmpty() && layer.first().seq < (layers.last().first().seq.takeIf { it > 0 } ?: Long.MAX_VALUE))
            layers.add(layer)
            first = layer.first().op
        }
        val ink = linkedMapOf<String, BoardRow>()
        for (layer in layers.asReversed()) for (row in layer) when (row.op.kind) {
            BoardKind.Draw -> ink[row.op.id] = row
            BoardKind.Erase, BoardKind.Undo -> ink.remove(row.op.target)
            BoardKind.Clear -> ink.clear()
            BoardKind.Ask, BoardKind.Reject, BoardKind.Create -> Unit
        }
        return BoardView(all.firstOrNull()?.op?.name.orEmpty(), ink.values.toList(), history.lastOrNull()?.seq ?: 0,
            epoch, all.lastOrNull()?.takeIf { it.op.kind == BoardKind.Ask })
    }

    /** 读取成功才证明服务可用。按作者和完整请求消除丢回执重试，绝不只按编号确认。 */
    fun merge(page: List<BoardRow>, uid: String): BoardBook {
        val confirmed = mutableSetOf<String>()
        page.forEachIndexed { i, row ->
            require(row.seq == cursor + i + 1 && row.actor.isNotBlank())
            val op = row.op
            require(op.id.isNotBlank() && op.board.isNotBlank() && op.epoch in 0 until row.seq)
            if (op.kind == BoardKind.Draw) require(op.color in 0..5 && op.width in 1..32 &&
                op.points.size in 1..2048 && op.points.all { it in 0..1002000 })
            if (op.kind == BoardKind.Create) require(op.name.validBoardName() && op.id == op.board &&
                (op.source.isEmpty() || op.base in 1 until row.seq))
            if (row.actor == uid && drafts.any { it.row.op == op }) confirmed.add(op.id)
        }
        val rest = drafts.filterNot { it.row.op.id in confirmed }
        val anchors = prefixes.toMutableMap()
        for (row in page) if (row.op.id in confirmed) anchors[row.op.scopeKey] = row.seq
        anchors.keys.retainAll(rest.mapTo(mutableSetOf()) { it.row.op.scopeKey })
        return copy(rows = rows + page, drafts = rest, supported = true, blocked = blocked - confirmed, prefixes = anchors)
    }

    private val BoardOp.scopeKey: String get() = "$board/$epoch"

    /** 恢复旧稿时包含已送达的前缀，不能使用清空后的版本。 */
    private fun BoardDraft.origin(): Long = maxOf(anchor, prefixes[row.op.scopeKey] ?: 0L)

    /** 只允许排队可重放的编辑。投票必须在线进行，且不能替换用户点击时所见的版本。 */
    fun enqueue(op: BoardOp, uid: String, anchor: Long? = null, localOnly: Boolean = false): BoardBook {
        val live = view(op.board)
        // 按下时所见的版本已被清空，仍保存这笔并交由旧稿恢复，绝不切到新一代画面。
        val current = if (anchor != null && live.epoch != op.epoch) {
            require(anchor in 1 until live.epoch && rows.any { it.seq == anchor && it.op.board == op.board })
            view(op.board, anchor)
        } else live
        require(current.epoch == op.epoch && op.id.isNotBlank() && uid.isNotBlank())
        require(rows.none { it.op.id == op.id } && drafts.none { it.row.op.id == op.id })
        if (op.kind != BoardKind.Create) require(current.name.isNotBlank())
        when (op.kind) {
            BoardKind.Create -> require(op.id == op.board && op.name.validBoardName() &&
                (op.source.isBlank() || rows.any { it.op.board == op.source && it.seq == op.base }))
            BoardKind.Draw -> require(op.color in 0..5 && op.width in 1..32 &&
                op.points.size in 1..2048 && op.points.all { it in 0..1002000 })
            BoardKind.Erase, BoardKind.Undo -> require(current.ink.any { it.op.id == op.target &&
                (op.kind == BoardKind.Erase || it.actor == uid) })
            BoardKind.Ask, BoardKind.Clear, BoardKind.Reject -> throw IllegalArgumentException()
        }
        val local = localOnly || !supported || drafts.any { it.row.op.scopeKey == op.scopeKey && it.local }
        return copy(drafts = drafts + BoardDraft(BoardRow(0, uid, op), current.version, local))
    }

    /** 服务恢复不会自动发布旧服或首次离线创建的本机作品。 */
    fun publish(board: String, reviewed: List<BoardDraft> = pending(board)): BoardBook {
        require(supported && reviewed == pending(board))
        val ids = reviewed.mapTo(mutableSetOf()) { it.row.op.id }
        return copy(drafts = drafts.map { if (it.row.op.id in ids) it.copy(local = false) else it })
    }

    /** 旧画面或明确被拒的指令隔离在本机，其他画板仍能补传。 */
    fun conflicts(board: String): List<BoardDraft> {
        val epoch = rows.lastOrNull { it.op.board == board && it.op.kind == BoardKind.Clear }?.seq ?: 0
        val pending = drafts.filter { it.row.op.board == board }
        val firstBlocked = pending.firstOrNull { it.row.op.id in blocked }
        return pending.filter { it.row.op.epoch != epoch || firstBlocked != null && it.row.op.epoch == firstBlocked.row.op.epoch }
    }

    /** 每次只交接一笔，等按序读回后再发送依赖它的擦除或撤销。 */
    fun next(): BoardOp? = drafts.firstOrNull { !it.local && it !in conflicts(it.row.op.board) }?.row?.op

    /** 以最早未确认的一笔为界恢复当时的构图。 */
    fun recovery(board: String): BoardView {
        val old = conflicts(board)
        val anchor = old.first().origin()
        val same = old.filter { it.row.op.epoch == old.first().row.op.epoch }
        return copy(rows = rows.takeWhile { it.seq <= anchor }, drafts = same).view(board)
    }

    /** 从点击时的快照取共享版本和本机前缀，只将副本加入写盘时的 [destination]，保留并发编辑。 */
    fun copyLocal(board: String, row: BoardRow, name: String, uid: String, id: String,
        destination: BoardBook = this): BoardBook {
        val batch = through(board, row)
        val first = batch.first().row.op
        val create = if (first.kind == BoardKind.Create) first.copy(id = id, board = id, name = name)
            else BoardOp(BoardKind.Create, id, id, name = name, source = board, base = view(board).version)
        return destination.fork(create, batch, uid, localOnly = true)
    }

    /** 主动另存时新建编号，旧笔画与擦除在副本上按原顺序重放，绝不回写旧板。 */
    fun recover(board: String, name: String, uid: String, id: String = messageKey()): BoardBook {
        val old = conflicts(board)
        val batch = old.filter { it.row.op.epoch == old.first().row.op.epoch }
        val anchor = batch.first().origin()
        require(anchor > 0)
        val create = BoardOp(BoardKind.Create, id, id, name = name, source = board, base = anchor)
        val remaining = copy(drafts = drafts - batch.toSet(), blocked = blocked - batch.map { it.row.op.id }.toSet(),
            prefixes = prefixes - batch.first().row.op.scopeKey)
        return remaining.fork(create, batch, uid, localOnly = batch.any { it.local })
    }

    /** 只要含一条仅本机记录，创建操作、可见笔画及擦除历史均需整板确认后才能发布。 */
    private fun fork(create: BoardOp, batch: List<BoardDraft>, uid: String, localOnly: Boolean): BoardBook {
        val ids = mutableMapOf<String, String>()
        var result = enqueue(create, uid, localOnly = localOnly)
        for (draft in batch) {
            val op = draft.row.op
            if (op.kind == BoardKind.Create) continue
            val next = op.copy(id = messageKey(), board = create.id, epoch = 0, target = ids[op.target] ?: op.target)
            if (next.target.isNotEmpty() && result.view(create.id).ink.none { it.op.id == next.target }) continue
            ids[op.id] = next.id
            result = result.enqueue(next, uid)
        }
        return result
    }
}
