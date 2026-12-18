package com.anki.loomi.finance

import com.anki.loomi.database.Snapshot
import com.anki.loomi.model.*
import com.anki.loomi.sync.ChatBills
import com.anki.loomi.sync.CreationDraft
import com.anki.loomi.sync.CreationTarget

/** 行号为零的单笔草稿直接使用批次号，其他行保留位置。 */
internal val BillLine.chatTarget: String get() = if (index == 0) batch else "$batch/$index"

/** 手动核对的聊天账单沿用导入账本。新批次留在本人本机，由导入页核对后提交。 */
object ChatBillAdapter : ChatBills {
    /** 只投影本人的可写账户和实际收支。已提交的聊天批次继续按原编号定位最新流水。 */
    override fun entries(owner: Membership, accounts: List<Account>, live: List<Transaction>,
        journal: List<String>): List<CreationTarget.Bill> {
        val allowed = accounts.filter { it.canImport(owner) }.associateBy { it.id }
        val valid = live.filter { it.coupleId == owner.pair.id && it.operatorId == owner.uid &&
            it.accountId in allowed && it.txType in setOf("income", "expense") && it.id.isNotBlank() }
        val byId = valid.associateBy { it.id }
        val result = mutableListOf<CreationTarget.Bill>()
        fun posted(tx: Transaction, id: String, batch: String?) {
            result.add(CreationTarget.Bill(id, tx.note, allowed.getValue(tx.accountId), tx.amountCents, tx.txType,
                tx.category, tx.occurredAt, Stage.Saved.label, batch, tx.id))
        }
        for (tx in valid) posted(tx, "tx/${tx.id}", null)
        for (payload in journal) {
            val line = codec.decodeFromString<BillLine>(payload)
            val account = allowed[line.account] ?: continue
            val bill = line.bill
            if (line.reconciled || line.existing || line.stage in setOf(Stage.Skipped, Stage.Removed)) continue
            val id = line.chatTarget
            if (line.stage == Stage.Saved) {
                byId[line.transaction?.id]?.let { posted(it, id, line.batch) }
            } else {
                result.add(CreationTarget.Bill(id, bill.merchant, account, bill.amount, bill.kind,
                    bill.category, bill.seconds, line.stage.label, line.batch))
            }
        }
        return result
    }

    /** 拒绝无效金额、跨配对或非本人授权的账户。 */
    override fun create(owner: Membership, draft: CreationDraft.Bill, batch: String): Snapshot {
        require(draft.type in setOf("income", "expense") && draft.amount in 1..99_999_999_999_999L &&
            draft.seconds in 1..253402300799 && draft.title.isNotBlank() && draft.title.length <= 80 &&
            draft.category.isNotBlank() && draft.category.length <= 100)
        val bill = Bill("聊天", draft.title, draft.seconds.ledgerTime(), draft.seconds,
            if (draft.type == "income") "收入" else "支出", draft.amount, draft.category,
            "本人确认", "", selected = true)
        return newBatch(batch, now(), listOf(bill), draft.account, owner).single().snapshot(owner.key)
    }
}
