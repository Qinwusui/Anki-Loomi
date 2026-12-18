package com.anki.loomi.finance

import androidx.compose.runtime.Immutable
import com.anki.loomi.database.Snapshot
import com.anki.loomi.model.TodoItem
import com.anki.loomi.model.Transaction
import com.anki.loomi.model.codec
import com.anki.loomi.model.messageKey
import com.anki.loomi.sync.Sync
import java.security.MessageDigest
import java.time.ZoneId
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.serialization.Serializable

/** 事件标识和当前登录会话只留单向摘要，切换会话后需要重新开启。 */
internal fun paymentDigest(value: String): String =
    MessageDigest.getInstance("SHA-256").digest(value.toByteArray()).toHexString()

/** 只有本进程中的当前连接可以继续使用授权。断开和进程重建后必须由本人重新开启。 */
internal class PaymentConsent {
    private val generation = MutableStateFlow(messageKey())
    val changes = generation.asStateFlow()

    /** 持久化的摘要无法跨进程恢复授权。 */
    fun proof(session: String): String = paymentDigest("${generation.value}/$session")

    /** 同步使旧授权失效，无需依赖销毁时可能已被取消的数据库任务。 */
    fun disconnect(): Unit {
        generation.value = messageKey()
    }
}

internal val paymentConsent = PaymentConsent()

/** 限制单条 SQLCipher 快照大小。达到上限时保留所有未处理项，停止接收新通知。 */
internal const val MAX_PENDING_PAYMENTS = 500

@Immutable @Serializable
internal data class PaymentInbox(
    val rules: PaymentRules = PaymentRules(), val activeSession: String = "",
    val pending: List<Bill> = emptyList(), val seen: List<String> = emptyList(),
    val started: Long = 0,
) {
    /** 恢复系统权限不会让已暂停的来源自行开启。 */
    fun afterAccessChange(granted: Boolean): PaymentInbox = if (granted) this else copy(activeSession = "")

    /** 来源和登录校验之后才向系统取正文，拒绝追溯授权前的通知。 */
    fun recognize(
        pkg: String, granted: Boolean, session: String, event: String, posted: Long, zone: ZoneId,
        read: (PaymentSource) -> PaymentText?,
    ): Bill? {
        if (!granted || session.isEmpty() || activeSession != session || posted < started ||
            pending.size >= MAX_PENDING_PAYMENTS) return null
        val source = rules.sourceFor(pkg) ?: return null
        val text = read(source) ?: return null
        if (!source.accepts(text.title)) return null
        val bill = parsePayment(source, rules.templates[source].orEmpty(), text.body, posted, zone) ?: return null
        val id = paymentDigest("$pkg/$event/$posted/${bill.amount}/${bill.direction}/${bill.merchant}")
        return bill.copy(digest = id, eventDigest = paymentDigest("$pkg/$event"))
    }

    /** 同一事件重放不会把已跳过、已关联或已确认的通知再次送审。 */
    fun add(bill: Bill): PaymentInbox {
        if (bill.digest in seen || pending.any { it.digest == bill.digest } || pending.size >= MAX_PENDING_PAYMENTS) return this
        return copy(pending = listOf(bill) + pending, seen = (listOf(bill.digest) + seen).take(1000))
    }

    /** 只移除明确选择的通知。已确认的文件导入批次不会被改写。 */
    fun consume(ids: Set<String>): PaymentInbox {
        require(ids.all { id -> pending.any { it.digest == id } })
        return copy(pending = pending.filterNot { it.digest in ids })
    }

    /** 独立分区，不进入文件历史索引。 */
    fun snapshot(owner: String): Snapshot = Snapshot(owner, "bill-notices", codec.encodeToString(this))
}

/** 各写入口按通知锁 → 配对锁顺序串行。挑选通知与生成对应批次在同一 Room 事务提交。 */
private val paymentLock = Mutex()

internal suspend fun Sync.updateInbox(
    key: String, lines: List<BillLine> = emptyList(), update: suspend (PaymentInbox) -> PaymentInbox,
): PaymentInbox = paymentLock.withLock {
    val old = archive().read(key, "bill-notices").toInbox()
    val fresh = update(old)
    if (old != fresh || lines.isNotEmpty()) saveBillImports(key, lines.map { it.snapshot(key) } + fresh.snapshot(key))
    fresh
}

/** 初次使用时即便在系统设置打开过通知权限，所有来源仍默认关闭。 */
internal fun String?.toInbox(): PaymentInbox =
    if (this == null) PaymentInbox() else codec.decodeFromString<PaymentInbox>(this)

/** 相同商户、方向、金额和相近时刻仅展示候选，由使用者选择关联。缺失商户时不推断。 */
internal fun BillState.previewFiles(bills: List<Bill>, zone: ZoneId): List<BillReview> {
    val reviewed = reviewBills(bills, history, journal, zone)
    if (inbox.pending.isEmpty()) return reviewed
    val notices = inbox.pending.groupBy { Triple(it.merchant.lowercase(), it.kind, it.amount) }
    return reviewed.map { row ->
        val bill = row.bill
        if (!bill.selectable || bill.merchant.isBlank()) row else {
            val key = Triple(bill.merchant.lowercase(), bill.kind, bill.amount)
            val match = notices[key]?.singleOrNull { it.seconds in (bill.seconds - 60)..(bill.seconds + 60) }
            row.copy(candidate = match)
        }
    }
}

/** 关联可在确认前解除，未勾选项及没有确认关联的通知保留在待核对区。 */
internal fun BillState.consumedNotices(): Set<String> = rows.mapNotNull { row ->
    when {
        !row.bill.selected -> null
        reviewingNotices -> row.bill.digest
        row.linked -> row.candidate?.digest
        else -> null
    }
}.toSet()

/** 通知锁在外，配对锁仅用于最后事务。共享项确认回执后才消费，私有项与可恢复批次一起落盘。 */
internal suspend fun Sync.reserveCheckout(key: String, session: String, rows: List<TodoItem>,
    lines: List<BillLine>, notice: Bill?, post: suspend () -> List<Transaction>): List<BillLine> = paymentLock.withLock {
    val before = archive().read(key, "bill-notices").toInbox()
    val notices = if (notice == null) emptyList() else {
        require(notice in before.pending)
        listOf(before.consume(setOf(notice.digest)).snapshot(key))
    }
    if (rows.first().revision == 0L) {
        reservePurchase(key, session, rows, lines.first().batch, lines.map { it.snapshot(key) } + notices)
        lines
    } else {
        val posted = post()
        require(posted.size == lines.size)
        val confirmed = lines.mapIndexed { i, line -> line.copy(stage = Stage.Saved, transaction = posted[i]) }
        saveBillImports(key, confirmed.map { it.snapshot(key) } + notices)
        confirmed
    }
}
