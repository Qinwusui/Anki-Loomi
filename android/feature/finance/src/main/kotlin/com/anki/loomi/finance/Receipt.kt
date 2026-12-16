package com.anki.loomi.finance

import androidx.compose.runtime.Immutable
import com.anki.loomi.model.Account
import com.anki.loomi.model.Transaction
import com.anki.loomi.model.TransactionInput
import com.anki.loomi.model.editableBy
import java.time.DateTimeException
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId

/** 可编辑的单笔识别结果。账户必须由用户指定，取消勾选后不提交。 */
@Immutable
data class ReceiptRow(
    val amount: String, val currency: String, val kind: String, val date: String,
    val category: String, val note: String, val accountId: String = "", val selected: Boolean = true,
)

/** 所有勾选行都通过校验才生成 entries，提示行号沿用原始下标。 */
@Immutable
internal data class ReceiptReview(
    val entries: List<TransactionInput>, val duplicates: Set<Int>, val invalid: Set<Int>,
)

private val decimalAmount = Regex("""[0-9]{1,12}(?:\.[0-9]{1,2})?""")

/** 在移位前排除指数表示法、负数和不足一分的小数，避免隐式舍入。 */
fun parseReceiptCents(text: String): Long? =
    if (decimalAmount.matches(text.trim())) cents(text.trim()) else null

/** 同账户、同日、同方向及同金额只提示，不武断删除同额消费。 */
private data class ReceiptKey(val id: String, val date: LocalDate, val kind: String, val cents: Long)

/** 历史索引按账本所在的本地日期计算，避免跨 UTC 零点漏报。 */
internal class ReceiptHistory(history: List<Transaction>, zone: ZoneId) {
    private val existing = history.mapTo(mutableSetOf()) {
        ReceiptKey(it.accountId, Instant.ofEpochSecond(it.occurredAt).atZone(zone).toLocalDate(), it.txType, it.amountCents)
    }

    fun contains(id: String, date: LocalDate, kind: String, cents: Long): Boolean =
        ReceiptKey(id, date, kind, cents) in existing
}

/** 根据实时账户权限与币种复核，不信任模型返回的账户或收支方向。 */
internal fun reviewReceipts(
    rows: List<ReceiptRow>, accounts: List<Account>, uid: String, history: ReceiptHistory, zone: ZoneId,
): ReceiptReview {
    val entries = mutableListOf<TransactionInput>()
    val duplicates = mutableSetOf<Int>()
    val invalid = mutableSetOf<Int>()
    val first = mutableMapOf<ReceiptKey, Int>()
    rows.forEachIndexed { index, row ->
        if (!row.selected) return@forEachIndexed
        val account = accounts.find { it.id == row.accountId && it.editableBy(uid) }
        val amount = parseReceiptCents(row.amount)
        val day = try { LocalDate.parse(row.date.trim()) } catch (_: DateTimeException) { null }
        if (account == null || account.currency != row.currency || amount == null || amount <= 0 ||
            row.category.codePointCount(0, row.category.length) > 100 || row.note.codePointCount(0, row.note.length) > 2000 ||
            day == null || day.year !in 1970..9999 || day.atStartOfDay(zone).toEpochSecond() <= 0 || row.kind !in listOf("income", "expense")) {
            invalid += index
            return@forEachIndexed
        }
        val key = ReceiptKey(account.id, day, row.kind, amount)
        if (history.contains(account.id, day, row.kind, amount)) duplicates += index
        first.putIfAbsent(key, index)?.let { previous ->
            duplicates += previous
            duplicates += index
        }
        entries += TransactionInput(accountId = account.id, txType = row.kind, amountCents = amount,
            occurredAt = day.atStartOfDay(zone).toEpochSecond(), category = row.category.trim(), note = row.note.trim())
    }
    return ReceiptReview(if (invalid.isEmpty()) entries else emptyList(), duplicates, invalid)
}
