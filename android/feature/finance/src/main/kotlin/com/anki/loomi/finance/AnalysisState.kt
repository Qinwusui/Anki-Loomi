package com.anki.loomi.finance

import androidx.compose.runtime.Immutable
import com.anki.loomi.model.*
import java.time.Clock
import java.time.DateTimeException
import java.time.Instant
import java.time.YearMonth
import java.time.ZoneOffset

/** 月份与服务端统一采用北京时间。 */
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

/** 旧版追问与新版私密生成沿用相同的任务恢复和取消机制。 */
private val BillAction.isConfirmation: Boolean get() = this == BillAction.Confirm || this == BillAction.PrivateConfirm

/** 仅驻留内存。待确认参数与服务端预览同时失效，不跨请求复用令牌。 */
@Immutable
internal data class AnalysisState(
    val accounts: List<Account>,
    val month: YearMonth,
    val cloudLatest: YearMonth,
    val writable: Boolean,
    val localLatest: YearMonth = cloudLatest,
    val scope: BillScope = BillScope.Mine,
    val selected: Set<String> = emptySet(),
    val data: BillSnapshot = BillSnapshot(),
    val reportId: String = "",
    val question: String = "",
    val combined: Boolean = false,
    val details: Boolean = false,
    val pending: BillRequest? = null,
    val deletion: BillRequest? = null,
    val sharing: BillRequest? = null,
    val busy: Boolean = false,
    val ready: Boolean = false,
    val localAllowed: Boolean = false,
    val retryId: String = "",
    val confirming: String = "",
    val reload: Boolean = false,
    val notice: String = "",
) {
    companion object {
        /** 同一时刻分别取设备月份和北京月份，跨年时保留账本的本地选择。 */
        fun open(member: Membership, ledger: State, clock: Clock): AnalysisState {
            val now = clock.instant()
            return open(member, ledger, YearMonth.from(now.atZone(clock.zone)), YearMonth.from(now.atOffset(billZone)))
        }

        /** 仅保留本配对下本人可操作的账户，默认本人全部账户。 */
        fun open(member: Membership, ledger: State, local: YearMonth, cloud: YearMonth = local): AnalysisState {
            val allowed = ledger.accounts.filter { it.coupleId == member.pair.id && it.editableBy(member.uid) }
            return AnalysisState(allowed, minOf(ledger.month, local), cloud, member.writable, localLatest = local)
                .choose(BillScope.Mine)
        }
    }

    /** 北京领先时，仅在云端确实可生成报告时才提供额外月份。 */
    val cloudAvailable: Boolean get() = ready && writable && data.enabled && data.autoChat &&
        (data.privatePreview || legacyRetry)
    val lastSelectable: YearMonth get() = if (cloudAvailable) maxOf(localLatest, cloudLatest) else localLatest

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

    /** 放弃未发送的预览。 */
    fun reset(): AnalysisState = copy(details = false, pending = null, deletion = null, sharing = null,
        data = data.copy(token = "", preview = "", requestId = ""), notice = "", confirming = "", busy = false)

    /** 切换分析范围时重新选择，并丢弃问答草稿。 */
    fun choose(value: BillScope): AnalysisState = read("").copy(scope = value, retryId = "",
        selected = accounts.filter(value::includes).map { it.id }.toSet())

    /** 切换问答目标必须重新填写并预览。 */
    fun read(id: String): AnalysisState = reset().copy(reportId = id, question = "", combined = false)

    /** 仅原任务中已有旧版报告时保留旧版补单路径，服务端再次核验组权限。 */
    val legacyRetry: Boolean get() = retryId.isNotBlank() && data.tasks.any { task ->
        task.requestId == retryId && task.parts.any { part ->
            data.reports.any { it.id == part.resultId && !it.privateReview }
        }
    }

    /** 单独分享当前一份答案，不变更报告可见范围。 */
    fun share(): BillRequest? {
        val target = report ?: return null
        if (!writable || busy || !ready || combined || data.testing || !data.privatePreview ||
            !target.owner || !target.privateReview || target.published || target.answer.isBlank()) return null
        return BillRequest(BillAction.Share, reportId = target.id)
    }

    /** 生成与追问分开构造。可见性与范围由服务端再次核对。 */
    fun preview(): BillRequest? {
        if (!writable || !ready || busy || !data.enabled || !data.autoChat) return null
        if (reportId.isNotEmpty()) {
            val target = report ?: return null
            if (target.privateReview) return null
            val text = question.trim()
            if (text.isBlank() || text.codePointCount(0, text.length) > 300) return null
            if (combined && (target.shared || !target.owner || sibling == null)) return null
            return BillRequest(BillAction.Preview, reportId = target.id, combined = combined,
                question = text, details = details)
        }
        if (month > cloudLatest || month.year < 1 || selected.isEmpty()) return null
        val chosen = accounts.filter { it.id in selected && scope.includes(it) }
        if (chosen.size != selected.size) return null
        if (scope != BillScope.Shared && chosen.none(BillScope.Mine::includes)) return null
        if (scope != BillScope.Mine && chosen.none(BillScope.Shared::includes)) return null
        if (!legacyRetry && !data.privatePreview) return null
        val action = if (legacyRetry) BillAction.Preview else BillAction.PrivatePreview
        return BillRequest(action, month = month.toString(), accounts = chosen.map { it.id },
            details = details, retryId = retryId)
    }

    /** 只允许逐字段匹配原预览的确认，阻止更换范围或提问后沿用令牌。 */
    fun confirm(): BillRequest? {
        val original = pending ?: return null
        if (data.requestId.isBlank() || data.token.isBlank() || data.preview.isBlank() || preview() != original) return null
        val action = if (original.action == BillAction.PrivatePreview) BillAction.PrivateConfirm else BillAction.Confirm
        return original.copy(action = action, token = data.token)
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

    /** 在确认请求挂起时即允许按预览编号取消。这里只暂存范围，不保存原文。 */
    fun sending(command: BillRequest?): AnalysisState {
        if (command == null || !command.action.isConfirmation) return copy(busy = true, notice = "", confirming = "")
        val ask = command.reportId.isNotEmpty()
        val parts = if (ask) listOf(AiPart(AiScope.Ask, AiStatus.Pending)) else
            accounts.filter { it.id in command.accounts }
                .groupBy { if (it.poolType == "shared") AiScope.Shared else AiScope.Mine }
                .map { (scope, group) -> AiPart(scope, AiStatus.Pending, group.map { it.id }) }
        val task = AiTask(data.requestId, if (ask) "ask" else "bill", command.month, parts)
        return reset().copy(busy = true, confirming = task.requestId, retryId = "",
            data = data.copy(tasks = data.tasks.mergeTasks(listOf(task), false), preview = "", token = ""))
    }

    /** 成功报告或原任务已失效时，只允许发起新的独立预览。 */
    fun canRetry(task: AiTask): Boolean = task in data.tasks && task.failedGroup != null &&
        task.parts.any { part -> part.status == AiStatus.Done && data.reports.any { it.id == part.resultId } }

    /** 明确一组成功另一组失败时，完整恢复原月与该组所有账号；不可见账号不做静默删减。 */
    fun retry(task: AiTask): AnalysisState {
        if (!canRetry(task)) return copy(retryId = "")
        val part = task.failedGroup ?: return this
        val value = if (part.scope == AiScope.Shared) BillScope.Shared else BillScope.Mine
        val period = try {
            YearMonth.parse(task.month)
        } catch (_: DateTimeException) {
            return copy(notice = "原月份不可用，请重新选择。")
        }
        val chosen = part.accounts.toSet()
        if (chosen.isEmpty() || chosen.any { id -> accounts.none { it.id == id && value.includes(it) } }) {
            return copy(notice = "原账户已变化，请重新选择。")
        }
        return choose(value).copy(selected = chosen, month = period, retryId = task.requestId,
            notice = "已选中${value.title}账户，请核对后重新预览。")
    }

    /** 只按任务编号和结果编号定位。查询单项不能覆盖其他任务或把未知状态当成失败。 */
    fun receive(result: BillSnapshot, sent: BillRequest?): AnalysisState {
        val switched = data.testing != result.testing
        val action = sent?.action
        val requested = if (action?.isConfirmation == true) confirming.ifEmpty { data.requestId } else sent?.requestId.orEmpty()
        val incoming = when (action) {
            BillAction.Status, BillAction.Cancel, BillAction.Confirm, BillAction.PrivateConfirm -> result.tasks.filter { it.requestId == requested }
            BillAction.Ack -> emptyList()
            BillAction.Delete, BillAction.DeleteQuestion, BillAction.Share, BillAction.Preview, BillAction.PrivatePreview, null -> result.tasks
        }
        val full = action == null || action == BillAction.Delete || action == BillAction.DeleteQuestion
        val merged = data.tasks.mergeTasks(incoming, switched || full, requested)
        // 补单成功后，原请求的成功报告和新报告具有同一个组号。只移除精确匹配的旧提示。
        val tasks = merged.filterNot { it.repairedBy(result.reports) }
        val snapshot = result.copy(tasks = tasks)
        val current = copy(data = snapshot)
        val isPreview = action == BillAction.Preview || action == BillAction.PrivatePreview
        val rejected = isPreview && result.token.isBlank()
        val validRetry = !switched && !rejected && tasks.any { it.requestId == retryId && current.canRetry(it) }
        val active = current.copy(retryId = if (validRetry) retryId else "")
        if (action == BillAction.Status && !switched && incoming.singleOrNull()?.pending == true) return active
        val next = active.copy(ready = true, reload = false, busy = false, confirming = "",
            pending = null, deletion = null, sharing = null, notice = result.message)
        if (action == BillAction.PrivatePreview && !result.privatePreview) {
            return next.reset().copy(notice = "服务版本已变化，请查看本机分析。")
        }
        if (isPreview && result.requestId.isNotBlank() &&
            result.token.isNotBlank() && result.preview.isNotBlank()) return next.copy(pending = sent)
        val updated = next.reset().copy(notice = result.message)
        if (result.message.isBlank() && requested.isNotEmpty() && incoming.isEmpty() && action != BillAction.Ack) {
            return updated.copy(notice = "暂时无法确认结果，请刷新查看已有报告。")
        }
        val relevant = if (sent == null || requested.isNotEmpty()) incoming else emptyList()
        val task = relevant.firstOrNull { updated.canRetry(it) } ?: relevant.firstOrNull { it.succeeded }
        if (task?.failedGroup != null) return updated.retry(task)
        if (task != null) {
            val resultId = (task.parts.find { it.scope == AiScope.Mine } ?: task.parts.first()).resultId
            if (result.reports.any { it.id == resultId }) return updated.read(resultId).copy(notice = result.message)
        }
        if (reportId.isNotEmpty() && next.report == null) return updated.read("").copy(notice = result.message)
        return updated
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

/** 只允许已确认有同组成功报告的另一侧补单。 */
internal val AiTask.failedGroup: AiPart? get() {
    if (feature != "bill" || parts.size != 2 || parts.none { it.status == AiStatus.Done }) return null
    return parts.singleOrNull { it.status == AiStatus.Failed && it.scope in setOf(AiScope.Mine, AiScope.Shared) }
}

/** 只根据同一报告组的两份结果解除补单提示，不能按月份或账户相似性推断。 */
private fun AiTask.repairedBy(reports: List<BillReport>): Boolean {
    if (failedGroup == null) return false
    val id = parts.single { it.status == AiStatus.Done }.resultId
    val saved = reports.find { it.id == id && it.groupId.isNotBlank() } ?: return false
    return reports.any { it.groupId == saved.groupId && it.shared != saved.shared }
}

/** 仅展示本机最新流水。原始流水不进入请求。 */
@Immutable
internal data class LiveBill(val currency: String, val income: Long, val expense: Long, val count: Int,
    val added: Int, val large: List<Transaction>)

/** 与服务端一致，至少三笔才按三倍中位数判断大额，排除转账、期初和分摊结清。 */
internal fun AnalysisState.live(rows: List<Transaction>, now: Long = Instant.now().epochSecond): List<LiveBill> {
    val current = report ?: return emptyList()
    // 新月报的实时收支同样排除本金和非消费，旧版按生成时的口径展示。
    val exclusions = if (current.privateReview) nonConsumption else setOf("opening", "分摊结清")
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
