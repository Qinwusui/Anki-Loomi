package com.anki.loomi.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.LocalSaveableStateRegistry
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.anki.loomi.designsystem.Action
import com.anki.loomi.designsystem.ButtonStyle
import com.anki.loomi.designsystem.FluentButton
import com.anki.loomi.designsystem.FluentSheet
import com.anki.loomi.designsystem.Muted
import com.anki.loomi.model.CycleBook
import com.anki.loomi.model.CycleDay
import com.anki.loomi.model.CyclePeriod
import com.anki.loomi.model.cycleError
import java.time.LocalDate

/** 保留打开时的完整版本，避免使用后来刷新的版本覆盖另一设备的修改。 */
@Immutable
internal sealed interface CycleEdit {
    val original: CycleBook
    val date: LocalDate

    /** 没有已有日期时为补录。 */
    @Immutable
    data class Period(
        override val original: CycleBook, override val date: LocalDate, val previous: CyclePeriod?,
    ) : CycleEdit

    /** 每日记录独立于开始与结束日期。 */
    @Immutable
    data class Day(override val original: CycleBook, override val date: LocalDate) : CycleEdit
}

/** 选中日的可用操作。未结束的记录也可在其他日期直接找到。 */
@Composable
internal fun CycleActions(
    book: CycleBook, selected: LocalDate, today: LocalDate, enabled: Boolean,
    edit: (CycleEdit) -> Unit, save: (CycleBook) -> Unit,
): Unit {
    val open = remember(book) { book.periods.firstOrNull { it.end.isBlank() } }
    val current = remember(book, selected, today) { book.periodAt(selected, today) }
    val day = remember(book, selected) { book.days.firstOrNull { it.date == selected.toString() } }
    val now = today.toString()
    if (selected <= today) {
        if (day != null) Muted("已记录当天感受，点「查看当天」可查看或修改。")
        Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(8.dp)) {
            FluentButton(if (current == null) "补录日期" else "修改日期", ButtonStyle.Tonal,
                Modifier.weight(1f).testTag(if (current == null) "cycle.period.add" else "cycle.period.edit"),
                enabled = enabled) { edit(CycleEdit.Period(book, selected, current)) }
            FluentButton(if (day == null) "记录当天" else "查看当天", ButtonStyle.Tonal,
                Modifier.weight(1f).testTag("cycle.log"), enabled = enabled) { edit(CycleEdit.Day(book, selected)) }
        }
    }
    if (open != null) {
        FluentButton("今天结束", ButtonStyle.Primary, Modifier.fillMaxWidth().testTag("cycle.finish"),
            enabled = enabled) {
            save(book.copy(periods = book.periods.map { if (it == open) it.copy(end = now) else it }))
        }
        Action("补填结束日期 · ${open.start} 开始", "cycle.finish.edit", enabled) {
            edit(CycleEdit.Period(book, today, open))
        }
    } else if (book.periodAt(today, today) == null) {
        FluentButton("今天开始", ButtonStyle.Primary, Modifier.fillMaxWidth().testTag("cycle.start"),
            enabled = enabled) { save(book.copy(periods = book.periods + CyclePeriod(now))) }
    }
}

/** 禁用输入框的系统状态恢复，避免草稿和私人备注写入 Bundle。 */
@Composable
internal fun CycleEditor(
    edit: CycleEdit, state: MyState, close: () -> Unit, save: (CycleBook) -> Unit,
): Unit {
    val original = edit.original
    val title = when (edit) {
        is CycleEdit.Period -> if (edit.previous == null) "补录日期" else "修改日期"
        is CycleEdit.Day -> edit.date.displayDate()
    }
    val stale = state.book?.revision != original.revision
    val enabled = !stale && !state.busy && !state.loading
    FluentSheet(title, close, Modifier.testTag("cycle.editor")) {
        CompositionLocalProvider(LocalSaveableStateRegistry provides null) {
            if (stale) Muted("记录已更新，请关闭后重新打开，避免覆盖其他设备的改动。")
            when (edit) {
                is CycleEdit.Period -> PeriodForm(edit, state.today, enabled, save)
                is CycleEdit.Day -> DailyForm(edit, enabled, save)
            }
            if (state.busy) Muted("正在保存…")
            if (state.error.isNotBlank()) CycleText(state.error)
        }
    }
}

/** 仅在确认后删除，日期和每日感受互不连带。 */
@Composable
internal fun EditButtons(
    enabled: Boolean, error: String?, save: () -> Unit, delete: (() -> Unit)?,
): Unit {
    var confirming by remember { mutableStateOf(false) }
    if (error != null) CycleText(error)
    if (confirming && delete != null) {
        Muted("确定删除这条记录吗？删除后无法恢复。")
        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Action("取消", "cycle.delete.cancel") { confirming = false }
            FluentButton("确认删除", ButtonStyle.Danger, Modifier.testTag("cycle.delete.confirm"),
                enabled = enabled, onClick = delete)
        }
    } else {
        Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(8.dp)) {
            if (delete != null) {
                FluentButton("删除", ButtonStyle.Ghost, Modifier.testTag("cycle.delete"), enabled = enabled) {
                    confirming = true
                }
            }
            FluentButton("保存", ButtonStyle.Primary, Modifier.weight(1f).testTag("cycle.save"),
                enabled = enabled && error == null, onClick = save)
        }
    }
}

/** 开始、结束日期都能单独选择，仍在进行时不写入结束日。 */
@Composable
private fun PeriodForm(
    edit: CycleEdit.Period, today: LocalDate, enabled: Boolean, save: (CycleBook) -> Unit,
): Unit {
    val book = edit.original
    val previous = edit.previous
    var start by remember { mutableStateOf(previous?.start?.let(LocalDate::parse) ?: edit.date) }
    var end by remember {
        mutableStateOf(previous?.end?.takeIf { it.isNotBlank() }?.let(LocalDate::parse) ?: edit.date)
    }
    var ongoing by remember {
        mutableStateOf(previous?.end?.isBlank() ?: (edit.date == today))
    }
    var pickingStart by remember { mutableStateOf(true) }
    val others = remember(edit) { book.periods.filterNot { it == previous } }
    val candidate = remember(start, end, ongoing, others) {
        (others + CyclePeriod(start.toString(), if (ongoing) "" else end.toString())).sortedBy { it.start }
    }
    val error = remember(candidate, today, book) { cycleError(candidate, book.days, today) }
    CycleText("经期从第一天算到最后一天。选中下方日期，再点日历修改。")
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        FluentButton("开始 · $start", if (pickingStart) ButtonStyle.Primary else ButtonStyle.Ghost,
            Modifier.testTag("cycle.edit.start")) { pickingStart = true }
        FluentButton(if (ongoing) "填写结束日期" else "结束 · $end",
            if (!pickingStart) ButtonStyle.Primary else ButtonStyle.Ghost, Modifier.testTag("cycle.edit.end")) {
            ongoing = false
            pickingStart = false
            end = maxOf(start, end)
        }
        FluentButton("仍在进行", if (ongoing) ButtonStyle.Tonal else ButtonStyle.Ghost,
            Modifier.testTag("cycle.edit.ongoing")) {
            ongoing = true
            pickingStart = true
        }
    }
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        DateGrid(if (pickingStart) start else end, today) { date ->
            if (pickingStart) {
                start = date
                if (end < date) end = date
            } else end = date
        }
    }
    if (ongoing) Muted("结束日期留空，之后可点「今天结束」或补填结束日期。")
    if (previous != null) Muted("修改或删除日期会保留每天的感受和备注。")
    EditButtons(enabled, error, save = { save(book.copy(periods = candidate)) },
        delete = if (previous != null) ({ save(book.copy(periods = others)) }) else null)
}
