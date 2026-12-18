package com.anki.loomi.finance

import androidx.compose.runtime.Immutable
import com.anki.loomi.model.Account
import com.anki.loomi.model.Membership
import com.anki.loomi.model.editableBy
import java.time.LocalDate
import kotlinx.serialization.Serializable

/** 每期从原始本地日历日计算，短月和闰日不改变下一期锚点。 */
internal enum class Frequency(val label: String) {
    Day("每天"), Week("每周"), Month("每月"), Year("每年")
}

/** 模板与本次覆盖共用账户和金额校验。 */
@Immutable @Serializable
internal data class CycleValues(
    val name: String, val amount: Long, val category: String, val income: Boolean,
    val accountId: String, val currency: String,
) {
    val direction: String get() = if (income) "收入" else "支出"

    /** 规则不随账户列表次序改投其他账户。 */
    fun validate(member: Membership, target: Account): Unit {
        require(member.writable && target.coupleId == member.pair.id && target.editableBy(member.uid))
        require(accountId.isNotBlank() && accountId == target.id && currency.isNotBlank() && currency == target.currency)
        require(name.isNotBlank() && name.length <= 100 && category.length <= 100 && amount > 0)
    }
}

/** 期次与规则标识共同唯一，未编辑的草稿直接引用不可变模板。 */
@Immutable @Serializable
internal data class CycleDraft(val number: Int, val override: CycleValues? = null, val stage: Stage = Stage.New)

/** [next] 只增不减，已跳过、已确认和暂停期间的期次不再生成。 */
@Immutable @Serializable
internal data class CycleRule(
    val id: String, val anchor: String, val frequency: Frequency, val template: CycleValues,
    val paused: Boolean = false, val next: Int = 0, val pending: List<CycleDraft> = emptyList(),
) {
    fun values(draft: CycleDraft): CycleValues = draft.override ?: template

    fun date(number: Int): LocalDate = due(LocalDate.parse(anchor), number.toLong())

    private fun due(start: LocalDate, period: Long): LocalDate = when (frequency) {
        Frequency.Day -> start.plusDays(period)
        Frequency.Week -> start.plusWeeks(period)
        Frequency.Month -> start.plusMonths(period)
        Frequency.Year -> start.plusYears(period)
    }

    /** 恢复时略过昨天及更早的暂停期，当日到期仍可确认。 */
    fun advance(today: LocalDate, resume: Boolean = false): CycleRule {
        if (paused && !resume) return this
        val start = LocalDate.parse(anchor)
        var index = next
        val added = mutableListOf<CycleDraft>()
        while (true) {
            val day = due(start, index.toLong())
            if (day > today) break
            if (!paused || day == today) added.add(CycleDraft(index))
            index++
        }
        if (!paused && index == next) return this
        return copy(paused = false, next = index, pending = pending + added)
    }

    /** 用预览时的完整草稿做条件替换，避免旧弹窗覆盖后台进度或他处已保存的本次修改。 */
    fun replace(previous: CycleDraft, changed: CycleDraft?): CycleRule {
        require(previous in pending)
        return copy(pending = pending.mapNotNull { if (it == previous) changed else it })
    }
}

/** 用户输入保留原文直至保存成功。 */
@Immutable
internal data class CycleForm(
    val name: String = "", val amount: String = "", val category: String = "", val income: Boolean = false,
    val accountId: String = "", val anchor: String = "", val frequency: Frequency = Frequency.Month,
) {
    fun values(target: Account): CycleValues {
        require(amount.matches(Regex("[0-9]{1,17}(\\.[0-9]{1,2})?")))
        val value = cents(amount)
        require(value > 0 && name.isNotBlank() && name.trim().length <= 100 && category.trim().length <= 100)
        return CycleValues(name.trim(), value, category.trim().ifBlank { "其他" }, income, accountId, target.currency)
    }
}
