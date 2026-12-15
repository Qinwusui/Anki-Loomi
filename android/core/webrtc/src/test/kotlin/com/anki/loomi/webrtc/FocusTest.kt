package com.anki.loomi.webrtc

import org.junit.Test
import org.junit.Assert.*
import com.anki.loomi.model.*
class FocusTest {
    @Test fun onlyExplicitUrgencyPiercesFocus() {
        assertFalse(allowed(true, false))
        assertTrue(allowed(true, true))
        assertTrue(allowed(false, false))
    }
}
