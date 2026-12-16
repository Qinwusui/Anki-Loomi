package com.anki.loomi.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.anki.loomi.designsystem.Action
import com.anki.loomi.designsystem.ButtonStyle
import com.anki.loomi.designsystem.FluentButton
import com.anki.loomi.designsystem.FluentGlassTheme
import com.anki.loomi.designsystem.FluentInput
import com.anki.loomi.designsystem.Muted
import com.anki.loomi.model.CycleBook
import com.anki.loomi.model.CycleDay
import com.anki.loomi.model.CycleField
import com.anki.loomi.model.CycleHistory
import com.anki.loomi.model.cycleError
import com.anki.loomi.model.visibleFrom
import java.time.LocalDate
import java.time.ZoneOffset

private val amounts = listOf("没有", "偏少", "和平时一样", "偏多")
private val feelings = listOf("肚子痛", "腰酸", "头痛", "肚子胀", "胸部发胀", "容易累", "想吐", "睡不好")

/** 仅列出本表单能填写的字段。备注单独提示，避免展开输入后看不到授权状态。 */
private val dailyFields = listOf(
    CycleField.Flow, CycleField.Pain, CycleField.Spotting, CycleField.Symptoms, CycleField.Mood, CycleField.Impact,
)

/** [summary] 供表单顶部展示，[note] 始终显示在备注输入框旁。 */
@Immutable
private data class DayVisibility(val summary: String, val note: String)

/** 根据 [today] 计算授权时段，再按正在编辑的日期判断。授权不明时不承诺隐私范围。 */
private fun CycleEdit.Day.visibility(today: LocalDate, unknown: Boolean): DayVisibility {
    val scope = original.scope
    if (unknown || (original.sharing && scope == null)) {
        return DayVisibility("暂时无法确认分享范围，填写的内容可能对伴侣可见。", "备注可能对伴侣可见。")
    }
    // 滚动范围以授权时的时区为准，避免旅行或换时区后误判边界日的备注可见性。
    val grantDay = when (scope?.history) {
        CycleHistory.Last3, CycleHistory.Last6 -> LocalDate.now(ZoneOffset.ofTotalSeconds(scope.offsetMinutes * 60))
        CycleHistory.Since, CycleHistory.Custom, CycleHistory.All, null -> today
    }
    val from = scope?.visibleFrom(grantDay)
    val fields = if (from != null && date < from) emptyList() else scope?.fields.orEmpty()
    val shared = dailyFields.filter { it in fields }.joinToString("、") { it.label }
    val noteShared = CycleField.Note in fields
    val note = if (noteShared) "这一天的备注会与伴侣分享。" else "这一天的备注不分享。"
    val summary = when {
        shared.isNotEmpty() -> "填写的${shared}会与伴侣分享。$note"
        noteShared -> "这一天的记录中，只有备注会与伴侣分享。"
        else -> "这一天的感受和备注都不与伴侣分享。"
    }
    return DayVisibility(summary, note)
}

/** [edit] 的整份草稿只保留在内存中，收起选填项或查看词条均不清除输入。 */
@Composable
internal fun ColumnScope.DailyForm(
    edit: CycleEdit.Day, today: LocalDate, sharingUnknown: Boolean, enabled: Boolean, save: (CycleBook) -> Unit,
): Unit {
    val book = edit.original
    val visibility = remember(edit, today, sharingUnknown) { edit.visibility(today, sharingUnknown) }
    val empty = remember(edit.date) { CycleDay(edit.date.toString()) }
    val previous = remember(edit) { book.days.firstOrNull { it.date == empty.date } }
    val others = remember(edit) { book.days.filterNot { it.date == empty.date } }
    var day by remember(edit) { mutableStateOf(previous ?: empty) }
    var expanded by remember(edit) { mutableStateOf(false) }
    val error = remember(day) {
        cycleError(emptyList(), listOf(day), edit.date)
    }
    EditorFields {
        CycleText(visibility.summary, Modifier.testTag("cycle.day.visibility"))
        Muted("每项都可以跳过，再点一次可取消选择。")
        CycleText("经量")
        Options {
            amounts.forEachIndexed { index, amount ->
                Choice(amount, "flow.$index", day.flow == amount) {
                    day = day.copy(flow = if (day.flow == amount) "" else amount)
                }
            }
        }
        CycleText("疼痛程度 · 0 不痛，10 最痛")
        Options {
            for (score in 0..10) {
                Choice(score.toString(), "pain.$score", day.pain == score) {
                    day = day.copy(pain = score.takeUnless { it == day.pain })
                }
            }
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            CycleText("点滴出血")
            Choice(if (day.spotting) "已记录" else "有，记一下", "spotting", day.spotting) {
                day = day.copy(spotting = !day.spotting)
            }
        }
        Muted("单独记录少量血迹不会新增开始日期。")
        Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
            CycleText("症状、心情、生活影响和备注", Modifier.weight(1f))
            val filled = day.symptoms.isNotEmpty() || day.mood.isNotBlank() || day.impact.isNotBlank() ||
                day.note.isNotBlank()
            val label = when {
                expanded -> "收起"
                filled -> "已填写 · 展开"
                else -> "展开选填"
            }
            Action(label, "cycle.more") { expanded = !expanded }
        }
        if (expanded) {
            CycleText("症状 · 可多选")
            // 保留旧记录中的自定义症状，取消后仍可重新选回。
            val symptoms = remember(previous) { (feelings + previous?.symptoms.orEmpty()).distinct() }
            Options {
                symptoms.forEachIndexed { index, label ->
                    val checked = label in day.symptoms
                    Choice(label, "symptom.$index", checked) {
                        day = day.copy(symptoms = if (checked) day.symptoms - label else day.symptoms + label)
                    }
                }
            }
            FluentInput("心情，如平静、烦躁（选填）", day.mood, Modifier.testTag("cycle.mood")) {
                day = day.copy(mood = it)
            }
            FluentInput("对生活的影响，如请假、睡不好（选填）", day.impact, Modifier.testTag("cycle.impact")) {
                day = day.copy(impact = it)
            }
            Muted(visibility.note, Modifier.testTag("cycle.note.visibility"))
            FluentInput("备注（选填，最多 1000 字）", day.note, Modifier.testTag("cycle.note"), lines = 5) {
                day = day.copy(note = it)
            }
        }
    }
    EditButtons(enabled, if (day == empty) "请先填写至少一项" else error,
        save = { save(book.copy(days = (others + day).sortedBy { it.date })) },
        delete = if (previous != null) ({ save(book.copy(days = others)) }) else null)
}

/** 预览窄屏的可滚动字段区和固定保存操作。 */
@Preview(widthDp = 320, heightDp = 480)
@Composable
private fun DailyFormPreview(): Unit {
    val edit = remember { CycleEdit.Day(CycleBook(), LocalDate.of(2026, 12, 16)) }
    FluentGlassTheme {
        CycleGlossary {
            Column(verticalArrangement = Arrangement.spacedBy(12.dp)) {
                DailyForm(edit, edit.date, sharingUnknown = false, enabled = true) {}
            }
        }
    }
}

/** 按内容自然换行，适配大字体和窄屏。 */
@Composable
private fun Options(content: @Composable () -> Unit): Unit {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        content()
    }
}

/** 选中项带勾，避免单靠颜色传达状态。 */
@Composable
private fun Choice(label: String, tag: String, checked: Boolean, toggle: () -> Unit): Unit {
    FluentButton(if (checked) "✓ $label" else label, if (checked) ButtonStyle.Primary else ButtonStyle.Ghost,
        Modifier.testTag("cycle.$tag"), onClick = toggle)
}
