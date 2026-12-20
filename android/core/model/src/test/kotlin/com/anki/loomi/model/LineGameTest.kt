package com.anki.loomi.model

import org.junit.Assert.*
import org.junit.Test

/** Android 独立校验服务端盘面，防止非法快照进入可操作状态。 */
class LineGameTest {
    private val member = Membership("me", Couple("pair", status = "active", partnerId = "you"))
    private val first = LineRound("id", LineKind.Three, LineMode.Live, LinePhase.Playing, true, listOf(0, 3))
    private val book = LineBook("pair", "me", 4, first)

    /** 四方向、行尾、满盘与终局后追加。 */
    @Test fun linesAndBounds(): Unit {
        fun five(vararg m: Int): LinePhase? = LineKind.Five.result(m.toList())
        assertEquals(LinePhase.Playing, five(12,0,13,1,14,2,15,3,16))
        assertEquals(LinePhase.FirstWon, five(0,15,1,16,2,17,4,18,5,20,3))
        assertEquals(LinePhase.SecondWon, five(0,14,1,29,2,44,3,59,5,74))
        assertEquals(LinePhase.FirstWon, five(224,0,208,1,192,2,176,3,160))
        assertEquals(LinePhase.FirstWon, five(14,0,28,1,42,2,56,3,70))
        assertNull(five(225))
        assertNull(five(-1))
        assertNull(five(1,1))
        val (a,b) = (0..224).partition { (it / 15 + 2 * (it % 15)) % 4 < 2 }
        assertEquals(LinePhase.Draw, LineKind.Five.result(a.zip(b).flatMap { listOf(it.first, it.second) } + a.last()))
        assertEquals(LinePhase.Draw, LineKind.Three.result(listOf(0,1,2,3,4,6,5,8,7)))
        assertNull(LineKind.Three.result(listOf(0,1,3,4,6,5)))
    }

    /** 先手申请退出两步、后手退出一步，拒绝和收回原样保留。 */
    @Test fun bothSeatsAndModes(): Unit {
        for (mode in listOf(LineMode.Async, LineMode.Live)) {
            for (seat in listOf(true, false)) {
                val before = first.copy(mode = mode, first = seat)
                val request = requireNotNull(before.change(LineAction.Undo))
                assertFalse(request.pending)
                assertNull(request.change(LineAction.Play, 1))
                assertNull(request.change(LineAction.Approve))
                assertEquals(before, request.change(LineAction.Withdraw))
                val other = request.copy(first = !seat)
                assertTrue(other.pending)
                assertNull(other.change(LineAction.Play, 1))
                assertEquals(before.copy(first = !seat), other.change(LineAction.Reject))
                val approved = requireNotNull(other.change(LineAction.Approve))
                assertEquals(if (seat) emptyList() else listOf(0), approved.moves)
                assertFalse(approved.pending)
                assertNull(approved.change(LineAction.Approve))
                assertTrue(approved.copy(first = seat).pending)
            }
        }
        assertNull(first.change(LineAction.Play, 3))
        assertNull(first.copy(first = false).change(LineAction.Play, 1))
        assertNull(first.copy(first = false, moves = listOf(0)).change(LineAction.Undo))
    }

    /** 校验手数、终态、身份、模式以及写回执与原始快照的一致性。 */
    @Test fun staleOrForged(): Unit {
        assertTrue(book.validFor(member))
        assertFalse(book.validFor(member.copy(uid = "other")))
        assertFalse(book.copy(round = first.copy(mode = LineMode.Local)).validFor(member))
        assertFalse(book.copy(round = first.copy(moves = listOf(2,2))).validFor(member))
        assertFalse(book.copy(round = first.copy(phase = LinePhase.Draw)).validFor(member))
        val q = LineRequest("pair", LineAction.Play, 4, "id", cell = 1)
        val after = book.copy(revision = 5, round = first.copy(moves = listOf(0,3,1)))
        assertTrue(after.acknowledges(book,q))
        assertFalse(after.acknowledges(book,q.copy(cell = 2)))
        assertFalse(after.acknowledges(book,q.copy(revision = 3)))
        assertFalse(after.copy(revision = 6).acknowledges(book,q))
        assertFalse(after.acknowledges(book,q.copy(id = "other")))
    }
}
