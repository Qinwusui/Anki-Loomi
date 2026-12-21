package com.anki.loomi.finance

import androidx.compose.runtime.Immutable
import com.anki.loomi.model.Membership
import java.time.Instant
import java.time.YearMonth
import java.time.ZoneId

/** 保留已全退的行供本人解除地点，统计只计净额。 */
@Immutable
internal data class HeatRow(
    val id: String, val day: Int, val category: String, val account: String, val net: Long,
    val time: String, val place: String?,
)

/** 所有值均为同一账户币种的分数，空白日期也可点选。 */
@Immutable
internal data class HeatChart(
    val days: List<Long>, val categories: Map<String, Long>, val previous: Map<String, Long>,
    val places: Map<String?, Long>, val rows: List<HeatRow>,
) {
    val peak: Long = days.maxOrNull() ?: 0L
    val total: Long = days.fold(0L, Math::addExact)
    val byDay: Map<Int, List<HeatRow>> = rows.groupBy { it.day }
}

/** 以原单的本地日历日为准，使用已经补差的账本和预算核实过的退款，不截断分类。 */
internal fun heatCharts(member: Membership, ledger: State, returned: Map<String, Long>,
    labels: Map<String, String>, zone: ZoneId): Map<String, HeatChart> {
    require(ledger.ledgerKey == member.key)
    val accounts = ledger.accounts.filter { it.coupleId == member.pair.id && it.currency.isNotBlank() }
    val byId = accounts.associateBy { it.id }
    val current = mutableMapOf<String, MutableList<HeatRow>>()
    val past = mutableMapOf<String, MutableMap<String, Long>>()
    val previous = ledger.month.minusMonths(1)
    for (tx in ledger.transactions) {
        val account = byId[tx.accountId] ?: continue
        val category = tx.category.trim().ifBlank { "其他" }
        if (tx.coupleId != member.pair.id || tx.txType != "expense" || category in nonConsumption) continue
        val at = Instant.ofEpochSecond(tx.occurredAt).atZone(zone)
        val net = tx.amountCents - (returned[tx.id] ?: 0L)
        val month = YearMonth.from(at)
        if (month == previous && net > 0L) {
            val totals = past.getOrPut(account.currency) { mutableMapOf() }
            totals[category] = Math.addExact(totals[category] ?: 0L, net)
        } else if (month == ledger.month) {
            current.getOrPut(account.currency) { mutableListOf() }.add(
                HeatRow(tx.id, at.dayOfMonth, category, account.name, net,
                    at.toLocalTime().withSecond(0).toString(), labels[tx.id]))
        }
    }
    return accounts.map { it.currency }.distinct().sorted().associateWith { currency ->
        val rows = current[currency].orEmpty()
        val days = MutableList(ledger.month.lengthOfMonth()) { 0L }
        val categories = mutableMapOf<String, Long>()
        val places = mutableMapOf<String?, Long>()
        for (row in rows) {
            if (row.net <= 0) continue
            days[row.day - 1] = Math.addExact(days[row.day - 1], row.net)
            categories[row.category] = Math.addExact(categories[row.category] ?: 0L, row.net)
            places[row.place] = Math.addExact(places[row.place] ?: 0L, row.net)
        }
        HeatChart(days, categories, past[currency].orEmpty(), places, rows)
    }
}
