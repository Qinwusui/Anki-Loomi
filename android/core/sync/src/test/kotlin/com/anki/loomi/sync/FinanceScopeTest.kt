package com.anki.loomi.sync

import com.anki.loomi.model.Couple
import com.anki.loomi.model.Membership
import org.junit.Assert.*
import org.junit.Test

/** 只信任服务器已确认的配对状态，暂时无会话或未知状态不清档。 */
class FinanceScopeTest {
    private val pair = Membership("me", Couple("pair", status = "active"))

    @Test fun pendingOrArchivedClearsOldFinanceButLoadingAndLogoutDoNot() {
        assertNull(Membership().financeRetention())
        assertNull(Membership("me").financeRetention())
        assertEquals("", Membership("me").financeRetention(confirmedAbsent = true))
        assertNull(pair.copy(pair = Couple(status = "loading")).financeRetention())
        assertNull(pair.copy(pair = Couple(status = "active")).financeRetention())
        assertEquals("me/pair", pair.financeRetention())
        assertEquals("me/pair", pair.copy(pair = pair.pair.copy(status = "cooling_off")).financeRetention())
        assertEquals("", pair.copy(pair = Couple("new", status = "pending")).financeRetention())
        assertEquals("", pair.copy(pair = Couple("pair", status = "archived")).financeRetention())
    }

    @Test fun lateFinanceResponsesCannotWriteAfterPairChange() {
        assertTrue(pair.acceptsFinance("me/pair"))
        assertFalse(pair.acceptsFinance("me/before"))
        assertFalse(pair.acceptsFinance("other/pair"))
        assertFalse(pair.copy(pair = Couple()).acceptsFinance("me/pair"))
        assertFalse(Membership().acceptsFinance("/"))
    }
}
