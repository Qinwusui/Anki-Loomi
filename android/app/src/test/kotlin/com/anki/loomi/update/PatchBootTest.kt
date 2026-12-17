package com.anki.loomi.update

import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class PatchBootTest {
    @Test fun onlyQuarantineAfterTwoUnhealthyStartsOfSamePatch() {
        assertFalse(PatchBoot.quarantine("a", "a", 1))
        assertFalse(PatchBoot.quarantine("b", "a", 2))
        assertFalse(PatchBoot.quarantine("", "", 5))
        assertTrue(PatchBoot.quarantine("a", "a", 2))
    }
}
