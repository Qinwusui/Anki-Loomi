package com.anki.loomi.finance

import com.anki.loomi.model.*
import java.time.LocalDate
import kotlinx.serialization.json.Json
import org.junit.Assert.*
import org.junit.Test

/** 账本迁移不得放宽账户权限、覆盖已有预算或重新激活不确定操作。 */
class LedgerBackupTest {
    private val owner = Membership("me", Couple("pair", status = "active"))
    private val account = Account("own", "pair", "me", "personal", "个人", 0, "CNY")
    private val bill = Bill("微信", "商家", "2026-01-01", 1000, "支出", 100,
        "生活", "完成", "digest", selected = true)
    private val line = BillLine("batch", 20, 0, bill, account.id)
    private val budgets = BudgetBook(refunds = mapOf("secret" to "tx"))
        .update(BudgetScope(false, "CNY"), LocalDate.of(2026, 1, 1), 2, 300)

    @Test fun rejectsActionsBeforeWritingAndKeepsNewerLocal(): Unit {
        val unsafe = listOf(line.copy(stage = Stage.Uncertain), line.copy(existing = true),
            line.copy(reconciled = true), line.copy(bill = bill.copy(source = "聊天")), line.copy(stage = Stage.Saved))
        val data = LedgerBackup.capture(owner, listOf(account), codec.encodeToString(budgets),
            (unsafe + line).map { codec.encodeToString(it) }, emptySet())
        assertEquals(2, data.size)
        val encoded = Json.encodeToString(data)
        assertFalse(encoded.contains("secret"))
        val decoded = Json.decodeFromString<LedgerBackup>(encoded)
        val restored = decoded.restore(owner, listOf(account), emptyList(), null, emptyList(), emptySet())
        assertEquals(2, restored.count)
        assertEquals(listOf("budgets", "bill-import/batch/0"), restored.rows.map { it.section })
        assertEquals(0, decoded.restore(owner, listOf(account), emptyList(), codec.encodeToString(budgets),
            listOf(codec.encodeToString(line)), emptySet()).count)
        assertEquals(0, decoded.restore(owner, listOf(account.copy(ownerUserId = "other")),
            emptyList(), null, emptyList(), emptySet()).count)
        assertEquals(1, decoded.restore(owner, listOf(account), emptyList(), null, emptyList(), setOf("batch")).count)
    }
}
