package com.anki.loomi.sync

import androidx.compose.runtime.Immutable
import com.anki.loomi.model.*
import java.security.MessageDigest
import java.time.LocalDate
import java.time.ZoneId
import kotlinx.serialization.Serializable
import kotlinx.serialization.encodeToString

/** 只有原配对已同步事项的普通修改可入队。没有创建、发布、邀请、删除或扣款动作。 */
@Serializable
sealed interface EditBody {
    val id: String
    val revision: Long
}

/** 本人未共享日程。重复事项仅检查本次改动涉及的例外，避免用首期日期判过期。 */
@Immutable @Serializable
data class EventEdit(val before: CalendarItem, val plan: Plan) : EditBody {
    override val id: String get() = before.id
    override val revision: Long get() = before.revision

    /** 检查原期次及目标期次，兼容跨午夜、改期及来源时区。 */
    fun expired(at: Long): Boolean {
        fun Plan.ended(anchor: String): Boolean {
            val day = LocalDate.parse(changes.singleOrNull { it.anchor == anchor }?.date?.ifEmpty { null } ?: anchor)
            return occurrences(day, day, ZoneId.of(zone)).any { it.anchor.toString() == anchor && it.end.toEpochSecond() <= at }
        }
        val changed = (plan.changes - before.plan.changes.toSet()) + (before.plan.changes - plan.changes.toSet())
        return (plan.rhythm == Rhythm.Once && plan.ended(plan.date)) ||
            (before.plan.rhythm == Rhythm.Once && before.plan.ended(before.plan.date)) ||
            changed.any { before.plan.ended(it.anchor) || plan.ended(it.anchor) }
    }
}

/** 仅比较语义字段。摘要用于丢回执时判断另一台设备看到的版本是否已应用本次操作。 */
internal fun Todo.receipt(): String = MessageDigest.getInstance("SHA-256")
    .digest(codec.encodeToString(this).encodeToByteArray()).joinToString("") { "%02x".format(it) }

/** 共享待办仅记录本人所改字段及位置，不保留对方的标题、子任务原文。 */
@Immutable @Serializable
@ConsistentCopyVisibility
data class TaskEdit internal constructor(
    override val id: String, override val revision: Long, val expected: String,
    val title: TextEdit?, val steps: TextEdit?, val check: Int?, val complete: Boolean,
    val date: String?, val time: String?, val zone: String?, val repeat: Rhythm?, val anchor: Int?,
) : EditBody {
    /** 只在原版本重建。重排后的勾选、重复任务推进都不得套在新版本上。 */
    fun apply(row: TodoItem): Todo? {
        if (row.id != id || row.revision != revision || !row.ordinary()) return null
        val original = row.task
        val next = when {
            complete -> original.complete()
            check != null -> original.copy(steps = original.steps.mapIndexed { index, value ->
                if (index == check) value.copy(done = !value.done) else value
            })
            else -> {
                val lines = original.steps.joinToString("\n") { it.title }
                val old = original.steps.toMutableList()
                val children = steps?.applyTo(lines)?.lineSequence()?.map { it.trim() }?.filter { it.isNotEmpty() }?.map { name ->
                    val index = old.indexOfFirst { it.title == name }
                    if (index < 0) TodoStep(name) else old.removeAt(index)
                }?.toList()
                original.copy(title = title?.applyTo(original.title)?.trim() ?: original.title,
                    steps = children ?: original.steps, date = date ?: original.date, time = time ?: original.time,
                    zone = zone ?: original.zone, repeat = repeat ?: original.repeat, anchor = anchor ?: original.anchor)
            }
        }
        return next.takeIf { it.valid() && it.receipt() == expected }
    }
}

/** 正在指派的修改会取消邀请，只能由在线的本人直接操作。 */
fun TodoItem.ordinary(): Boolean = revision > 0 && requestedBy.isEmpty() && task.shopping == null && order.isEmpty()

/** 从点击保存时已验证的表单生成可持久化差异。 */
fun taskEdit(row: TodoItem, next: Todo, title: TextEdit?, steps: TextEdit?): TaskEdit {
    val old = row.task
    require(row.ordinary() && old != next && next.valid())
    val complete = title == null && steps == null && next == old.complete()
    val check = if (steps == null && !complete) old.steps.indices.singleOrNull { old.steps[it] != next.steps.getOrNull(it) } else null
    return TaskEdit(row.id, row.revision, next.receipt(), title, steps, check, complete,
        next.date.takeUnless { it == old.date }, next.time.takeUnless { it == old.time },
        next.zone.takeUnless { it == old.zone }, next.repeat.takeUnless { it == old.repeat },
        next.anchor.takeUnless { it == old.anchor }).also { require(it.apply(row) == next) }
}

/** 已提交与需本人介入严格分离，重连只消费 Queued。 */
@Serializable enum class EditState { Queued, Failed, Conflict, Removed, Expired }

/** 一份提交对应一个不可复用的本机编号，提醒设置不随请求外发。 */
@Immutable @Serializable
data class LifeEdit(val body: EditBody, val minutes: Int, val atStart: Boolean = false,
    val token: String = messageKey(), val state: EditState = EditState.Queued)

/** 本人处理指定提交，重试仍须核对原版本。 */
enum class EditChoice { Retry, Discard, Copy }
