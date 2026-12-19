package com.anki.loomi.sync

import com.anki.loomi.model.*
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test

/** 重连必须先追平全部历史，才有资格发送原版本笔画。 */
class BoardRelayTest {
    private val who = Membership("a", Couple("pair", status = "active", partnerId = "b"))
    private val initial = BoardBook(listOf(BoardRow(1, "a", BoardOp(BoardKind.Create, "id", "id", name = "家庭"))))
    private val op = BoardOp(BoardKind.Draw, "line", "id", width = 10, points = listOf(1))
    private val ask = BoardRow(2, "a", BoardOp(BoardKind.Ask, "ask", "id", base = 1))
    private val clear = BoardRow(3, "b", BoardOp(BoardKind.Clear, "clear", "id", base = 2))

    @Test fun pagedClearPrecedesOutbox(): Unit = runTest {
        var data = initial.enqueue(op, who.uid)
        val sync = BoardRelay(who, { cmd ->
            assertNull(cmd.op)
            when (cmd.after) {
                1L -> BoardPage("pair", listOf(ask), true)
                2L -> BoardPage("pair", listOf(clear), false)
                else -> error("意外重试")
            }
        }, { data }, { change -> data = change(data) })
        sync.exchange()
        assertTrue(data.view("id").ink.isEmpty())
        assertEquals(op, data.conflicts("id").single().row.op)
    }

    @Test fun lostResponseThenReconnectDoesNotRepeatWrite(): Unit = runTest {
        var data = initial.enqueue(op, who.uid)
        var writes = 0
        val sync = BoardRelay(who, { cmd ->
            if (cmd.op != null) {
                writes++
                throw RequestFailure(503, "")
            }
            BoardPage("pair", if (writes == 0) emptyList() else listOf(BoardRow(2,"a",op)), false)
        }, { data }, { change -> data = change(data) })
        try { sync.exchange(); fail() } catch (_: RequestFailure) { }
        assertEquals(op, data.next())
        sync.exchange()
        assertEquals(1, writes)
        assertNull(data.next())
    }

    @Test fun simultaneousEraseConvergesWithoutBlockingTheNextDrawing(): Unit = runTest {
        val erase = BoardOp(BoardKind.Erase, "erase", "id", target = op.id)
        val next = op.copy(id = "next")
        var data = initial.merge(listOf(BoardRow(2,"b",op)), "a")
            .enqueue(erase,"a").enqueue(next,"a")
        var partner = false
        val relay = BoardRelay(who, { cmd ->
            val page = when {
                cmd.op == erase -> { partner = true; throw RequestFailure(409,"") }
                cmd.op == next -> listOf(BoardRow(4,"a",next))
                partner && cmd.after == 2L -> listOf(BoardRow(3,"b",erase.copy(id = "other")))
                else -> emptyList()
            }
            BoardPage("pair", page, false)
        }, { data }, { change -> data = change(data) })
        relay.exchange()
        assertTrue(data.drafts.isEmpty())
        assertEquals("b", data.rows[2].actor)
        assertEquals(next, data.view("id").ink.single().op)
    }

    @Test fun wrongActorAndExpiredConsentCannotMutateLocalHistory(): Unit = runTest {
        var data = initial
        val sync = BoardRelay(who, { cmd ->
            assertNull(cmd.op)
            BoardPage("pair", listOf(ask.copy(actor = "other")), false)
        }, { data }, { change -> data = change(data) })
        try { sync.exchange(); fail() } catch (_: IllegalArgumentException) { }
        assertEquals(initial, data)
        try { sync.exchange(clear.op); fail() } catch (_: IllegalArgumentException) { }
        assertEquals(initial, data)
    }

    @Test fun retainedOlderEpochDoesNotBlockCurrentVote() = runTest {
        var data = initial.enqueue(op, "a").merge(listOf(ask, clear), "a")
        val vote = BoardOp(BoardKind.Ask, "newVote", "id", epoch = 3, base = 3)
        val relay = BoardRelay(who, { cmd ->
            assertEquals(vote, cmd.op)
            BoardPage("pair", listOf(BoardRow(4,"a",vote)), false)
        }, { data }, { change -> data = change(data) })
        relay.exchange(vote)
        assertEquals(vote, data.view("id").proposal?.op)
        assertEquals(op, data.conflicts("id").single().row.op)
        data = data.enqueue(op.copy(id = "new", epoch = 3), "a")
        try { relay.exchange(vote.copy(kind = BoardKind.Reject, base = 4)); fail() }
        catch (_: IllegalArgumentException) { }
    }
}
