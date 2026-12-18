package com.anki.loomi.anniversary

import androidx.compose.runtime.Immutable
import com.anki.loomi.model.*
import java.security.MessageDigest

/** 共享字符只记录引用位置，新增字符以负值编码。摘要仅在前台核对原文是否仍一致。 */
@Immutable
internal class TextEdit(
    private val source: ByteArray, private val length: Int, private val positions: IntArray,
) {
    private val first = positions.indexOfFirst { it >= 0 }
    private val last = positions.indexOfLast { it >= 0 }
    private val wrapped = first >= 0 && last - first + 1 == length &&
        (0 until length).all { positions[first + it] == it }

    /** 无法稳定定位的修改只展示本人输入，不向新内容套用旧下标。 */
    fun needsReview(text: String): Boolean = first >= 0 && !wrapped && !source.contentEquals(text.signature())

    fun additions(): String = buildString {
        for (position in positions) if (position < 0) append(position.inv().toChar())
    }

    fun applyTo(text: String): String {
        if (!source.contentEquals(text.signature())) {
            if (first < 0) return additions()
            if (!wrapped) return text
            return buildString {
                for (i in 0 until first) append(positions[i].inv().toChar())
                append(text)
                for (i in last + 1 until positions.size) append(positions[i].inv().toChar())
            }
        }
        return buildString {
            for (position in positions) append(if (position < 0) position.inv().toChar() else text[position])
        }
    }

    /** 只裁剪本次输入事件覆盖的区间，以往键入部分仍保留其来源。 */
    fun references(text: String, displayed: String): IntArray = if (source.contentEquals(text.signature())) positions
        else text.changesTo(displayed)?.positions ?: IntArray(text.length) { it }
}

private fun String.signature(): ByteArray = MessageDigest.getInstance("SHA-256").digest(encodeToByteArray())

/** 单次受控输入的替换范围，优先保留整段原文引用。绝不按子串相似性匹配。 */
internal fun String.changesTo(edited: String, previous: TextEdit? = null,
    selection: IntRange? = null, cursor: Int? = null): TextEdit? {
    if (edited == this) return null
    val old = previous?.applyTo(this) ?: this
    if (old == edited) return previous
    val refs = previous?.references(this, old) ?: IntArray(length) { it }
    val contains = if (old.isEmpty()) -1 else edited.indexOf(old)
    val kept = old.indexOf(edited)
    val result = IntArray(edited.length) { edited[it].code.inv() }
    // 以系统输入事件的选区和新光标定位本次插入，重复字符也不会套在另一处。
    if (selection != null && cursor != null && selection.first in 0..old.length &&
        selection.last in selection.first..old.length && cursor in selection.first..edited.length &&
        old.substring(0, selection.first) == edited.substring(0, selection.first) &&
        old.substring(selection.last) == edited.substring(cursor)) {
        refs.copyInto(result, endIndex = selection.first)
        refs.copyInto(result, cursor, selection.last)
    } else if (contains >= 0) {
        refs.copyInto(result, destinationOffset = contains)
    } else if (kept >= 0) {
        refs.copyInto(result, startIndex = kept, endIndex = kept + edited.length)
    } else {
        val start = old.commonPrefixWith(edited).length
        val tail = old.drop(start).commonSuffixWith(edited.drop(start)).length
        refs.copyInto(result, endIndex = start)
        refs.copyInto(result, edited.length - tail, old.length - tail)
    }
    return TextEdit(signature(), length, result)
}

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
