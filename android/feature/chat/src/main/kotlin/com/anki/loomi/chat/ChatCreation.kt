package com.anki.loomi.chat

import androidx.compose.runtime.Immutable
import com.anki.loomi.model.*
import com.anki.loomi.sync.*
import java.time.Clock
import java.time.ZoneId
import java.time.ZonedDateTime
import kotlinx.coroutines.*

/** 预览只住在聊天会话内。金额手填，拒绝科学计数法及超过分的精度。 */
@Immutable data class CreationForm(
    val kind: CreationKind = CreationKind.Task, val title: String = "",
    val day: String = "", val start: String = "", val end: String = "", val zone: String = "",
    val list: String = "购物清单", val quantity: String = "1", val unit: String = "件",
    val account: Account? = null, val amount: String = "", val income: Boolean = false,
    val category: String = "其他", val time: String = "",
) {
    /** 未填完或无效时只允许编辑和取消。 */
    fun draft(): CreationDraft? {
        val text = title.trim()
        if (text.isEmpty() || text.length > 80 || text.any(Char::isISOControl)) return null
        return when (kind) {
            CreationKind.Event -> {
                val plan = Plan(text, day.trim(), start.trim(), end.trim(), zone)
                if (plan.valid()) CreationDraft.Event(plan) else null
            }
            CreationKind.Task -> CreationDraft.Task(Todo(text))
            CreationKind.Shop -> {
                val task = Todo(text, shopping = Product(list.trim(), quantity.trim(), unit.trim()))
                if (task.valid()) CreationDraft.Task(task) else null
            }
            CreationKind.Bill -> {
                val target = account ?: return null
                if (!amount.matches(Regex("[0-9]{1,12}([.][0-9]{1,2})?")) ||
                    category.trim().length !in 1..100 || zone !in ZoneId.getAvailableZoneIds()) return null
                val cents = amount.toBigDecimal().movePointRight(2).longValueExact()
                if (cents <= 0) return null
                CreationDraft.Bill(text, target, cents, if (income) "income" else "expense",
                    category.trim(), time.trim().ledgerSeconds(ZoneId.of(zone)) ?: return null)
            }
        }
    }
}

/** 仅打开时给默认日期、消息时间和首个可写账户。刷新保留已编辑字段。 */
internal fun CreationBook.form(clock: Clock): CreationForm {
    val begin = ZonedDateTime.now(clock).plusHours(1).withMinute(0).withSecond(0).withNano(0)
    val time = if (seconds > 0) seconds else clock.instant().epochSecond
    return CreationForm(links.keys.lastOrNull() ?: CreationKind.Task, suggestion, begin.toLocalDate().toString(),
        begin.toLocalTime().toString(), begin.plusHours(1).toLocalTime().toString(), clock.zone.id,
        account = accounts.firstOrNull(), time = time.ledgerTime(clock.zone))
}

/** 提交时防止重复点击。返回或撤回会清空预览及其来源。 */
@Immutable data class CreationView(
    val source: ChatSource? = null, val book: CreationBook? = null, val form: CreationForm = CreationForm(),
    val busy: Boolean = false, val note: String = "", val failed: Boolean = false,
)

/** 每项写入都携带在界面上核对过的内容。 */
sealed interface CreationAction {
    data class Open(val source: ChatSource) : CreationAction
    data class Edit(val form: CreationForm) : CreationAction
    data class Apply(val change: CreationChange) : CreationAction
    data object Close : CreationAction
}

/** 共享聊天宿主的会话观察和任务作用域。 */
internal class ChatCreation(
    private val member: Membership, private val sync: Sync, private val bills: ChatBills,
    private val state: () -> CreationView, private val reduce: (CreationView) -> Unit,
    private val launch: (suspend CoroutineScope.() -> Unit) -> Job,
) {
    private var job: Job? = null

    fun clear(): Unit {
        job?.cancel()
        reduce(CreationView())
    }

    fun accept(action: CreationAction, session: String): Unit {
        val current = state()
        if (current.busy && (current.book != null || action != CreationAction.Close)) return
        when (action) {
            CreationAction.Close -> clear()
            is CreationAction.Open -> {
                if (current.source == null) load(CreationView(source = action.source), session, CreationChange.Load)
            }
            is CreationAction.Edit -> {
                val book = current.book ?: return
                val edited = current.copy(form = action.form, note = "", failed = false)
                if (action.form.kind == CreationKind.Bill && !book.billsLoaded) {
                    load(edited, session, CreationChange.LoadBills)
                } else reduce(edited)
            }
            is CreationAction.Apply -> {
                val change = action.change
                if (change is CreationChange.Add && current.form.draft() != change.draft) return
                if (change is CreationChange.Link && current.book?.targets?.contains(change.row) != true) return
                if (change is CreationChange.Unlink && current.book?.linked(change.row.kind) != change.row) return
                if (change == CreationChange.Load && current.form.kind == CreationKind.Bill) {
                    load(current, session, CreationChange.LoadBills)
                } else load(current, session, change)
            }
        }
    }

    private fun load(view: CreationView, session: String, change: CreationChange) {
        val source = view.source ?: return
        reduce(view.copy(busy = true, note = "", failed = false))
        job = launch {
            try {
                val book = sync.chatCreation(member.key, session, source, change, bills)
                ensureActive()
                val form = if (view.book == null) book.form(Clock.systemDefaultZone()) else view.form
                val note = when (change) {
                    CreationChange.Load, CreationChange.LoadBills -> ""
                    is CreationChange.Add -> "已保存并关联"
                    is CreationChange.Link -> "已关联，未新增记录"
                    is CreationChange.Unlink -> "已解绑，原事项仍保留"
                }
                reduce(CreationView(source, book, form, note = note))
            } catch (cancelled: CancellationException) {
                throw cancelled
            } catch (e: Exception) {
                ensureActive()
                if (e is RequestFailure && e.status in setOf(401, 403, 410)) clear()
                else reduce(view.copy(busy = false, failed = true, note = "未能确认，请刷新后核对原消息和事项"))
            }
        }
    }
}
