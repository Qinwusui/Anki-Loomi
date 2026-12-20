package com.anki.loomi.anniversary

import androidx.compose.runtime.Immutable
import com.anki.loomi.model.*
import com.anki.loomi.sync.TextEdit

/** 编辑器提交本次会话的来源记录，不从最终标题或清单推断修改。 */
@Immutable
class TodoFormChanges internal constructor(internal val title: TextEdit?, internal val steps: TextEdit?)

/** 409 重读期间只保留变更项，协作版本和确认状态始终取自新的授权结果。 */
internal class TodoRetry(save: TodoIntent.Save) {
    val id = requireNotNull(save.before).id
    val revision = requireNotNull(save.before).revision
    private val minutes = save.minutes
    private val title: TextEdit?
    private val steps: TextEdit?
    val reselect: Boolean
    private val advanceFrom: String?
    private val date: String?
    private val time: String?
    private val zone: String?
    private val repeat: Rhythm?
    private val anchor: Int?
    private val done: Boolean?

    init {
        val base = requireNotNull(save.before).task
        val mine = save.task
        title = save.changes?.title
        steps = save.changes?.steps
        // 完成重复项会整体清空子任务。日期已变化时不再清空另一方的新一期。
        advanceFrom = base.date.takeIf {
            save.changes == null && mine.date != base.date && base.repeat != Rhythm.Once && mine == base.complete()
        }
        // 手动勾选无稳定行标识，遇到并发变化必须由本人逐项重新确认。
        reselect = advanceFrom == null && steps == null && mine.steps != base.steps
        date = mine.date.takeUnless { it == base.date }
        time = mine.time.takeUnless { it == base.time }
        zone = mine.zone.takeUnless { it == base.zone }
        repeat = mine.repeat.takeUnless { it == base.repeat }
        anchor = mine.anchor.takeUnless { it == base.anchor }
        done = mine.done.takeUnless { it == base.done }
    }

    /** 仅显示仍可核实来源的本人输入。删除操作不能落在对方的新文字上。 */
    fun unresolved(current: Todo): String = buildString {
        if (title?.needsReview(current.title) == true) append("标题修改需重新核对。本人输入 · ${title.additions()}\n")
        if (steps?.needsReview(current.lines()) == true) append("子任务修改需重新核对。本人输入 · ${steps.additions()}")
    }

    /** 将改动叠加在获授权的新行上，用户仍需确认后才能写入。 */
    fun preview(current: TodoItem): TodoIntent.Save {
        val base = current.task
        if (advanceFrom != null) {
            val next = if (base.date == advanceFrom && base.repeat != Rhythm.Once && !base.done) base.complete() else base
            return TodoIntent.Save(current, next, minutes)
        }
        val lines = steps?.applyTo(base.lines())?.let { base.editedSteps(it) } ?: base.steps
        val task = base.copy(title = title?.applyTo(base.title) ?: base.title,
            steps = lines,
            date = date ?: base.date, time = time ?: base.time, zone = zone ?: base.zone,
            repeat = repeat ?: base.repeat, anchor = anchor ?: base.anchor, done = done ?: base.done)
        return TodoIntent.Save(current, task, minutes, if (title != null || steps != null) TodoFormChanges(title, steps) else null)
    }
}

/** 编辑器按行显示子任务，保留同名项原有顺序和完成状态。 */
internal fun Todo.lines(): String = steps.joinToString("\n") { it.title }

internal fun Todo.editedSteps(value: String): List<TodoStep> {
    val old = steps.toMutableList()
    return value.lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.take(51).map { label ->
        val index = old.indexOfFirst { it.title == label }
        if (index < 0) TodoStep(label) else old.removeAt(index)
    }.toList()
}
