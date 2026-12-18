package com.anki.loomi.decision

import com.anki.loomi.model.*
import kotlinx.serialization.encodeToString
import org.junit.Assert.*
import org.junit.Test

class DecisionTest {
    private val current = DecisionRound("id", 1, "晚餐", listOf("面","饭"), "invite", -1, false, false, false, "", 1)

    /** 只收集需要本人处理的邀请与选择冲突。 */
    @Test fun waitingForPartnerDoesNotCreateAction() {
        assertEquals("填写我的偏好", current.pendingAction())
        val voted = current.copy(mine = DecisionVote())
        assertNull(voted.pendingAction())
        val conflict = voted.copy(other_submitted = true)
        assertEquals("调整选择", conflict.pendingAction())
        assertNull(conflict.copy(confirmed = true).pendingAction())
        assertNull(current.copy(done = true).pendingAction())
    }

    @Test fun confirmationExplainsSharingOnlyOnSupportedServers() {
        val legacy = codec.decodeFromString<DecisionSnapshot>("""{"available":true}""")
        assertFalse(legacy.auto_card)
        assertTrue(legacy.confirmationNotice().contains("暂不支持"))
        val supported = legacy.copy(auto_card = true)
        assertTrue(supported.confirmationNotice().contains("最终已选项"))
        assertFalse(supported.copy(available = false).confirmationNotice().contains("Google"))
    }

    @Test fun partnerUpdateKeepsDraftButReplacementDoesNot() {
        val draft = DecisionVote(listOf(3,0), note = "热的")
        val state = Screen(DecisionSnapshot(current), Page.Current, vote = draft)
        val reply = state.receive(DecisionSnapshot(current.copy(version = 2, other_submitted = true)), null)
        assertEquals(draft, reply.vote)
        val replaced = reply.receive(DecisionSnapshot(current.copy(id = "new")), null)
        assertEquals(Page.Closed, replaced.page)
        assertEquals(DecisionVote(listOf(1,1)), replaced.vote)
    }

    @Test fun noMatchAndConsentReset() {
        val vote = DecisionVote(listOf(0,0), consent = true)
        val r = current.copy(mine = vote, other_submitted = true)
        assertEquals("调整选择", r.actionLabel())
        val s = Screen(DecisionSnapshot(r), vote = vote)
        assertFalse(s.receive(DecisionSnapshot(current,available = true), "revise").vote.consent)
    }

    @Test fun demoMatchesServerAndRejectsVetoes() {
        val scores = dinnerResult(listOf(2,3,1,2), listOf(3,1,2,0))
        assertEquals(listOf(84,64,60), scores.map { it.score })
        assertTrue(dinnerResult(listOf(0,2),listOf(1,0)).isEmpty())
    }

    @Test fun encodedCommandDoesNotIncludeUnrelatedVote() {
        val cmd = DecisionRequest("pair", "confirm", "id", 3, index = 0)
        val raw = codec.encodeToString(cmd)
        assertFalse(raw.contains("vote"))
        assertEquals(cmd, codec.decodeFromString<DecisionRequest>(raw))
    }
}
