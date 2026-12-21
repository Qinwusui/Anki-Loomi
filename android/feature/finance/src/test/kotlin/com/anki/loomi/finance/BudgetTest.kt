package com.anki.loomi.finance

import com.anki.loomi.model.Account
import com.anki.loomi.model.Couple
import com.anki.loomi.model.Membership
import com.anki.loomi.model.Transaction
import com.anki.loomi.model.codec
import java.math.BigInteger
import java.time.LocalDate
import java.time.ZoneId
import org.junit.Assert.*
import org.junit.Test

/** 合成账本均以分计价，跨过两次月末，校验分类和总额各自的结转。 */
class BudgetTest {
    private val zone = ZoneId.of("Asia/Taipei")
    private val me = Membership("me", Couple("pair", status = "active"))
    private val mine = Account("m", "pair", "me", "personal", "现金", 0, "CNY")
    private val joint = mine.copy(id = "j", ownerUserId = null, poolType = "shared")
    private val scope = BudgetScope(false, "CNY")
    private val dec = LocalDate.parse("2023-12-29")
    private val feb = LocalDate.parse("2024-02-02")
    private val book = BudgetBook().update(scope, dec, 1, 1000, mapOf("餐饮" to 400))

    private fun row(id: String, amount: Long, date: LocalDate = dec, income: Boolean = false): Transaction =
        Transaction(id, "pair", "m", operatorId = "me", txType = if (income) "income" else "expense",
            amountCents = amount, category = "餐饮", note = "退款", occurredAt = date.atStartOfDay(zone).toEpochSecond())

    private fun ledger(vararg rows: Transaction): BudgetLedger = BudgetLedger(me,
        listOf(mine, joint, joint.copy(id = "j2"), mine.copy(id = "p", ownerUserId = "you"),
            mine.copy(id = "u", currency = "USD"), mine.copy(id = "o", coupleId = "another")), rows.toList(), zone)

    @Test fun travelUsesTripPaydayAndNeverIncludesPartnersBudget(): Unit {
        val plans = book.update(BudgetScope(true, "CNY"), dec, 31, 3000)
            .update(BudgetScope(false, "USD"), dec, 20, 10000)
        val options = travelBudgets(codec.encodeToString(plans), feb)
        assertEquals(3, options.map { it.ref }.distinct().size)
        assertTrue(options.any { "共同账 · CNY" in it.label && "2024-01-31" in it.label && "30.00" in it.label })
        assertTrue(options.any { "个人账 · USD" in it.label && "2024-01-20" in it.label })
        assertTrue(travelBudgets(null, feb).isEmpty())
        assertTrue(travelBudgets(codec.encodeToString(plans), dec.minusMonths(2)).isEmpty())
    }

    @Test fun paydayClampsEachMonthAndDoesNotDrift(): Unit {
        assertEquals(LocalDate.parse("2024-01-31"), budgetStart(LocalDate.parse("2024-02-28"), 31))
        assertEquals(LocalDate.parse("2024-02-29"), budgetStart(LocalDate.parse("2024-03-30"), 31))
        assertEquals(LocalDate.parse("2023-02-28"), budgetStart(LocalDate.parse("2023-02-28"), 31))
        assertEquals(LocalDate.parse("2023-12-31"), budgetStart(LocalDate.parse("2024-01-01"), 31))
    }

    @Test fun netConsumptionExcludesOtherPairsTransfersPrincipalAndPartner(): Unit {
        val ledger = ledger(row("e", 100), row("r", 100, income = true), row("a", 100).copy(accountId = "p"),
            row("b", 100).copy(coupleId = "other"), row("c", 100).copy(accountId = "o"),
            row("d", 100).copy(txType = "transfer"), row("f", 100).copy(category = "opening"),
            row("g", 100).copy(category = "分摊结清"), row("h", 100).copy(category = "还款本金"),
            row("i", 50).copy(accountId = "j"), row("k", 30).copy(accountId = "j2", operatorId = "you"),
            row("l", 250).copy(accountId = "u"))
        val usd = BudgetScope(false, "USD")
        val shared = BudgetScope(true, "CNY")
        val report = ledger.evaluate(book.update(shared, dec, 1, 100).update(usd, dec, 1, 100), dec)
        assertEquals("100", report.cards.getValue(scope).lines.first().spent.toString())
        assertEquals("80", report.cards.getValue(shared).lines.single().spent.toString())
        assertEquals("250", report.cards.getValue(usd).lines.single().spent.toString())
        assertEquals(3, report.cards.size)
    }

    @Test fun historicalRefundChangesCarryWithoutDoubleCountingOrChangingCashFlow(): Unit {
        val ledger = ledger(row("e", 650), row("r", 200, feb, true), row("r2", 150, feb, true),
            row("r3", 400, feb, true), row("today", 100, feb))
        val before = ledger.evaluate(book, feb).cards.getValue(scope).lines
        assertEquals(listOf("1350", "150"), before.map { it.carry.toString() })
        assertEquals("-250", ledger.evaluate(book, feb.minusMonths(1)).cards.getValue(scope).lines.last().carry.toString())
        val links = ledger.link(book, "r", "e").let { ledger.link(it, "r2", "e") }
        assertThrows(IllegalArgumentException::class.java) { ledger.link(links, "r3", "e") }
        assertThrows(IllegalArgumentException::class.java) { ledger.link(links, "r", "e") }
        assertThrows(IllegalArgumentException::class.java) { ledger.link(book, "r", "today") }
        val after = ledger.evaluate(links, feb).cards.getValue(scope).lines
        assertEquals(listOf("1700", "500"), after.map { it.carry.toString() })
        assertEquals(listOf("2600", "800"), after.map { it.remaining.toString() })
        assertEquals("350", after.first().carryRefund.toString())
        assertEquals("650", ledger.evaluate(links, dec).cards.getValue(scope).lines.first().spent.toString())
        assertEquals("1500", ledger.evaluate(links.unlink("r"), feb).cards.getValue(scope).lines.first().carry.toString())
        assertTrue(ledger(row("e", 650)).evaluate(links, feb).updated.refunds.isEmpty())
    }

    @Test fun scopeCurrencyAndChronologyMustMatchForPartialRefund(): Unit {
        val ledger = ledger(row("e", 500, feb), row("old", 1, dec, true),
            row("foreign", 1, feb, true).copy(accountId = "u"), row("joint", 1, feb, true).copy(accountId = "j"))
        for (id in listOf("old", "foreign", "joint", "missing")) {
            assertThrows(IllegalArgumentException::class.java) { ledger.link(book, id, "e") }
        }
    }

    @Test fun alertsPersistThroughRestartReentryAndRefundButRenewNextPeriod(): Unit {
        val at80 = ledger(row("e", 800)).evaluate(book, dec)
        assertEquals(listOf(80, 80, 100), at80.fresh.map { it.percent }.sorted())
        assertTrue(at80.updated.notified.isEmpty())
        val restored = codec.decodeFromString<BudgetBook>(at80.updated.delivered(at80.fresh).snapshot(me.key).payload)
        val ledger = ledger(row("e", 800), row("r", 600, income = true), row("next", 200))
        val refunded = ledger.evaluate(ledger.link(restored, "r", "e"), dec)
        assertTrue(refunded.fresh.isEmpty())
        val reentered = ledger.evaluate(refunded.updated.unlink("r"), dec)
        assertEquals(100, reentered.fresh.single().percent)
        assertTrue(ledger.evaluate(reentered.updated.delivered(reentered.fresh), dec).fresh.isEmpty())
        val next = ledger(row("e", 1000), row("feb", 1600, feb)).evaluate(reentered.updated, feb)
        assertEquals(80, next.fresh.single { it.category.isEmpty() }.percent)
    }

    @Test fun limitsAreEffectiveFromThisPeriodAndTotalsUseExactArithmetic(): Unit {
        val changed = book.update(scope, feb, 1, 2000)
        assertEquals("4000", ledger().evaluate(changed, feb).cards.getValue(scope).lines.single().remaining.toString())
        val max = book.update(scope, dec, 1, Long.MAX_VALUE)
        val left = ledger(row("a", Long.MAX_VALUE), row("b", Long.MAX_VALUE)).evaluate(max, dec)
        assertEquals(BigInteger.valueOf(-Long.MAX_VALUE), left.cards.getValue(scope).lines.single().remaining)
        assertEquals("27670116110564327421", ledger().evaluate(max, feb).cards.getValue(scope).lines.single().remaining.toString())
    }
}
