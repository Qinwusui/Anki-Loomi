package com.anki.loomi.sync

import androidx.compose.runtime.Immutable
import com.anki.loomi.database.ArchiveDao
import com.anki.loomi.database.Snapshot
import com.anki.loomi.database.TimelineDao
import com.anki.loomi.model.*
import kotlinx.serialization.Serializable
import kotlin.math.abs

/** 只接受库中已送达的原件。调用方不传来源正文。 */
@Immutable data class ChatSource(val message: String, val seq: Long)

/** 同一句话可分别关联四种事项。 */
@Serializable enum class CreationKind(val label: String) { Event("日程"), Task("待办"), Bill("账单"), Shop("购物") }

/** 从聊天一次性交给生活页，只携带原账号配对与事项编号。 */
@Immutable data class ChatLifeTarget(val owner: String, val kind: CreationKind, val id: String)

/** 缓存预览和提交之前的在线查重使用同一时间窗，商户名和分类不作为条件。 */
data class ChatPayment(val account: String, val type: String, val amount: Long, val seconds: Long) {
    fun matches(id: String, direction: String, cents: Long, time: Long): Boolean =
        id == account && type == direction && amount == cents && abs(time - seconds) <= 3600
}

/** 仅保留定位编号，独立确认的事项不带聊天原文、消息编号或标签。 */
@Serializable private data class CreationLinks(val seq: Long, val ids: Map<CreationKind, String>)

/** 新建输入不包含邀请、指派、提醒或发布操作。 */
sealed interface CreationDraft {
    val kind: CreationKind
    data class Event(val plan: Plan) : CreationDraft { override val kind = CreationKind.Event }
    data class Task(val todo: Todo) : CreationDraft {
        override val kind = if (todo.shopping == null) CreationKind.Task else CreationKind.Shop
    }
    data class Bill(val title: String, val account: Account, val amount: Long, val type: String,
        val category: String, val seconds: Long) : CreationDraft { override val kind = CreationKind.Bill }
}

/** 详情始终取自当前领域记录。账单通过批次或流水编号直达。 */
sealed interface CreationTarget {
    val kind: CreationKind
    val id: String
    val title: String
    data class Event(val row: PersonalPlan) : CreationTarget {
        override val kind = CreationKind.Event
        override val id = row.item.id
        override val title = row.item.plan.title
    }
    data class Task(val row: TodoItem) : CreationTarget {
        override val kind = if (row.task.shopping == null) CreationKind.Task else CreationKind.Shop
        override val id = row.id
        override val title = row.task.title
    }
    data class Bill(override val id: String, override val title: String, val account: Account,
        val amount: Long, val type: String, val category: String, val seconds: Long, val status: String,
        val batch: String? = null, val transaction: String? = null, val mine: Boolean = true) : CreationTarget {
        override val kind = CreationKind.Bill
    }
}

/** 由账本模块提供导入协议。聊天只看可关联内容。 */
interface ChatBills {
    fun entries(owner: Membership, accounts: List<Account>, live: List<Transaction>,
        journal: List<String>): List<CreationTarget.Bill>
    fun create(owner: Membership, draft: CreationDraft.Bill, batch: String): Snapshot
}

/** 来源预填和候选只在打开预览时保留。 */
@Immutable data class CreationBook(
    val suggestion: String, val seconds: Long, val accounts: List<Account>,
    val targets: List<CreationTarget>, val links: Map<CreationKind, String>, val billsLoaded: Boolean = true,
) {
    /** 删除、转为共享或已无权查看的目标不会回退匹配同名项。 */
    fun linked(kind: CreationKind): CreationTarget? = targets.firstOrNull { it.kind == kind && it.id == links[kind] }

    /** 导入成功后批次和流水可能同时存在。保留两种定位键，用户只需核对一笔。 */
    fun choices(kind: CreationKind): List<CreationTarget> {
        val rows = targets.filter { it.kind == kind }
        if (kind != CreationKind.Bill) return rows
        return rows.distinctBy { row ->
            val tx = (row as CreationTarget.Bill).transaction
            if (tx == null) row.id else "tx/$tx"
        }
    }

    /** 编辑和提交共用同一判断。账单优先核对相同账户一小时内的同额收支。 */
    fun duplicates(draft: CreationDraft): List<CreationTarget> = choices(draft.kind).filter { target ->
        when (draft) {
            is CreationDraft.Event -> target is CreationTarget.Event &&
                draft.plan.title.equals(target.title, true) && draft.plan.date == target.row.item.plan.date &&
                draft.plan.start == target.row.item.plan.start
            is CreationDraft.Task -> target is CreationTarget.Task && !target.row.task.done &&
                draft.todo.title.equals(target.title, true) && draft.todo.shopping?.list == target.row.task.shopping?.list
            is CreationDraft.Bill -> target is CreationTarget.Bill &&
                ChatPayment(draft.account.id, draft.type, draft.amount, draft.seconds)
                    .matches(target.account.id, target.type, target.amount, target.seconds)
        }
    }
}

/** 关联带回完整预览，拒绝旧版本。 */
sealed interface CreationChange {
    data object Load : CreationChange
    data object LoadBills : CreationChange
    data class Link(val row: CreationTarget) : CreationChange
    data class Unlink(val row: CreationTarget) : CreationChange
    data class Add(val draft: CreationDraft) : CreationChange
}

/** 已有配对锁，读写均在同一 Room 事务内。 */
internal suspend fun ArchiveDao.creation(owner: Membership, timeline: TimelineDao, source: ChatSource,
    change: CreationChange, bills: ChatBills): CreationBook {
    val key = owner.key
    val msg = codec.decodeFromString<Message>(requireNotNull(timeline.storedPayload(key, source.seq)))
    require(source.seq > 0 && source.message.isNotBlank() && msg.id == source.message && msg.seq == source.seq &&
        msg.coupleId == owner.pair.id && (msg.senderId == owner.uid || msg.senderId == owner.pair.partnerId) &&
        msg.recalledAt == null && msg.cycleCard != 1 && msg.botCard == null && msg.msgType != "system" &&
        timeline.metadata(key, "chat-recall/${msg.id}") == null)
    val section = "chat-create/${msg.id}"
    val old = read(key, section)?.let { codec.decodeFromString<CreationLinks>(it) }
    require(old == null || old.seq == source.seq)
    val plans = read(key, "calendar")?.let { codec.decodeFromString<List<PersonalPlan>>(it) }.orEmpty()
    val todos = read(key, "todos")?.let { codec.decodeFromString<TodoStore>(it) } ?: TodoStore()
    val accounts = accounts(key).orEmpty().filter {
        it.coupleId == owner.pair.id && it.currency == "CNY" && it.editableBy(owner.uid) && it.id.isNotBlank()
    }
    val ledger = when (change) {
        CreationChange.Load -> false
        CreationChange.LoadBills -> true
        is CreationChange.Add -> change.draft.kind == CreationKind.Bill
        is CreationChange.Link -> change.row.kind == CreationKind.Bill
        is CreationChange.Unlink -> change.row.kind == CreationKind.Bill
    } || old?.ids?.containsKey(CreationKind.Bill) == true
    val targets = buildList {
        for (plan in plans) if (plan.item.owner == owner.uid) add(CreationTarget.Event(plan))
        for (task in todos.drafts) if (task.owner == owner.uid && task.revision == 0L &&
            task.id !in todos.publishing && task.requestedBy.isEmpty() && task.assignee.isEmpty()) {
            add(CreationTarget.Task(task))
        }
        if (ledger && accounts.isNotEmpty()) addAll(bills.entries(owner, accounts, transactions(key).orEmpty(), billImports(key)))
    }
    // 缓存缺项不代表已删除，保存其他类型时须保留尚未核实的编号。
    val stored = old?.ids.orEmpty()
    val links = stored.filter { (kind, id) -> targets.any {
        it.kind == kind && it.id == id && (it !is CreationTarget.Bill || it.mine)
    } }
    val title = if (msg.msgType in setOf("text", "markdown", "quote")) {
        msg.contentMd.lineSequence().firstOrNull { it.isNotBlank() }.orEmpty().trim().take(80)
    } else ""
    val book = CreationBook(title, msg.createdAt, accounts, targets, links, ledger)
    val next = when (change) {
        CreationChange.Load, CreationChange.LoadBills -> return book
        is CreationChange.Unlink -> {
            require(book.linked(change.row.kind) == change.row)
            stored - change.row.kind
        }
        is CreationChange.Link -> {
            val row = change.row
            require(row in targets && row.kind !in stored && (row !is CreationTarget.Bill || row.mine))
            stored + (row.kind to row.id)
        }
        is CreationChange.Add -> {
            val draft = change.draft
            require(draft.kind !in stored && book.duplicates(draft).isEmpty())
            val id = messageKey()
            val target = when (draft) {
                is CreationDraft.Event -> {
                    require(draft.plan.valid())
                    val plan = PersonalPlan(CalendarItem(id, owner.uid, 0, PlanStatus.Private, draft.plan))
                    Snapshot(key, "calendar", codec.encodeToString(plans + plan))
                }
                is CreationDraft.Task -> {
                    require(draft.todo.valid() && !draft.todo.done)
                    val task = TodoItem(id, owner.uid, 0, draft.todo)
                    Snapshot(key, "todos", codec.encodeToString(todos.copy(drafts = todos.drafts + task)))
                }
                is CreationDraft.Bill -> {
                    require(draft.account in accounts)
                    bills.create(owner, draft, id)
                }
            }
            require(target.owner == key && target.payload.encodeToByteArray().size <= 1_500_000)
            put(target)
            stored + (draft.kind to id)
        }
    }
    if (next.isEmpty()) timeline.dropIndex(key, section)
    else put(Snapshot(key, section, codec.encodeToString(CreationLinks(msg.seq, next))))
    return creation(owner, timeline, source, if (ledger) CreationChange.LoadBills else CreationChange.Load, bills)
}

/** 由删除目标的同一事务调用，其他类型即使编号相同也不受影响。 */
internal suspend fun TimelineDao.pruneCreations(key: String, remove: (CreationKind, String) -> Boolean): Unit {
    for (row in creationLinks(key)) {
        val old = codec.decodeFromString<CreationLinks>(row.payload)
        val kept = old.ids.filterNot { (kind, id) -> remove(kind, id) }
        if (kept.size == old.ids.size) continue
        if (kept.isEmpty()) dropIndex(key, row.section)
        else index(row.copy(payload = codec.encodeToString(old.copy(ids = kept))))
    }
}

/** 备份只读取关联目标编号，不导出聊天原文、来源链接或系统日历授权。 */
suspend fun TimelineDao.linkedTargets(key: String, archive: ArchiveDao): Set<String> = buildSet {
    for (row in creationLinks(key)) addAll(codec.decodeFromString<CreationLinks>(row.payload).ids.values)
    archive.read(key, "device-calendar")?.let { raw ->
        codec.decodeFromString<DeviceBook>(raw).links.mapTo(this) { it.item }
    }
}
