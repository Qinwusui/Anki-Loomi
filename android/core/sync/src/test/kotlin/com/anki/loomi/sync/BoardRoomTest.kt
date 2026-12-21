package com.anki.loomi.sync

import com.anki.loomi.model.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

/** 受控连接和存储边界下运行生产收发器，验证离页、重连、取消及未确认投票。 */
@OptIn(ExperimentalCoroutinesApi::class)
class BoardRoomTest {
    private val who = Membership("a", Couple("pair", status = "active", partnerId = "b"))
    private val board = BoardRow(1,"a", BoardOp(BoardKind.Create, "id", "id", name = "月亮"))
    private val line = BoardOp(BoardKind.Draw, "line", "id", width = 4, points = listOf(1200))

    @Test fun reconnectFlushesWithoutUiAndCancelsObsoleteSession(): Unit = runTest {
        var saved = BoardBook(listOf(board))
        val active = MutableStateFlow(false)
        val writes = mutableListOf<BoardOp>()
        var pending = false
        var cancelled = false
        val host = CoroutineScope(backgroundScope.coroutineContext + Job(backgroundScope.coroutineContext.job))
        val room = BoardRoom(host, who, "sid", saved, {}, { _, next -> saved = next }) { query ->
            if (pending) try { awaitCancellation() } finally { cancelled = true }
            val rows = query.op?.let {
                writes.add(it)
                listOf(BoardRow(query.after + 1, "a", it))
            }.orEmpty()
            BoardPage("pair", rows, false)
        }
        host.launch { room.run(active) }
        room.edit { it.enqueue(line, "a") }
        runCurrent()
        assertEquals(line, saved.next())
        assertTrue(writes.isEmpty())
        active.value = true
        runCurrent()
        assertEquals(listOf(line), writes)
        assertNull(saved.next())
        assertTrue(room.online.value)
        pending = true
        room.refresh()
        runCurrent()
        host.cancel()
        runCurrent()
        assertTrue(cancelled)
        assertFalse(room.matches(who, "sid"))
    }

    @Test fun oldServerMigrationStaysManualAcrossRetry(): Unit = runTest {
        var old = true
        var saved = BoardBook()
        val active = MutableStateFlow(true)
        val room = BoardRoom(backgroundScope, who, "sid", saved, {}, { _, next -> saved = next }) { query ->
            if (old) throw RequestFailure(404, "")
            val rows = query.op?.let { listOf(BoardRow(query.after + 1, "a", it)) }.orEmpty()
            BoardPage("pair", rows, false)
        }
        backgroundScope.launch { room.run(active) }
        room.refresh()
        runCurrent()
        room.edit { it.enqueue(board.op, "a").enqueue(line, "a") }
        runCurrent()
        old = false
        room.refresh()
        runCurrent()
        assertTrue(saved.rows.isEmpty())
        assertEquals(2, saved.drafts.size)
        room.edit { it.publish("id") }
        runCurrent()
        assertTrue(saved.drafts.isEmpty())
        assertEquals(line, saved.view("id").ink.single().op)
    }

    @Test fun simultaneousDrawingInvalidatesAskAndKeepsVoteOutOfQueue(): Unit = runTest {
        val ask = BoardRow(2,"b", BoardOp(BoardKind.Ask, "ask", "id", base = 1))
        var saved = BoardBook(listOf(board,ask))
        val clear = BoardOp(BoardKind.Clear, "vote", "id", base = 2)
        var votes = 0
        val room = BoardRoom(backgroundScope, who, "sid", saved, {}, { _, next -> saved = next }) { q ->
            if (q.op == clear) {
                votes++
                throw RequestFailure(503, "")
            }
            val rows = if (votes > 0 && q.after == 2L) listOf(BoardRow(3,"b",line)) else emptyList()
            BoardPage("pair", rows, false)
        }
        backgroundScope.launch { room.run(MutableStateFlow(true)) }
        runCurrent()
        room.vote(clear)
        runCurrent()
        assertEquals(1,votes)
        assertNull(saved.next())
        assertNull(saved.view("id").proposal)
        assertTrue(room.notice.value.contains("失效"))
    }
}
