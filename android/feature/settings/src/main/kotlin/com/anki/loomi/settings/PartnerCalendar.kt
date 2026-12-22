package com.anki.loomi.settings

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.anki.loomi.designsystem.FluentGlassTheme
import com.anki.loomi.designsystem.FluentMoreMenu
import com.anki.loomi.designsystem.Heading
import com.anki.loomi.designsystem.LocalFluentPalette
import com.anki.loomi.designsystem.Muted
import com.anki.loomi.model.*
import java.time.LocalDate

/** 预览和伴侣共用同一只读界面。预测必须由服务端给出，不能从收到的日期补算。 */
@Composable
internal fun PartnerCalendar(
    view: PartnerCycle, today: LocalDate, preview: Boolean, cards: CycleCardTarget? = null,
): Unit {
    if (!view.authorized) return
    // 预览中只有共享设置草稿，还没有获得伴侣视图的发送权限。
    val target = cards?.takeIf { !preview && it.partner }
    var selected by remember(today) { mutableStateOf(today) }
    val fields = view.fields
    val book = remember(view) {
        CycleBook(periods = view.periods.takeIf { CycleField.Period in fields }.orEmpty(), days = view.days)
    }
    val ranges = remember(view) {
        fun allowed(field: CycleField, dates: CyclePeriod?): DayRange? {
            if (field !in fields || dates == null || dates.end.isEmpty()) return null
            return DayRange(LocalDate.parse(dates.start), LocalDate.parse(dates.end))
        }
        CycleStats(null, null, emptyList(),
            allowed(CycleField.Expected, view.expected), allowed(CycleField.Ovulation, view.ovulation),
            allowed(CycleField.Fertile, view.fertile), "")
    }
    val day = remember(selected, book.days) { book.days.firstOrNull { it.date == selected.toString() } }
    Column(Modifier.fillMaxWidth().testTag(if (preview) "cycle.preview.calendar" else "cycle.shared.calendar"),
        verticalArrangement = Arrangement.spacedBy(8.dp)) {
        if (preview) Heading("伴侣看到的内容")
        CycleText("可见内容 · " + fields.joinToString("、") { it.label })
        if (view.visibleFrom.isNotBlank()) Muted("实际记录自 ${view.visibleFrom} 起可见")
        ranges.ovulation?.let { CycleText("预计排卵期  ${it.label()}") }
        ranges.fertile?.let { CycleText("预计易孕期  ${it.label()}") }
        if (fields.any { it in listOf(CycleField.Expected, CycleField.Ovulation, CycleField.Fertile) }) {
            if (ranges.expected == null && ranges.ovulation == null && ranges.fertile == null)
                Muted("暂无可见的推算结果")
            CycleText("推算不能确认排卵，也不能用于避孕。")
            if (target != null) StatsCardEntry(target, ranges, view)
        }
        CycleCalendar(book, ranges, today, selected, true, { selected = it }, view, target) { card ->
            if (day != null) SharedDay(day, fields)
            if (card != null) FluentMoreMenu(listOf(card), tag = "cycle.partner.day.menu")
        }
    }
}

/** 只展示允许且有值的项。备注始终按纯文本渲染，不将用户文字转换成链接。 */
@Composable
private fun SharedDay(day: CycleDay, fields: List<CycleField>) {
    val palette = LocalFluentPalette.current
    fields.forEach { field ->
        val value = when (field) {
            CycleField.Flow -> day.flow
            CycleField.Spotting -> if (day.spotting) "有" else ""
            CycleField.Pain -> day.pain?.let { "$it / 10" }.orEmpty()
            CycleField.Symptoms -> day.symptoms.joinToString("、")
            CycleField.Mood -> day.mood
            CycleField.Impact -> day.impact
            CycleField.Note -> day.note
            CycleField.Period, CycleField.Expected, CycleField.Ovulation, CycleField.Fertile -> ""
        }
        if (value.isNotBlank()) {
            Row(Modifier.fillMaxWidth().testTag("cycle.shared." + field.wire),
                horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                CycleText(field.label)
                Text(value, modifier = Modifier.weight(1f), color = palette.textPrimary,
                    fontSize = 14.sp, lineHeight = 21.sp, fontWeight = FontWeight.Medium)
            }
        }
    }
}

/** 使用虚构授权预览伴侣日历的只读状态。 */
@Preview(widthDp = 360)
@Composable
private fun PartnerCalendarPreview(): Unit {
    val today = LocalDate.of(2026, 5, 10)
    val view = PartnerCycle(authorized = true, fields = listOf(CycleField.Period),
        periods = listOf(CyclePeriod("2026-05-08")))
    FluentGlassTheme { CycleGlossary { PartnerCalendar(view, today, preview = true) } }
}
