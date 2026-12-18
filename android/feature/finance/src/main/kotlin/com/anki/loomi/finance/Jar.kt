package com.anki.loomi.finance

import androidx.compose.runtime.Immutable
import com.anki.loomi.model.*
import java.math.BigInteger
import java.time.LocalDate
import java.util.UUID

/** 可选的来源快照。不保留备注、正文、已存额或其他助手字段。 */
@Immutable
internal data class JarSource(
    val title: String, val wish: String = "", val goal: String = "", val amount: Long = 0, val monthly: Long = 0,
)

/** 两个旧接口的能力相互独立。 */
@Immutable
internal data class JarSources(val rows: List<JarSource> = emptyList(), val partial: Boolean = false)

/** 测试数据与伴侣分享的草稿都不作为本人的储蓄目标。 */
internal fun jarGoals(state: LifeState): List<JarSource> = if (state.testing) emptyList() else
    state.drafts.filter { it.owner && it.feature == "wish" && it.goalCents > 0 && it.id.isNotBlank() }
        .map { JarSource(it.title, goal = it.id, amount = it.goalCents, monthly = it.monthlyCents) }

/** 仅有目标金额与月计划使用生活助手的原值，用户可另取公开罐名。 */
@Immutable
internal data class JarForm(
    val name: String = "", val amount: String = "", val monthly: String = "",
    val currency: String = "CNY", val source: JarSource? = null,
) {
    fun select(row: JarSource): JarForm = if (row.goal.isEmpty()) copy(name = row.title, source = row)
        else JarForm(row.title, money(row.amount), money(row.monthly), "CNY", row)

    fun entry(uid: String): JarItem {
        val title = name.trim()
        require(title.isNotEmpty() && title.length <= 64 && title.none { it.isISOControl() })
        val target = exactNumber(amount, 2)
        val plan = exactNumber(monthly.ifBlank { "0" }, 2)
        require(target > 0 && currency.length == 3)
        if (source != null && source.goal.isNotEmpty()) {
            require(currency == "CNY" && target == source.amount && plan == source.monthly)
        }
        return JarItem(UUID.randomUUID().toString(), uid, JarKind.Open, name = title, amount = target,
            monthly = plan, currency = currency, wish = source?.wish.orEmpty(), goal = source?.goal.orEmpty())
    }
}

/** 贡献按操作者展示，提款单列，余额只扣一次。 */
@Immutable
internal data class Jar(
    val info: JarItem, val entries: List<JarItem>, val mine: Long, val partner: Long,
    val withdrawn: Long, val balance: Long, val estimate: String?,
) {
    val progress: Int = (balance.coerceAtMost(info.amount).toBigInteger() * BigInteger.valueOf(100) /
        info.amount.toBigInteger()).toInt()
}

/** 每月从今天起存一笔，末月不足一笔按整月算，无法给出正常年份时不假造日期。 */
internal fun jars(items: List<JarItem>, uid: String, now: LocalDate): List<Jar> {
    val grouped = items.groupBy { it.jar }
    return items.filter { it.kind == JarKind.Open }.map { info ->
        require(info.amount > 0 && info.monthly >= 0)
        val entries = grouped[info.id].orEmpty()
        var mine = 0L
        var partner = 0L
        var out = 0L
        for (e in entries) {
            require(e.amount > 0)
            when (e.kind) {
                JarKind.Deposit -> if (e.user == uid) mine = Math.addExact(mine, e.amount)
                    else partner = Math.addExact(partner, e.amount)
                JarKind.Withdraw -> out = Math.addExact(out, e.amount)
                JarKind.Open, JarKind.Detach, JarKind.Unlink -> error("无效历史")
            }
        }
        val balance = Math.addExact(mine, partner) - out
        require(balance >= 0)
        val remaining = info.amount - balance
        val months = if (remaining <= 0 || info.monthly == 0L) 0 else (remaining - 1) / info.monthly + 1
        val last = (9999 - now.year) * 12L + 12 - now.monthValue
        val estimate = if (months in 1..last) now.plusMonths(months).toString() else null
        Jar(info, entries, mine, partner, out, balance, estimate)
    }
}
