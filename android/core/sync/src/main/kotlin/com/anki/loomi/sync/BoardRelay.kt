package com.anki.loomi.sync

import com.anki.loomi.model.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock

/** 串行处理远端游标，网络等待期间允许本机继续落笔。 */
internal class BoardRelay(
    private val who: Membership,
    private val request: suspend (BoardRequest) -> BoardPage,
    private val current: () -> BoardBook,
    private val save: suspend ((BoardBook) -> BoardBook) -> Unit,
) {
    private val wire = Mutex()

    /** 重连先追平，再逐笔补传；清空意图永不排队或使用新版本重试。 */
    suspend fun exchange(vote: BoardOp? = null): Unit = wire.withLock {
        if (vote != null) {
            val book = current()
            val view = book.view(vote.board)
            require(vote.kind in setOf(BoardKind.Ask, BoardKind.Clear, BoardKind.Reject))
            require(view.version == vote.base && vote.epoch == view.epoch &&
                book.drafts.none { it.row.op.board == vote.board })
        }
        fetch(vote)
        if (vote != null) return@withLock
        while (true) {
            val op = current().next() ?: break
            try {
                fetch(op)
            } catch (e: RequestFailure) {
                if (e.status != 409) throw e
                // 并发清空或两人同时擦除同一笔。不能因冲突丢弃整个发件箱。
                fetch(null)
                save { book ->
                    when {
                        op != book.next() -> book
                        // 两端同时删除：保留先提交者的历史记录，不阻塞后一笔。跨代旧稿仍交给用户处理。
                        book.alreadyRemoved(op) -> book.copy(drafts = book.drafts.filterNot { it.row.op.id == op.id })
                        else -> book.copy(blocked = book.blocked + op.id)
                    }
                }
            }
        }
    }

    /** 只有同板、同一代次且目标相同的实际移除事件能使本机指令失效。 */
    private fun BoardBook.alreadyRemoved(op: BoardOp): Boolean {
        if (op.kind != BoardKind.Erase && op.kind != BoardKind.Undo) return false
        return rows.any { (_, _, other) ->
            other.board == op.board && other.epoch == op.epoch && other.target == op.target &&
                (other.kind == BoardKind.Erase || other.kind == BoardKind.Undo)
        }
    }

    /** 回执必须读到本人完全相同的事件。丢回执时继续保留原稿，下次先查历史。 */
    private suspend fun fetch(op: BoardOp?): Unit {
        var page: BoardPage
        var found = op == null
        var sending = op
        do {
            val before = current().cursor
            page = request(BoardRequest(who.pair.id, before, sending))
            sending = null
            require(page.couple == who.pair.id && (!page.more || page.rows.isNotEmpty()))
            require(page.rows.all { it.actor == who.uid || it.actor == who.pair.partnerId })
            if (page.rows.any { it.actor == who.uid && it.op == op }) found = true
            save { book ->
                require(book.cursor == before)
                book.merge(page.rows, who.uid)
            }
        } while (page.more)
        require(found)
    }
}
