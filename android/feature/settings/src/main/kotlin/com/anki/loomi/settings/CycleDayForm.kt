package com.anki.loomi.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.anki.loomi.designsystem.ButtonStyle
import com.anki.loomi.designsystem.FluentButton
import com.anki.loomi.designsystem.FluentInput
import com.anki.loomi.designsystem.Muted
import com.anki.loomi.model.CycleBook
import com.anki.loomi.model.CycleDay
import com.anki.loomi.model.cycleError

private val amounts = listOf("没有", "偏少", "和平时一样", "偏多")
private val feelings = listOf("肚子痛", "腰酸", "头痛", "肚子胀", "胸部发胀", "容易累", "想吐", "睡不好")

/** 当天的私密感受均为选填，表单只在内存中保留一份草稿。 */
@Composable
internal fun DailyForm(edit: CycleEdit.Day, enabled: Boolean, save: (CycleBook) -> Unit): Unit {
    val book = edit.original
    val empty = remember(edit.date) { CycleDay(edit.date.toString()) }
    val previous = remember(edit) { book.days.firstOrNull { it.date == empty.date } }
    val others = remember(edit) { book.days.filterNot { it.date == empty.date } }
    var day by remember(edit) { mutableStateOf(previous ?: empty) }
    val error = remember(day) {
        cycleError(emptyList(), listOf(day), edit.date)
    }
    Muted("只对你可见 · 每一项都可以跳过，再点一次可取消选择。")
    CycleText("经量")
    Options {
        amounts.forEachIndexed { index, amount ->
            Choice(amount, "flow.$index", day.flow == amount) {
                day = day.copy(flow = if (day.flow == amount) "" else amount)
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
    CycleText("疼痛程度 · 0 不痛，10 最痛")
    Options {
        for (score in 0..10) {
            Choice(score.toString(), "pain.$score", day.pain == score) {
                day = day.copy(pain = score.takeUnless { it == day.pain })
            }
        }
    }
    CycleText("症状 · 可多选")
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
    FluentInput("私人备注（选填，最多 1000 字）", day.note, Modifier.testTag("cycle.note"), lines = 5) {
        day = day.copy(note = it)
    }
    EditButtons(enabled, if (day == empty) "请先填写至少一项" else error,
        save = { save(book.copy(days = (others + day).sortedBy { it.date })) },
        delete = if (previous != null) ({ save(book.copy(days = others)) }) else null)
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
