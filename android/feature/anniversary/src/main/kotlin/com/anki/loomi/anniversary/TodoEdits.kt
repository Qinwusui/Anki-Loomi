package com.anki.loomi.anniversary

import androidx.compose.runtime.Immutable
import com.anki.loomi.model.*

/** 原始片段只记录位置。用户录入的内容不写入档案。 */
@Immutable
internal data class TextPart(val from: Int, val until: Int, val added: String)

/** 用重新授权的文本还原未改动部分，断线时不保留这些字符。 */
@Immutable
internal class TextEdit(private val parts: List<TextPart>, private val length: Int) {
    fun applyTo(text: String): String = buildString {
        for (part in parts) {
            val start = part.from.coerceAtMost(text.length)
            val end = if (part.until == length && part.from < part.until) text.length else part.until.coerceAtMost(text.length)
            append(text, start, end)
            append(part.added)
        }
    }
}

/** 多段修改也只记录替换文字。按顺序定位复用片段，避免在每次键入时构造二维编辑距离表。 */
internal fun String.changesTo(edited: String): TextEdit? {
    if (edited == this) return null
    val source = this
    val parts = mutableListOf<TextPart>()
    var read = 0
    var typed = 0
    var match = 0
    while (typed < edited.length && read < length) {
        val start = source.indexOf(edited[typed], read)
        if (start < 0) { typed++; continue }
        var size = 0
        while (start + size < length && typed + size < edited.length && source[start + size] == edited[typed + size]) size++
        if (size == 1 && start != read && typed + size != edited.length) { typed++; continue }
        if (typed > match) parts.add(TextPart(0, 0, edited.substring(match, typed)))
        parts.add(TextPart(start, start + size, ""))
        read = start + size
        typed += size
        match = typed
    }
    if (match < edited.length) parts.add(TextPart(0, 0, edited.substring(match)))
    return TextEdit(parts, length)
}

/** 409 重读期间只保留变更项，协作版本和确认状态始终取自新的授权结果。 */
internal class TodoRetry(save: TodoIntent.Save) {
    val id = requireNotNull(save.before).id
    val revision = requireNotNull(save.before).revision
    private val minutes = save.minutes
    private val title: TextEdit?
    private val steps: TextEdit?
    private val toggles: Map<Int, Boolean>
    private val date: String?
    private val time: String?
    private val zone: String?
    private val repeat: Rhythm?
    private val anchor: Int?
    private val done: Boolean?

    init {
        val base = requireNotNull(save.before).task
        val mine = save.task
        title = base.title.changesTo(mine.title)
        steps = base.lines().changesTo(mine.lines())
        toggles = mine.steps.mapIndexedNotNull { i, step ->
            if (step.done != base.steps.getOrNull(i)?.done) i to step.done else null
        }.toMap()
        date = mine.date.takeUnless { it == base.date }
        time = mine.time.takeUnless { it == base.time }
        zone = mine.zone.takeUnless { it == base.zone }
        repeat = mine.repeat.takeUnless { it == base.repeat }
        anchor = mine.anchor.takeUnless { it == base.anchor }
        done = mine.done.takeUnless { it == base.done }
    }

    /** 将改动叠加在获授权的新行上，用户仍需确认后才能写入。 */
    fun preview(current: TodoItem): TodoIntent.Save {
        val base = current.task
        val lines = steps?.applyTo(base.lines())?.let { base.editedSteps(it) } ?: base.steps
        val task = base.copy(title = title?.applyTo(base.title) ?: base.title,
            steps = lines.mapIndexed { i, step -> step.copy(done = toggles[i] ?: step.done) },
            date = date ?: base.date, time = time ?: base.time, zone = zone ?: base.zone,
            repeat = repeat ?: base.repeat, anchor = anchor ?: base.anchor, done = done ?: base.done)
        return TodoIntent.Save(current, task, minutes)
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
