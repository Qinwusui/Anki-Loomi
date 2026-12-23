package com.anki.loomi.finance

import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.anki.loomi.designsystem.*
import com.anki.loomi.model.Account
import com.anki.loomi.model.Transaction
import com.anki.loomi.model.TransactionInput
import com.anki.loomi.model.editableBy
import java.time.ZoneId

/** 整批核对，一次交给 [onConfirm]。不持久化未确认的个人收支。 */
@Composable
fun ReceiptEditor(
    initial: List<ReceiptRow>, accounts: List<Account>, history: List<Transaction>, uid: String,
    busy: Boolean, onConfirm: (List<TransactionInput>) -> Unit,
): Unit {
    val eligible = remember(accounts, uid) { accounts.filter { it.editableBy(uid) } }
    val zone = remember { ZoneId.systemDefault() }
    val index = remember(history, zone) { ReceiptHistory(history, zone) }
    var rows by remember(initial, uid) { mutableStateOf(initial) }
    val review = remember(rows, eligible, index) { reviewReceipts(rows, eligible, uid, index, zone) }
    var acknowledged by remember(rows, review) { mutableStateOf(false) }
    Heading("核对收支 · ${rows.size} 笔")
    Muted("请逐笔选择账户。入账后，双方都能看到账本中的流水。")
    if (eligible.isEmpty()) Muted("请先到账本创建个人或共同账户，再从草稿回来核对。")
    rows.forEachIndexed { i, row ->
        GlassCard("第 ${i + 1} 笔", "receipt.row.$i") {
            fun edit(value: ReceiptRow): Unit {
                if (!busy) rows = rows.mapIndexed { k, old -> if (i == k) value else old }
            }
            FluentChip(if (row.selected) "跳过这笔" else "恢复这笔", !row.selected,
                onClick = { edit(row.copy(selected = !row.selected)) }, tag = "receipt.toggle.$i", enabled = !busy)
            if (!row.selected) return@GlassCard
            Actions {
                FluentChip("支出", row.kind != "income", onClick = { edit(row.copy(kind = "expense")) },
                    tag = "receipt.expense.$i", enabled = !busy)
                FluentChip("收入", row.kind == "income", onClick = { edit(row.copy(kind = "income")) },
                    tag = "receipt.income.$i", enabled = !busy)
            }
            Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                FluentInput("金额 · ${row.currency}", row.amount, Modifier.weight(1f).testTag("receipt.amount.$i")) {
                    edit(row.copy(amount = it))
                }
            }
            FluentInput("交易时间 YYYY-MM-DD HH:mm:ss", row.date, Modifier.testTag("receipt.date.$i")) {
                edit(row.copy(date = it))
            }
            FluentInput("分类", row.category, Modifier.testTag("receipt.category.$i")) { edit(row.copy(category = it)) }
            FluentInput("商家与备注", row.note, Modifier.testTag("receipt.note.$i")) { edit(row.copy(note = it)) }
            val choices = remember(eligible, row.currency) { eligible.filter { it.currency == row.currency } }
            if (choices.isEmpty()) Muted("缺少 ${row.currency} 账户，请跳过或创建同币种账户。")
            Actions {
                choices.forEach { a ->
                    val pool = if (a.poolType == "shared") "共同" else "个人"
                    FluentChip("$pool · ${a.name}", row.accountId == a.id,
                        onClick = { edit(row.copy(accountId = a.id)) }, tag = "receipt.account.$i.${a.id}", enabled = !busy)
                }
            }
            if (i in review.invalid) Muted("请检查金额、日期时间和账户。分类限 100 字，备注限 2000 字。")
            if (i in review.duplicates) PillBadge("疑似重复 · 同日同账户同额", Tone.Warning)
        }
    }
    if (review.duplicates.isNotEmpty()) {
        FluentChip("确认保留疑似重复项", acknowledged, onClick = { acknowledged = !acknowledged },
            tag = "receipt.duplicates", enabled = !busy)
    }
    FluentButton("确认入账 ${review.entries.size} 笔", ButtonStyle.Primary, Modifier.testTag("receipt.confirm"),
        enabled = !busy && review.entries.isNotEmpty() && (review.duplicates.isEmpty() || acknowledged)) {
        onConfirm(review.entries)
    }
}

/** 展示账户选择与逐笔校对状态。 */
@Preview
@Composable
private fun ReceiptPreview(): Unit {
    FluentGlassTheme {
        Column {
            ReceiptEditor(listOf(ReceiptRow("33.80", "CNY", "expense", "2026-12-17 08:30:00", "餐饮", "早餐")),
                listOf(Account("shared", poolType = "shared", currency = "CNY", name = "生活费")),
                emptyList(), "me", false) {}
        }
    }
}
