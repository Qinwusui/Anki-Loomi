package com.anki.loomi.finance

import com.anki.loomi.database.Snapshot
import com.anki.loomi.model.Account
import com.anki.loomi.model.Membership
import com.anki.loomi.model.Transaction
import com.anki.loomi.model.TransactionInput
import com.anki.loomi.model.codec
import java.time.Clock
import java.time.LocalDate
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.encodeToString

/** 会话只用于操作期间校验，不随账单写入数据库或调度参数。 */
internal data class CycleOwner(val member: Membership, val session: String)

/** 配对归档与手动提交的边界。 */
internal interface CycleStore {
    suspend fun current(): CycleOwner?
    suspend fun read(key: String): String?
    suspend fun write(row: Snapshot): Unit
    suspend fun post(owner: CycleOwner, input: TransactionInput): Transaction
}

/** 预览后系统日期可能回拨，此时尚未发起请求。 */
internal class CycleNotDue(val today: LocalDate) : IllegalStateException()

/** 补算为修改、暂停和待核对标记预留空间，旧版接近上限的归档仍能清理。 */
private const val FILL_BYTES = 1_400_000
private const val ARCHIVE_BYTES = 1_500_000
private const val RECOVERY_BYTES = 10_000
private const val BATCH_SIZE = 256

/** Koin 单例。前后台共用读改写锁，单行原子保存进度及草稿，网络请求在锁外执行。 */
internal class CycleRepository(private val store: CycleStore, private val clock: () -> Clock) {
    private val gate = Mutex()
    private val submitting = Mutex()

    /** 每轮重新取得系统时区，跨时区或系统日期回拨不降低期次。 */
    fun today(): LocalDate = LocalDate.now(clock()).also { require(it.year in 1970..9999) }

    private suspend fun owner(key: String): CycleOwner {
        val active = requireNotNull(store.current())
        require(active.member.key == key && active.member.writable && active.member.pair.id.isNotBlank() &&
            active.session.isNotBlank())
        return active
    }

    private suspend fun valid(expected: CycleOwner): Boolean {
        currentCoroutineContext().ensureActive()
        val current = store.current() ?: return false
        return current.session == expected.session && current.member.key == expected.member.key && current.member.writable
    }

    /** 无可用身份时后台静默退出，绝不猜测上次登录的账号或配对。 */
    suspend fun check(expectedKey: String? = null): List<CycleRule>? {
        val current = store.current() ?: return null
        if (expectedKey != null && current.member.key != expectedKey) return null
        return update(current) { rules, _ -> rules }
    }

    /** 优先应用用户操作，再用剩余容量分批补算。旧归档可读，空间不足不阻塞跳过和确认。 */
    private suspend fun update(active: CycleOwner, recovery: Boolean = false,
        change: (List<CycleRule>, LocalDate) -> List<CycleRule>): List<CycleRule> = gate.withLock {
        val key = active.member.key
        require(active.member.writable && active.member.pair.id.isNotBlank() && active.session.isNotBlank() && valid(active))
        val raw = store.read(key)
        val old = raw?.let { codec.decodeFromString<List<CycleRule>>(it) }.orEmpty()
        val date = today()
        val changed = change(old, date)
        val base = if (changed == old) raw.orEmpty() else codec.encodeToString(changed)
        val size = base.toByteArray().size
        // 每个新期次只存序号。按 100 字节保守估算，含首次写入字段和游标增长。
        val slots = ((FILL_BYTES - size) / 100).coerceIn(0, BATCH_SIZE)
        val result = backfill(changed, date, slots)
        require(valid(active))
        if (old != result) {
            val payload = if (result == changed) base else codec.encodeToString(result)
            val ceiling = if (recovery) ARCHIVE_BYTES + RECOVERY_BYTES else ARCHIVE_BYTES
            check(payload.toByteArray().size <= ceiling)
            require(valid(active))
            store.write(Snapshot(key, "recurring", payload))
        }
        require(valid(active))
        result
    }

    /** 每轮每条到期规则先分一份。容量不足时随归档记录进度，重启也不会总从首条开始。 */
    private fun backfill(rules: List<CycleRule>, today: LocalDate, slots: Int): List<CycleRule> {
        if (slots == 0 || rules.isEmpty()) return rules
        val start = rules.indexOfFirst { it.lastServed } + 1
        val queue = ArrayDeque<Int>()
        val due = IntArray(rules.size) { rules[it].dueCount(today) }
        for (offset in rules.indices) {
            val index = (start + offset) % rules.size
            if (due[index] > 0) queue.addLast(index)
        }
        if (queue.isEmpty()) return rules

        val counts = IntArray(rules.size)
        var last = -1
        for (slot in 0 until slots) {
            if (queue.isEmpty()) break
            last = queue.removeFirst()
            counts[last]++
            if (counts[last] < due[last]) queue.addLast(last)
        }
        // 按原顺序一次性生成各条规则的草稿，避免每个名额都复制一次已有列表。
        return rules.mapIndexed { index, rule ->
            val advanced = rule.advance(today, counts[index])
            val mark = queue.isNotEmpty() && index == last
            if (advanced.lastServed == mark) advanced else advanced.copy(lastServed = mark)
        }
    }

    suspend fun load(key: String): List<CycleRule> = update(owner(key)) { rules, _ -> rules }

    /** 新规则可从指定首期补算。 */
    suspend fun add(key: String, rule: CycleRule, target: Account): List<CycleRule> {
        val active = owner(key)
        rule.template.validate(active.member, target)
        require(LocalDate.parse(rule.anchor).year in 1971..9999 && rule.next == 0 && rule.pending.isEmpty())
        return update(active) { rules, _ ->
            require(rules.none { it.id == rule.id })
            rules + rule
        }
    }

    private suspend fun modify(active: CycleOwner, id: String, recovery: Boolean = true,
        change: (CycleRule, LocalDate) -> CycleRule): List<CycleRule> = update(active, recovery) { rules, today ->
        require(rules.any { it.id == id })
        rules.map { if (it.id == id) change(it, today) else it }
    }

    suspend fun pause(key: String, id: String, paused: Boolean): List<CycleRule> =
        modify(owner(key), id) { rule, today ->
            rule.setPaused(paused, today)
        }

    /** 删除仅适用于没有待核对项的规则，不影响已确认的账本流水。 */
    suspend fun remove(key: String, id: String): List<CycleRule> = update(owner(key), recovery = true) { rules, today ->
        val rule = rules.single { it.id == id }
        require(rule.pending.isEmpty() && rule.deferred.isEmpty() && (rule.paused || rule.date(rule.next) > today))
        rules.filterNot { it.id == id }
    }

    suspend fun edit(key: String, id: String, draft: CycleDraft, values: CycleValues,
        target: Account): List<CycleRule> {
        val active = owner(key)
        values.validate(active.member, target)
        require(draft.stage != Stage.Uncertain)
        return modify(active, id, recovery = false) { rule, _ -> rule.replace(draft, CycleDraft(draft.number, values)) }
    }

    /** 待核对项须等正在进行的请求结束才可人工处置。 */
    suspend fun skip(key: String, id: String, draft: CycleDraft): List<CycleRule> =
        modify(owner(key), id) { rule, _ ->
            require(draft.stage != Stage.Uncertain || !submitting.isLocked)
            rule.replace(draft, null)
        }

    suspend fun reopen(key: String, id: String, draft: CycleDraft): List<CycleRule> =
        modify(owner(key), id) { rule, _ ->
            require(draft.stage == Stage.Uncertain && !submitting.isLocked)
            rule.replace(draft, draft.copy(stage = Stage.New))
        }

    /** 复用导入的先记录待核对再发送协议。失败允许修正，超时或进程中止均须本人先核对。 */
    suspend fun confirm(key: String, id: String, draft: CycleDraft, target: Account): List<CycleRule> {
        check(submitting.tryLock())
        try {
            val active = owner(key)
            require(draft.stage == Stage.New || draft.stage == Stage.Failed)
            val rule = update(active) { rules, _ -> rules }.single { it.id == id }
            val values = rule.values(draft)
            values.validate(active.member, target)
            val day = rule.date(draft.number)
            val time = clock()
            val seconds = day.atStartOfDay(time.zone).toEpochSecond()
            if (seconds > time.instant().epochSecond) throw CycleNotDue(LocalDate.now(time))
            val bill = Bill("周期账单", values.name, day.toString(), seconds, values.direction,
                values.amount, values.category, "", "")
            val line = BillLine(id, time.instant().epochSecond, draft.number, bill, target.id)
            val uncertain = draft.copy(stage = Stage.Uncertain)
            // 预留待核对状态可能挂起。发送前若日期回拨，恢复原草稿，发送后绝不能据此撤销。
            var reserved = false
            submitBills(listOf(line), {
                val authorized = valid(active)
                if (authorized && reserved) {
                    val now = today()
                    if (day > now) {
                        modify(active, id) { latest, _ -> latest.replace(uncertain, draft) }
                        throw CycleNotDue(now)
                    }
                }
                authorized
            }, { result ->
                modify(active, id) { latest, _ ->
                    when (result.stage) {
                        Stage.Uncertain -> latest.replace(draft, uncertain)
                        Stage.Saved -> latest.replace(uncertain, null)
                        Stage.Failed -> latest.replace(uncertain, draft.copy(stage = Stage.Failed))
                        Stage.New, Stage.Conflict, Stage.Skipped, Stage.Removed -> error("无效的提交状态")
                    }
                }
                reserved = result.stage == Stage.Uncertain
            }) { request ->
                reserved = false
                val tx = store.post(active, request.input())
                require(tx.coupleId == active.member.pair.id && tx.operatorId == active.member.uid)
                tx
            }
            return update(active) { rules, _ -> rules }
        } finally {
            submitting.unlock()
        }
    }
}
