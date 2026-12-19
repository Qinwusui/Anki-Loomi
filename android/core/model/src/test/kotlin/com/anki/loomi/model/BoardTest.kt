package com.anki.loomi.model

import org.junit.Assert.*
import org.junit.Test

/** 旧画面的离线笔画不进入新画面。重放、归属和另存由同一历史投影核对。 */
class BoardTest {
    private val create = BoardOp(BoardKind.Create, "a", "a", name = "花园")
    private val line = BoardOp(BoardKind.Draw, "l", "a", width = 6, points = listOf(0, 1002000))
    private val book = BoardBook(listOf(BoardRow(1, "me", create), BoardRow(2, "other", line)))
    private val ask = BoardRow(3, "other", BoardOp(BoardKind.Ask, "q", "a", base = 2))
    private val clear = BoardRow(4, "me", BoardOp(BoardKind.Clear, "c", "a", base = 3))
    private val offline = line.copy(id = "draft")

    @Test fun versionAndAuthorRemainStableAcrossForkAndClear() {
        val next = book.merge(listOf(ask, clear), "me")
        assertTrue(next.view("a").ink.isEmpty())
        assertEquals(4L, next.view("a").epoch)
        assertEquals("other", next.view("a", 2).ink.single().actor)
        val copy = create.copy(id = "b", board = "b", source = "a", base = 2)
        val fork = next.enqueue(copy, "me")
        assertNull(fork.view("b").undo("me"))
        assertEquals("l", fork.view("b").hit(500 * 1001 + 500)?.op?.id)
        assertNull(fork.view("b").hit(1000))
        val erased = fork.enqueue(BoardOp(BoardKind.Erase, "e", "b", target = "l"), "me")
        assertTrue(erased.view("b").ink.isEmpty())
        assertEquals("other", erased.view("a", 2).ink.single().actor)
    }

    @Test fun offlineDraftRequiresExplicitForkAfterClear() {
        val draft = book.enqueue(offline, "me")
        assertEquals(offline, draft.next())
        val next = draft.merge(listOf(ask, clear), "me")
        assertNull(next.next())
        assertTrue(next.view("a").ink.isEmpty())
        assertEquals(2, next.recovery("a").ink.size)
        val saved = next.recover("a", "副本", "me")
        val fork = requireNotNull(saved.next())
        assertEquals(2L, fork.base)
        assertNotEquals("a", fork.board)
        assertEquals(listOf("other","me"), saved.view(fork.board).ink.map { it.actor })
        assertTrue(saved.view("a").ink.isEmpty())
    }

    @Test fun lostAckAndOldResponsesCannotResurrectStrokes() {
        val draft = book.enqueue(offline, "me")
        val reply = BoardRow(3, "me", offline)
        val merged = draft.merge(listOf(reply), "me")
        assertNull(merged.next())
        assertEquals(2, merged.view("a").ink.size)
        assertThrows(IllegalArgumentException::class.java) { merged.merge(listOf(reply), "me") }
        assertThrows(IllegalArgumentException::class.java) { draft.merge(listOf(clear), "me") }
        assertThrows(IllegalArgumentException::class.java) {
            draft.enqueue(BoardOp(BoardKind.Undo, "x", "a", target = "l"), "me")
        }
        assertThrows(IllegalArgumentException::class.java) { draft.enqueue(ask.op, "me") }
    }

    @Test fun liftingStylusDuringClearKeepsTheOldDrawingSeparate() {
        val next = book.merge(listOf(ask, clear), "me")
        val lifted = next.enqueue(offline, "me", anchor = 2)
        assertTrue(lifted.view("a").ink.isEmpty())
        assertNull(lifted.next())
        assertEquals(2, lifted.recovery("a").ink.size)
        assertThrows(IllegalArgumentException::class.java) { next.enqueue(offline, "me") }
    }

    @Test fun offlineEraseSurvivesForkWithoutChangingTheOriginal() {
        val drafts = book.enqueue(offline,"me")
            .enqueue(BoardOp(BoardKind.Erase, "remove", "a", target = "l"), "me")
        val next = drafts.merge(listOf(ask, clear), "me").recover("a", "副本", "me", "fork")
        assertEquals(listOf("me"), next.view("fork").ink.map { it.actor })
        assertEquals("other", next.view("a", 2).ink.single().actor)
        assertTrue(next.view("a").ink.isEmpty())
    }

    @Test fun unsupportedServerDoesNotAutoPublish() {
        val local = BoardBook().enqueue(create,"me").enqueue(offline,"me")
        assertNull(local.next())
        assertNull(local.merge(emptyList(),"me").next())
        assertEquals(create, local.merge(emptyList(),"me").publish("a").next())
    }
}
