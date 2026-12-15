package com.anki.loomi.finance

import com.anki.loomi.model.Account
import org.junit.Assert.assertEquals
import org.junit.Test

class BalanceTest {
    @Test fun totalsKeepCurrenciesSeparate() {
        val rows = listOf(Account(currency = "CNY", balanceCents = 199),
            Account(currency = "USD", balanceCents = 490), Account(currency = "CNY", balanceCents = 21))
        assertEquals(mapOf("CNY" to 220L, "USD" to 490L), balances(rows))
    }
}
