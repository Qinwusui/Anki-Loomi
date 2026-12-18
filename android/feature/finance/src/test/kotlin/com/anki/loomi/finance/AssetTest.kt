package com.anki.loomi.finance

import com.anki.loomi.model.*
import java.math.BigInteger
import org.junit.Assert.*
import org.junit.Test

/** 账本余额已带符号，分红和已实现收益不能加到市值上。 */
class AssetTest {
    private val bank = Account("a", "pair", "me", "personal", "储蓄", 5000, "USD")
    private val buy = AssetEntry("buy", AssetAction.Buy, instrument = Instrument.Fund, name = "组合",
        units = 30000, amount = 1000, fee = 1, date = "2026-12-01")
    private val sale = buy.copy(id = "sell", action = AssetAction.Sell, units = 10000, amount = 400, fee = 3)
    private val value = buy.copy(id = "value", action = AssetAction.Value, units = 0, amount = 750, fee = 0)
    private val dividend = value.copy(id = "dividend", action = AssetAction.Dividend, amount = 20)

    @Test fun signedBalancesAndOnlyLatestExternalMarketCount(): Unit {
        val credit = bank.copy(id = "b", balanceCents = -2000)
        val cash = bank.copy(id = "c", currency = "CNY", balanceCents = 400)
        val books = mapOf("a" to listOf(buy, sale, dividend, value),
            "b" to listOf(AssetEntry("kind", AssetAction.Classify, kind = AccountKind.Credit)))
        val report = assetReport(listOf(bank, credit, cash), books)
        val position = report.positions.getValue("a").single()
        assertEquals("667", position.cost.toString())
        assertEquals("83", position.realized.toString())
        assertEquals("83", position.unrealized.toString())
        assertEquals("3750", report.totals.getValue("USD").net.toString())
        assertEquals("-2000", report.totals.getValue("USD").balances[AccountKind.Credit].toString())
        assertEquals("400", report.totals.getValue("CNY").net.toString())
        val paid = assetReport(listOf(bank.copy(balanceCents = 3000), credit.copy(balanceCents = 0)), books)
        assertEquals(report.totals["USD"]?.net, paid.totals["USD"]?.net)
    }

    @Test fun quantityChangeInvalidatesValuationAndFullSaleReleasesAllCost(): Unit {
        fun calculate(vararg entries: AssetEntry): AssetReport =
            assetReport(listOf(bank), mapOf(bank.id to entries.toList()))
        assertNull(calculate(buy, value, sale).totals["USD"]?.net)
        val closed = calculate(buy, sale, sale.copy(id = "last", units = 20000))
        assertEquals("-207", closed.positions.getValue("a").single().realized.toString())
        assertEquals(BigInteger.ZERO, closed.positions.getValue("a").single().cost)
        assertEquals("5000", closed.totals["USD"]?.net.toString())
        for (bad in listOf(sale.copy(units = 30001), sale.copy(date = "2026-11-30"),
            value.copy(date = "2026-02-29"), buy.copy(id = "extra", units = Long.MAX_VALUE), buy)) {
            assertThrows(IllegalArgumentException::class.java) { calculate(buy, bad) }
        }
    }

    @Test fun exactInputAndTotalsAboveLongMax(): Unit {
        val form = AssetForm("a", AssetAction.Buy, name = "A", units = "0.0001",
            amount = "1.23", date = "2026-12-03")
        assertEquals(1L, form.entry().units)
        assertEquals(123L, form.entry().amount)
        listOf(form.copy(units = "0.00001"), form.copy(amount = "1e9"), form.copy(amount = "1.239"),
            form.copy(amount = "92233720368547758.08")).forEach {
            assertThrows(IllegalArgumentException::class.java) { it.entry() }
        }
        val large = bank.copy(balanceCents = Long.MAX_VALUE)
        val report = assetReport(listOf(large, large.copy(id = "b")), emptyMap())
        assertEquals("18446744073709551614", report.totals["USD"]?.net.toString())
    }
}
