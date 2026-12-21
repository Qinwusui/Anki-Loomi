package com.anki.loomi.sync

import com.anki.loomi.model.Account
import org.junit.Assert.assertEquals
import org.junit.Test

/** 既有流水与导入批次是同一笔时只展示一项，原有两种编号仍能打开。 */
class ChatCreationBookTest {
    @Test fun onePostedTransactionHasOneChoiceAndTwoStableReferences(): Unit {
        val account = Account("account", "pair", "me", "personal", "银行卡", currency = "CNY")
        val draft = CreationDraft.Bill("牛奶", account, 450, "expense", "食品", 1800000000)
        val posted = CreationTarget.Bill("tx/txn", "牛奶", account, 450, "expense", "食品",
            1800000000, "已同步", transaction = "txn")
        val imported = posted.copy(id = "batch", batch = "batch")
        val different = posted.copy(id = "tx/other", transaction = "other")
        val book = CreationBook("", 0, listOf(account), listOf(posted, imported, different),
            mapOf(CreationKind.Bill to "batch"))
        assertEquals(listOf("txn", "other"), book.duplicates(draft).map { (it as CreationTarget.Bill).transaction })
        assertEquals(imported, book.linked(CreationKind.Bill))
        assertEquals(posted, book.copy(links = mapOf(CreationKind.Bill to "tx/txn")).linked(CreationKind.Bill))
    }
}
