package com.anki.loomi.finance

import org.junit.Test
import org.junit.Assert.*
import com.anki.loomi.model.*
import java.time.*
class LedgerTest {
    /** 不允许把正在上传或已失败的凭证当作无凭证提交。 */
    @Test fun receiptStateGatesRecording() {
        assertTrue(State().canRecord)
        assertFalse(State(receipt = ReceiptPhase.Uploading).canRecord)
        assertFalse(State(receipt = ReceiptPhase.Failed).canRecord)
        assertTrue(State(receipt = ReceiptPhase.Ready, form = Form(receiptMediaId = "photo")).canRecord)
        assertFalse(State(saving = true).canRecord)
    }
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
    @Test fun transactionQuoteKeepsSnapshotFields() {
        val account = Account("a", name = "零花钱", currency = "CNY", ownerUserId = "me", poolType = "personal")
        val target = Account("b", name = "储蓄", currency = "CNY", ownerUserId = "me", poolType = "personal")
        val tx = Transaction(
            id = "t1", accountId = "a", toAccountId = "b", operatorId = "me", txType = "transfer",
            amountCents = 1234, category = " 转账 ", note = " 每月存钱 ", receiptMediaId = "receipt-1",
            occurredAt = 1797385000,
        )
        val quote = transactionQuote(tx, mapOf("a" to account, "b" to target))
        assertEquals("t1", quote.id)
        assertEquals("transfer", quote.txType)
        assertEquals("转账", quote.category)
        assertEquals("每月存钱", quote.note)
        assertEquals("CNY", quote.currency)
        assertEquals("零花钱", quote.accountName)
        assertEquals("储蓄", quote.toAccountName)
        assertEquals("receipt-1", quote.receiptMediaId)
    }
}
