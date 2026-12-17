package com.anki.loomi.finance

import com.anki.loomi.model.Account
import com.anki.loomi.model.Transaction
import java.time.ZoneOffset
import java.time.Instant
import org.junit.Assert.*
import org.junit.Test

/** 以分为单位提交，账户权限和币种必须逐笔校验。 */
class ReceiptTest {
    private val mine = Account("m", ownerUserId = "self", poolType = "personal", currency = "CNY")
    private val shared = Account("s", poolType = "shared", currency = "CNY")
    private val accounts = listOf(mine, shared, mine.copy(id = "p", ownerUserId = "partner"))
    private val row = ReceiptRow("12.34", "CNY", "expense", "2026-05-20 08:30:00", "餐费", "午饭", "m")
    private val zone = ZoneOffset.ofHours(8)
    private fun checkRows(vararg rows: ReceiptRow, history: List<Transaction> = emptyList()): ReceiptReview =
        reviewReceipts(rows.toList(), accounts, "self", ReceiptHistory(history, zone), zone)

    @Test fun validatesWholeBatchBeforeWriting(): Unit {
        val result = checkRows(row, row.copy(accountId = "s", kind = "income"))
        assertEquals(listOf("m","s"), result.entries.map { it.accountId })
        assertEquals(1234L, result.entries.first().amountCents)
        assertTrue(result.duplicates.isEmpty())
        for (bad in listOf(row.copy(accountId = "p"), row.copy(amount = "0"), row.copy(amount = "1.001"),
            row.copy(amount = "1000000000000"), row.copy(category = "字".repeat(101)),
            row.copy(note = "字".repeat(2001)), row.copy(kind = "transfer"), row.copy(currency = "USD"), row.copy(date = "2026-02-30 08:30:00"))) {
            assertTrue(checkRows(row, bad).entries.isEmpty())
        }
    }

    @Test fun warnsOnSameLocalDayInBothHistoryAndCurrentBatch(): Unit {
        val prior = checkRows(row).entries.single()
        val history = listOf(Transaction(accountId = "m", txType = "expense", amountCents = 1234,
            occurredAt = prior.occurredAt + 60))
        assertEquals(setOf(0), checkRows(row, history = history).duplicates)
        assertEquals(setOf(0,1), checkRows(row, row).duplicates)
        assertTrue(checkRows(row.copy(date = "2026-05-21 08:30:00"), history = history).duplicates.isEmpty())
    }

    /** 智能记账按本地秒提交，不影响按自然日判断重复。 */
    @Test fun receiptUsesLocalSeconds(): Unit {
        val item = row.copy(date = "2026-05-20 20:38:27")
        val stamp = checkRows(item).entries.single().occurredAt
        assertEquals(Instant.parse("2026-05-20T12:38:27Z").epochSecond, stamp)
        assertEquals(setOf(0, 1), checkRows(item, row.copy(date = "2026-05-20 09:10:11")).duplicates)
        assertTrue(checkRows(row.copy(date = "2026-05-20 23:60:00")).entries.isEmpty())
    }
}
