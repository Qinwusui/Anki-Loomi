package com.anki.loomi.model

import org.junit.Assert.*
import org.junit.Test

/** 回执必须属于当前题目、双方和版本。 */
class QuizTest {
    private val member = Membership("me", Couple("ab", status = "active", partnerId = "you"))
    private val row = QuizRound("r", QuizKind.Truth, "提问", true, false, QuizPhase.Open)
    private val before = QuizBook("ab", "me", 1, listOf(row))

    /** 任何半揭晓、跳过后残留及冒充配对的快照都不可进入界面。 */
    @Test fun blockedProjections(): Unit {
        val answers = QuizAnswers("甲", "乙")
        val revealed = row.copy(phase = QuizPhase.Revealed, submitted = true, answers = answers)
        assertTrue(before.validFor(member))
        assertTrue(before.copy(revision = 3, rounds = listOf(revealed)).validFor(member))
        for (bad in listOf(row.copy(answers = answers), revealed.copy(phase = QuizPhase.Skipped),
            revealed.copy(submitted = false), revealed.copy(answers = null), row.copy(phase = QuizPhase.Skipped, submitted = true))) {
            assertFalse(before.copy(rounds = listOf(bad)).validFor(member))
        }
        assertFalse(before.copy(viewer = "you").validFor(member))
        assertFalse(before.copy(couple = "changed").validFor(member))
        assertFalse(before.validFor(member.copy(pair = member.pair.copy(status = "cooling_off"))))
    }

    /** 旧回执、另一题和不同动作不能当作成功。 */
    @Test fun receiptMustMatch(): Unit {
        val q = QuizRequest("ab", QuizAction.Answer, id = "r", answer = "甲")
        val next = before.copy(revision = 2, rounds = listOf(row.copy(submitted = true)))
        assertTrue(next.acknowledges(before, q))
        assertFalse(next.copy(revision = 1).acknowledges(before, q))
        assertFalse(next.acknowledges(before, q.copy(id = "other")))
        assertFalse(next.acknowledges(before, QuizRequest("ab", QuizAction.Skip, id = "r")))
        assertFalse(next.acknowledges(before, q.copy(answer = "")))
    }
}
