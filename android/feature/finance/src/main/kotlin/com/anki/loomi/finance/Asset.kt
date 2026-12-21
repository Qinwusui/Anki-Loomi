package com.anki.loomi.finance

import androidx.compose.runtime.Immutable
import com.anki.loomi.model.*
import java.math.BigInteger
import java.math.BigInteger.ZERO
import java.time.LocalDate
import java.time.format.DateTimeParseException
import java.util.UUID

/** 金额和数量严格校验精度，不接受指数、隐式舍入或超出协议的值。 */
internal fun exactNumber(input: String, places: Int): Long {
    require(input.matches(Regex("[0-9]{1,19}(\\.[0-9]{1,$places})?")))
    val scaled = input.toBigDecimal().movePointRight(places)
    require(scaled <= Long.MAX_VALUE.toBigDecimal())
    return scaled.longValueExact()
}

/** 手动交易只登记账外持仓，成交总额和费用分开输入。 */
@Immutable
internal data class AssetForm(
    val account: String, val action: AssetAction, val instrument: Instrument = Instrument.Stock,
    val name: String = "", val amount: String = "", val units: String = "", val fee: String = "",
    val date: String = "", val kind: AccountKind = AccountKind.Other,
) {
    /** 隐藏字段不参与提交。 */
    fun entry(): AssetEntry {
        val id = UUID.randomUUID().toString()
        if (action == AssetAction.Classify) return AssetEntry(id, action, kind)
        val trade = action == AssetAction.Buy || action == AssetAction.Sell
        return AssetEntry(id, action, instrument = instrument, name = name.trim(),
            units = if (trade) exactNumber(units, 4) else 0, amount = exactNumber(amount, 2),
            fee = if (trade) exactNumber(fee.ifBlank { "0" }, 2) else 0, date = date)
    }
}

/** 加权平均成本法。部分卖出按最接近的分分摊成本，尾差最后一笔结清。 */
@Immutable
internal data class Holding(
    val instrument: Instrument, val name: String, val firstId: String, val units: Long = 0, val cost: BigInteger = ZERO,
    val realized: BigInteger = ZERO, val market: BigInteger? = null,
    val valued: String = "", val latest: String = "",
) {
    val unrealized: BigInteger? get() = market?.minus(cost)

    /** 数量发生变化时撤销旧估值，防止用整仓市值代替剩余份额市值。 */
    fun apply(entry: AssetEntry): Holding {
        val date = try { LocalDate.parse(entry.date) } catch (e: DateTimeParseException) {
            throw IllegalArgumentException("日期无效", e)
        }
        require(date.year in 1970..9999 && entry.date >= latest && entry.amount >= 0 && entry.fee >= 0)
        val amount = entry.amount.toBigInteger()
        val fee = entry.fee.toBigInteger()
        val n = entry.units
        return when (entry.action) {
            AssetAction.Classify -> error("账户分类不属于持仓")
            AssetAction.Buy -> {
                require(n in 1..(Long.MAX_VALUE - units) && amount > ZERO)
                copy(units = units + n, cost = cost + amount + fee, market = null, valued = "", latest = entry.date)
            }
            AssetAction.Sell -> {
                require(n in 1..units && amount > ZERO)
                val sold = (cost * n.toBigInteger() + (units / 2).toBigInteger()) / units.toBigInteger()
                copy(units = units - n, cost = cost - sold, realized = realized + amount - fee - sold,
                    market = if (units == n) ZERO else null, valued = "", latest = entry.date)
            }
            AssetAction.Dividend -> {
                require(units > 0 && amount > ZERO && fee == ZERO && n == 0L)
                copy(realized = realized + amount, latest = entry.date)
            }
            AssetAction.Value -> {
                require(units > 0 && fee == ZERO && n == 0L)
                copy(market = amount, valued = entry.date, latest = entry.date)
            }
        }
    }
}

/** 同币种签名余额和账外市值各计一次，任何一笔缺估值均不推断净值。 */
@Immutable
internal data class AssetTotal(val balances: Map<AccountKind, BigInteger>, val market: BigInteger?) {
    val net: BigInteger? = market?.plus(balances.values.fold(ZERO, BigInteger::add))
}

/** 按币种、账户和证券拆分的当前快照。 */
@Immutable
internal data class AssetReport(
    val totals: Map<String, AssetTotal>, val kinds: Map<String, AccountKind>,
    val positions: Map<String, List<Holding>>,
)

/** 两端按同一账户内的证券类型、名称、发生日及追加次序回放。 */
internal fun holdings(entries: List<AssetEntry>): List<Holding> {
    val seen = mutableSetOf<String>()
    val positions = mutableMapOf<Pair<Instrument, String>, Holding>()
    for (entry in entries) {
        require(seen.add(entry.id))
        if (entry.action == AssetAction.Classify) {
            require(entry.kind != null)
            continue
        }
        val name = entry.name
        require(name.isNotBlank() && name == name.trim() && name.codePointCount(0, name.length) <= 64 &&
            name.none(Char::isISOControl))
        val instrument = requireNotNull(entry.instrument)
        val key = instrument to name
        positions[key] = (positions[key] ?: Holding(instrument, name, entry.id)).apply(entry)
    }
    return positions.values.toList()
}

/** 旧账户缺分类时保留在未分类项，绝不依据账户名推测资产类型。 */
internal fun assetReport(accounts: List<Account>, books: Map<String, List<AssetEntry>>,
    unresolved: Set<String> = emptySet()): AssetReport {
    val kinds = accounts.associate { a ->
        a.id to (books[a.id]?.lastOrNull { it.action == AssetAction.Classify }?.kind ?: AccountKind.Other)
    }
    val positions = accounts.associate { it.id to holdings(books[it.id].orEmpty()) }
    val totals = accounts.groupBy { it.currency }.mapValues { (_, rows) ->
        val balances = rows.groupBy { kinds.getValue(it.id) }.mapValues { (_, group) ->
            group.sumOf { it.balanceCents.toBigInteger() }
        }
        val prices = rows.flatMap { positions.getValue(it.id) }.map { it.market }
        val missing = null in prices || rows.any { it.id in unresolved }
        AssetTotal(balances, if (missing) null else prices.filterNotNull().fold(ZERO, BigInteger::add))
    }
    return AssetReport(totals, kinds, positions)
}
