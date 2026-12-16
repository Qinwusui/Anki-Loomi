package com.anki.loomi.finance

import androidx.compose.runtime.Immutable
import com.anki.loomi.model.*
import java.time.Instant
import java.time.YearMonth
import java.time.ZoneOffset

/** 月份、周额度与服务端统一采用北京时间。 */
internal val billZone: ZoneOffset = ZoneOffset.ofHours(8)

/** 合并必须包含两类账户，且不改变共同报告的可见性。 */
internal enum class BillScope(val title: String) {
    Mine("个人"), Shared("共同"), Combined("合并");

    /** 调用者先按登录用户和配对过滤。 */
    fun includes(account: Account): Boolean = when (this) {
        Mine -> account.poolType == "personal"
        Shared -> account.poolType == "shared"
        Combined -> true
    }
}

/** 仅驻留内存。待确认参数与服务端预览同时失效，不跨请求复用授权。 */
@Immutable
internal data class AnalysisState(
    val accounts: List<Account>,
    val month: YearMonth,
    val latest: YearMonth,
    val writable: Boolean,
    val scope: BillScope = BillScope.Mine,
    val selected: Set<String> = emptySet(),
    val data: BillSnapshot = BillSnapshot(),
    val reportId: String = "",
    val question: String = "",
    val combined: Boolean = false,
    val details: Boolean = false,
    val pending: BillRequest? = null,
    val deletion: BillRequest? = null,
    val busy: Boolean = false,
    val ready: Boolean = false,
    val notice: String = "",
) {
    companion object {
        /** 仅保留本配对下本人可操作的账户，默认本人全部账户。 */
        fun open(member: Membership, ledger: State, latest: YearMonth): AnalysisState {
            val allowed = ledger.accounts.filter { it.coupleId == member.pair.id && it.editableBy(member.uid) }
            return AnalysisState(allowed, minOf(ledger.month, latest), latest, member.writable).choose(BillScope.Mine)
        }
    }

    /** 只从最新可见列表反查，删除后不持有已失效的报告。 */
    val report: BillReport? get() = data.reports.find { it.id == reportId && reportId.isNotEmpty() }

    /** 合并仅限同一次生成的两份报告。 */
    val sibling: BillReport? get() {
        val current = report ?: return null
        if (current.groupId.isBlank()) return null
        return data.reports.find {
            it.groupId == current.groupId && it.shared != current.shared && it.month == current.month
        }
    }

    /** 放弃未发出的授权。 */
    fun reset(): AnalysisState = copy(details = false, pending = null, deletion = null,
        data = data.copy(token = "", preview = ""), notice = "")

    /** 切换分析范围时重新选择，并丢弃问答草稿。 */
    fun choose(value: BillScope): AnalysisState = read("").copy(scope = value,
        selected = accounts.filter(value::includes).map { it.id }.toSet())

    /** 切换问答目标必须重新填写并预览。 */
    fun read(id: String): AnalysisState = reset().copy(reportId = id, question = "", combined = false)

    /** 生成与追问分开构造。可见性、次数与范围由服务端再次核对。 */
    fun preview(): BillRequest? {
        if (!writable || !ready || busy || !data.enabled) return null
        if (reportId.isNotEmpty()) {
            val target = report ?: return null
            val text = question.trim()
            if (target.remaining == 0 || text.isBlank() || text.codePointCount(0, text.length) > 300) return null
            if (combined && (target.shared || !target.owner || sibling == null)) return null
            return BillRequest(BillAction.Preview, reportId = target.id, combined = combined,
                question = text, details = details)
        }
        if (month > latest || month.year < 1 || selected.isEmpty()) return null
        val chosen = accounts.filter { it.id in selected && scope.includes(it) }
        if (chosen.size != selected.size) return null
        if (scope != BillScope.Shared && (chosen.none(BillScope.Mine::includes) ||
                !data.mineAvailable && !data.testing)) return null
        if (scope != BillScope.Mine && (chosen.none(BillScope.Shared::includes) ||
                !data.sharedAvailable && !data.testing)) return null
        return BillRequest(BillAction.Preview, month = month.toString(), accounts = chosen.map { it.id },
            details = details)
    }

    /** 只允许逐字段匹配原预览的确认，阻止更换范围或提问后沿用令牌。 */
    fun confirm(): BillRequest? {
        val original = pending ?: return null
        if (data.token.isBlank() || data.preview.isBlank() || preview() != original) return null
        return original.copy(action = BillAction.Confirm, token = data.token)
    }

    /** 删除作用于当前报告或本人问答，共同申请人不能自己二次确认。 */
    fun delete(questionId: String): BillRequest? {
        val target = report ?: return null
        if (busy || !writable) return null
        if (questionId.isNotBlank()) {
            if (target.questions.none { it.id == questionId && it.mine }) return null
            return BillRequest(BillAction.DeleteQuestion, reportId = target.id, questionId = questionId)
        }
        if (target.requestedByMe || !target.shared && !target.owner) return null
        return BillRequest(BillAction.Delete, reportId = target.id)
    }

    /** 合并生成部分成功时，用新报告扣除成功账户，剩余部分须重新预览。 */
    fun receive(result: BillSnapshot, sent: BillRequest?): AnalysisState {
        val next = copy(data = result, busy = false, ready = true, pending = null,
            deletion = null, notice = result.message)
        if (sent?.action == BillAction.Preview && result.token.isNotBlank() && result.preview.isNotBlank()) {
            return next.copy(pending = sent)
        }
        val updated = next.reset().copy(notice = result.message)
        // 确认结果在断网时可能已经入库。刷新只切换到仍有额度的一侧，不自动重发。
        if (sent == null && ready && reportId.isEmpty() && scope == BillScope.Combined &&
            !result.testing && result.mineAvailable != result.sharedAvailable) {
            val retry = if (result.mineAvailable) BillScope.Mine else BillScope.Shared
            val kept = accounts.filter { it.id in selected && retry.includes(it) }.map { it.id }.toSet()
            return updated.copy(selected = kept, scope = retry, notice = "当前仅${retry.title}额度可用，请核对报告后再预览。")
        }
        if (sent?.action != BillAction.Confirm || sent.reportId.isNotBlank()) {
            if (reportId.isNotEmpty() && next.report == null) return updated.read("").copy(notice = result.message)
            val answered = next.report?.questions != report?.questions
            return if (answered) updated.copy(question = "", combined = false) else updated
        }
        val fresh = result.reports.filter { item ->
            item.owner && item.month == sent.month && item.accounts.any { it in sent.accounts } &&
                data.reports.none { it.id == item.id }
        }
        if (fresh.isEmpty()) return updated
        val failed = sent.accounts.toSet() - fresh.flatMap { it.accounts }.toSet()
        if (failed.isEmpty()) return updated.read(fresh.firstOrNull { !it.shared }?.id ?: fresh.first().id)
            .copy(notice = result.message)
        val retry = if (accounts.any { it.id in failed && it.poolType == "shared" }) BillScope.Shared else BillScope.Mine
        return updated.copy(selected = failed, scope = retry,
            notice = result.message + " 已保留成功报告，仅重试未完成的账户。")
    }

    /** 服务端金额均以分计。同币种合计，分摊按查看者视角显示。 */
    fun aggregate(): List<BillTotal> {
        val first = report ?: return emptyList()
        val parts = if (combined) listOfNotNull(first, sibling) else listOf(first)
        val totals = parts.flatMap { part ->
            part.totals.map { if (part.shared && !part.owner) it.copy(split = -it.split) else it }
        }
        if (parts.size == 1) return totals
        return totals.groupBy { it.currency }.map { (currency, values) ->
            BillTotal(currency, income = values.sumOf { it.income }, expense = values.sumOf { it.expense },
                previous = values.sumOf { it.previous }, previousIncome = values.sumOf { it.previousIncome },
                forecast = values.sumOf { it.forecast }, split = values.sumOf { it.split },
                transfer = values.sumOf { it.transfer }, opening = values.sumOf { it.opening },
                settlement = values.sumOf { it.settlement })
        }
    }
}

/** 仅展示本机最新流水。原始流水不进入请求。 */
@Immutable
internal data class LiveBill(val currency: String, val income: Long, val expense: Long, val count: Int,
    val added: Int, val large: List<Transaction>)

/** 与服务端一致，至少三笔才按三倍中位数判断大额，排除转账、期初和分摊结清。 */
internal fun AnalysisState.live(rows: List<Transaction>, now: Long = Instant.now().epochSecond): List<LiveBill> {
    val current = report ?: return emptyList()
    val exclusions = setOf("opening", "分摊结清")
    // 部分成功后重试，两个范围的快照时间可能不同。
    val snapshots = buildMap {
        current.accounts.forEach { put(it, current.createdAt) }
        if (combined) sibling?.let { part -> part.accounts.forEach { put(it, part.createdAt) } }
    }
    val currencies = accounts.filter { it.id in snapshots }.associate { it.id to it.currency }
    return rows.filter {
        it.accountId in currencies && it.occurredAt <= now &&
            (it.txType == "income" || it.txType == "expense") &&
            it.category.trim() !in exclusions &&
            YearMonth.from(Instant.ofEpochSecond(it.occurredAt).atOffset(billZone)).toString() == current.month
    }.groupBy { currencies.getValue(it.accountId) }.map { (currency, transactions) ->
        val expenses = transactions.filter { it.txType == "expense" }.sortedBy { it.amountCents }
        val n = expenses.size
        val large = if (n < 3) emptyList() else {
            val low = expenses[(n - 1) / 2].amountCents.toBigInteger()
            val high = expenses[n / 2].amountCents.toBigInteger()
            val threshold = (low + high) * 3.toBigInteger() / 2.toBigInteger()
            expenses.asReversed().takeWhile { it.amountCents.toBigInteger() > threshold }
        }
        LiveBill(currency, transactions.filter { it.txType == "income" }.sumOf { it.amountCents },
            expenses.sumOf { it.amountCents }, n, transactions.count { it.createdAt > snapshots.getValue(it.accountId) }, large)
    }
}
