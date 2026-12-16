package com.anki.loomi.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material3.Icon
import androidx.compose.runtime.Composable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.anki.loomi.designsystem.ButtonStyle
import com.anki.loomi.designsystem.FluentButton
import com.anki.loomi.designsystem.FluentGlassTheme
import com.anki.loomi.designsystem.Heading
import com.anki.loomi.designsystem.LocalFluentPalette
import com.anki.loomi.designsystem.Muted
import com.anki.loomi.model.CycleField
import com.anki.loomi.model.CycleHistory
import com.anki.loomi.model.CycleScope
import com.anki.loomi.model.defaultCycleScope
import java.time.LocalDate

/** 两列勾选，最后一项备注独占一行，避免将备注与普通感受混淆。 */
private val fieldRows = CycleField.entries.chunked(2)

/** [draft] 只包含主动选择的字段，切换日期范围不会重设字段。 */
@Composable
internal fun SharingFields(
    draft: CycleScope, today: LocalDate, enabled: Boolean, change: (CycleScope) -> Unit,
): Unit {
    fieldRows.forEach { fields ->
        if (fields.first() == CycleField.Period) Heading("日期与推算")
        if (fields.first() == CycleField.Flow) Heading("每天的记录")
        Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(8.dp)) {
            for (field in fields) {
                FieldChoice(field, field in draft.fields, enabled, Modifier.weight(1f)) { checked ->
                    val next = if (checked) draft.fields + field else draft.fields - field
                    change(draft.copy(fields = CycleField.entries.filter { it in next }))
                }
            }
        }
    }
    if (CycleField.Note in draft.fields) Muted("备注会共享全文，包括今后新写的内容。")
    Heading("记录从哪天开始可见")
    HistoryPicker(draft, today, enabled, change)
    CycleText("每天的记录会带上日期。即使不共享推算，对方也可能从日期推测你的月经周期。")
    CycleText("推算会参考完整记录，只共享勾选的结果。下次月经预测指可能开始的日期范围。")
    Muted("你可以随时停止共享，已看过的内容无法收回。解除配对或进入冷静期后会自动停止共享。")
}

/** [field] 的方框与文字共用一个勾选区域，文字里的术语链接只负责打开解释。 */
@Composable
private fun FieldChoice(
    field: CycleField, checked: Boolean, enabled: Boolean, modifier: Modifier, change: (Boolean) -> Unit,
): Unit {
    val p = LocalFluentPalette.current
    val shape = remember { RoundedCornerShape(13.dp) }
    val box = remember { RoundedCornerShape(5.dp) }
    val fill = if (checked) p.primary.copy(.13f) else p.textPrimary.copy(.06f)
    Row(modifier.testTag("cycle.field.${field.wire}").clip(shape).background(fill)
        .toggleable(checked, enabled, Role.Checkbox, onValueChange = change)
        .heightIn(min = 48.dp).padding(horizontal = 10.dp, vertical = 6.dp),
        Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
        Box(Modifier.size(20.dp).border(1.5.dp, if (checked) p.primary else p.textSecondary, box),
            contentAlignment = Alignment.Center) {
            if (checked) Icon(Icons.Rounded.Check, null, Modifier.size(16.dp), tint = p.primary)
        }
        CycleText(field.label)
    }
}

/** 沿用已有固定起点；只有重新选择范围或自选日期才改用当前时区。 */
@Composable
private fun HistoryPicker(
    draft: CycleScope, today: LocalDate, enabled: Boolean, change: (CycleScope) -> Unit,
): Unit {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        for (history in CycleHistory.entries) {
            val active = history == draft.history
            val label = if (active && history == CycleHistory.Since && draft.start != today.toString()) {
                "自 ${draft.start} 起"
            } else history.label
            FluentButton(if (active) "✓ $label" else label,
                if (active) ButtonStyle.Primary else ButtonStyle.Ghost,
                Modifier.testTag("cycle.history.${history.wire}").semantics { selected = active }, enabled = enabled) {
                if (!active) {
                    val start = when (history) {
                        CycleHistory.Since, CycleHistory.Custom -> today.toString()
                        CycleHistory.Last3, CycleHistory.Last6, CycleHistory.All -> ""
                    }
                    change(draft.copy(history = history, start = start, offsetMinutes = defaultCycleScope(today).offsetMinutes))
                }
            }
        }
    }
    if (draft.history == CycleHistory.Since && draft.start != today.toString()) {
        FluentButton("改从今天起", ButtonStyle.Tonal, Modifier.testTag("cycle.history.reset"), enabled = enabled) {
            change(defaultCycleScope(today).copy(fields = draft.fields))
        }
    }
    if (draft.history == CycleHistory.Custom) {
        val date = remember(draft.start) { LocalDate.parse(draft.start) }
        DateGrid(date, today) { picked ->
            if (enabled && picked != date) {
                change(draft.copy(start = picked.toString(), offsetMinutes = defaultCycleScope(today).offsetMinutes))
            }
        }
    }
}

/** 窄屏预览，验证术语链接、选择方框和日期范围的换行。 */
@Preview(widthDp = 320, heightDp = 980)
@Composable
private fun SharingFieldsPreview(): Unit {
    val today = remember { LocalDate.of(2026, 12, 16) }
    val draft = remember { defaultCycleScope(today) }
    FluentGlassTheme {
        CycleGlossary {
            Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(10.dp)) {
                SharingFields(draft, today, true) {}
            }
        }
    }
}
