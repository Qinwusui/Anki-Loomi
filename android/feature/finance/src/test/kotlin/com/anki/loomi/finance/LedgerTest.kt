package com.anki.loomi.finance

import org.junit.Test
import org.junit.Assert.*
import com.anki.loomi.model.*
import java.time.*
class LedgerTest {
    private val accounts = listOf(Account("a", ownerUserId = "me", poolType = "personal", currency = "CNY"),
        Account("b", ownerUserId = "partner", poolType = "personal", currency = "CNY"),
        Account("c", poolType = "shared", currency = "CNY"))
    @Test fun transfersGuardBothSides() {
        val state = State(accounts, form = Form(source = "a", target = "c", amount = "1.01", type = "transfer"))
        assertEquals(101L, state.request("me").amountCents)
        for (form in listOf(state.form.copy(target = "b"), state.form.copy(source = "b"), state.form.copy(target = "a"))) {
            assertThrows(IllegalArgumentException::class.java) { state.copy(form = form).request("me") }
        }
        assertThrows(ArithmeticException::class.java) { cents("1.123") }
    }
    @Test fun monthFiltersAndSplitExcludeTransfers() {
        val time = Instant.parse("2026-12-01T00:00:00Z").epochSecond
        val a = Transaction(accountId = "c", operatorId = "me", txType = "expense", amountCents = 1000,
            poolType = "shared", occurredAt = time)
        val rows = listOf(a, a.copy(operatorId = "partner", amountCents = 301), a.copy(txType = "income"),
            a.copy(txType = "transfer"), a.copy(occurredAt = time - 1))
        val result = summarize(rows, accounts, "me", YearMonth.of(2026,12), ZoneOffset.UTC).single()
        assertEquals(Summary("CNY", 1000, 1301, 349), result)
    }
}
