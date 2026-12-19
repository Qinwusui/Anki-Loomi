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

    @Test fun recoveryOfMixedDraftsKeepsEntireHistoryPrivate() {
        val drafts = book.enqueue(offline, "me").copy(supported = false)
            .enqueue(BoardOp(BoardKind.Undo, "remove", "a", target = "draft"), "me")
        val cleared = drafts.merge(listOf(ask, clear), "me")
        val saved = cleared.recover("a", "旧稿", "me", "fork")
        assertEquals(3, saved.drafts.size)
        assertNull(saved.next())
        assertTrue(saved.drafts.all { it.local })
        assertEquals("fork", saved.publish("fork").next()?.id)
        assertEquals("other", saved.view("fork").ink.single().actor)
    }

    @Test fun newEpochNeverPublishesOldLocalHistory() {
        val stale = book.copy(supported = false).enqueue(offline, "me")
            .merge(listOf(ask, clear), "me")
        val active = stale.enqueue(line.copy(id = "new", epoch = 4), "me")
        assertEquals("new", active.next()?.id)
        assertTrue(active.publish("a").conflicts("a").single().local)
    }

    @Test fun malformedBoardNameCannotBlockOutbox() {
        for (name in listOf("旧稿\uD83D", "\uDE03旧稿")) {
            assertThrows(IllegalArgumentException::class.java) {
                BoardBook().enqueue(create.copy(name = name), "me")
            }
        }
    }

    @Test fun changingReviewedBatchRequiresNewConsentAndLocalCopiesStayPrivate() {
        val first = BoardBook().enqueue(create,"me").enqueue(offline,"me").merge(emptyList(),"me")
        val reviewed = first.pending("a")
        val later = first.enqueue(BoardOp(BoardKind.Undo, "undo", "a", target = offline.id),"me")
        assertThrows(IllegalArgumentException::class.java) { later.publish("a", reviewed) }
        assertTrue(later.view("a").ink.isEmpty())
        assertEquals(offline, later.preview("a", reviewed.last().row).ink.single().op)
        val saved = later.copyLocal("a", reviewed.last().row, "本机副本", "me", "new")
        assertNull(saved.next())
        assertEquals(1, saved.view("new").ink.size)
        assertTrue(saved.publish("a").pending("new").all { it.local })
    }

    @Test fun acknowledgedPrefixIsIncludedWhenLaterDraftsAreForked() {
        val later = line.copy(id = "later")
        val queued = book.enqueue(offline,"me").enqueue(later,"me")
        val stale = queued.merge(listOf(BoardRow(3, "me", offline),
            ask.copy(seq = 4, op = ask.op.copy(base = 3)),
            clear.copy(seq = 5, op = clear.op.copy(base = 4))), "me")
        assertEquals(listOf("l", "draft", "later"), stale.recovery("a").ink.map { it.op.id })
        val fork = stale.recover("a", "副本", "me", "fork")
        assertEquals(3, fork.view("fork").ink.size)
        assertEquals(3L, fork.next()?.base)
    }

    /** 等待保存时本人前一笔收到回执、对方又擦除它，副本仍需包含当时的全部本机前缀。 */
    @Test fun delayedLocalCopyKeepsTheReviewedPrefixAndNewerLiveEdits() {
        val later = offline.copy(id = "later", points = listOf(7))
        val shown = book.enqueue(offline, "me").enqueue(later, "me")
        val selected = shown.pending("a").last().row
        val erase = BoardRow(4, "other", BoardOp(BoardKind.Erase, "e", "a", target = offline.id))
        val live = shown.merge(listOf(BoardRow(3, "me", offline), erase), "me")
        val saved = shown.copyLocal("a", selected, "副本", "me", "b", destination = live)
        assertEquals(listOf(line, later), saved.view("a").ink.map { it.op })
        assertEquals(2L, saved.pending("b").first().row.op.base)
        assertEquals(listOf(line.points, offline.points, later.points), saved.view("b").ink.map { it.op.points })
        assertEquals(live.rows, saved.rows)
        assertEquals(live.pending("a"), saved.pending("a"))
        assertTrue(saved.pending("b").all { it.local })
    }
}
