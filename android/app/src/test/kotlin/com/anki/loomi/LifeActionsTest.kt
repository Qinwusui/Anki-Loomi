package com.anki.loomi

import com.anki.loomi.model.LifeDraft
import com.anki.loomi.model.LifeItem
import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate

/** 计划只保存到本人草稿，私密备注和进度不得流入广场或胶囊。 */
class LifeActionsTest {
    @Test fun saveUsesExactCentsAndDoesNotPublish(): Unit {
        val change = planRequest("draft", "84.03", "3", "惊喜")
        assertEquals("save", change?.action)
        assertEquals("draft", change?.id)
        assertEquals(8403L, change?.goalCents)
        assertEquals(300L, change?.savedCents)
        assertNull(planRequest("draft", "3.001", "1", ""))
        assertNull(planRequest("draft", "3", "-1", ""))
    }

    @Test fun freeDatesRememberChoiceWithoutLeakingNotes(): Unit {
        val save = planRequest("plan", "0.00", "0", "在家做饭", dateChoice = 2)!!
        assertEquals(0L, save.goalCents)
        assertEquals(2 to "在家做饭", readDateNote(save.note))
        assertEquals(0 to "旧备注", readDateNote("旧备注"))
        assertNull(planRequest("wish", "0", "0", ""))
        assertNull(planRequest("id", "9999999999999", "", ""))
        assertNull(planRequest("id", "1", "", "x".repeat(2001)))
    }

    @Test fun savingsRoundsUpToFullMonths(): Unit {
        val start = LocalDate.of(2027, 1, 31)
        val plan = planRequest("wish", "100.01", "20", "旅行", monthly = "40")!!
        assertEquals(4000L, plan.monthlyCents)
        assertEquals(LocalDate.of(2027, 4, 30), savingsDate(plan, start))
        assertEquals(LocalDate.of(2027, 3, 31), savingsDate(plan.copy(goalCents = 10000), start))
        assertEquals(start, savingsDate(plan.copy(savedCents = 20000), start))
        assertNull(savingsDate(plan.copy(monthlyCents = 0), start))
        assertNull(planRequest("wish", "100", "", "", monthly = "-1"))
    }

    @Test fun onlyIncludesPublicChapters(): Unit {
        val draft = LifeDraft(id = "draft", feature = "memoir", body = "序章", note = "私密", items = listOf(
            LifeItem(title = "第一章", body = "去散步"), LifeItem(title = "第二章", body = "回家")))
        assertEquals("序章\n\n第一章\n去散步\n\n第二章\n回家", publicStory(draft))
        assertNull(publicStory(draft.copy(feature = "surprise")))
        assertNull(publicStory(draft.copy(feature = "receipt")))
    }

    @Test fun privateChecklistRoundTripAndCountdown(): Unit {
        val plan = SurprisePlan("2027-01-01", setOf(0, 2))
        val change = plan.request("draft")
        assertEquals("save", change.action)
        assertEquals(0L, change.goalCents)
        assertEquals(0L, change.savedCents)
        assertEquals(plan, surprisePlan(change.note, 3))
        assertEquals(setOf(0), surprisePlan(change.note, 2).completed)
        assertEquals(SurprisePlan(), surprisePlan("旧备注", 3))
        assertEquals(2L, plan.remaining(LocalDate.of(2026, 12, 30)))
        assertEquals(0L, plan.remaining(LocalDate.of(2027, 1, 1)))
        assertNull(SurprisePlan("2027-02-29").remaining(LocalDate.of(2027, 1, 1)))
    }

    @Test fun rejectsInvalidCalendarDates(): Unit {
        assertNull(lifeDate("2026-02-29"))
        assertEquals(LocalDate.of(2028, 2, 29), lifeDate("2028-02-29"))
    }
}
