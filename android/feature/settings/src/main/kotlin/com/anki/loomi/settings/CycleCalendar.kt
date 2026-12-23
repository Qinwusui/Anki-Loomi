package com.anki.loomi.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ChevronLeft
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.anki.loomi.designsystem.ButtonStyle
import com.anki.loomi.designsystem.FluentButton
import com.anki.loomi.designsystem.FluentGlassTheme
import com.anki.loomi.designsystem.FluentIconButton
import com.anki.loomi.designsystem.FluentMenuItem
import com.anki.loomi.designsystem.GlassCard
import com.anki.loomi.designsystem.Heading
import com.anki.loomi.designsystem.LocalFluentPalette
import com.anki.loomi.designsystem.Muted
import com.anki.loomi.model.CycleBook
import com.anki.loomi.model.CycleField
import com.anki.loomi.model.PartnerCycle
import com.anki.loomi.model.CyclePeriod
import com.anki.loomi.model.CycleStats
import com.anki.loomi.model.DayRange
import com.anki.loomi.model.cycleStats
import java.time.LocalDate
import java.time.YearMonth
import java.time.temporal.ChronoUnit

/** 统一日期展示，跨年或历史记录始终保留年份。 */
internal fun LocalDate.displayDate(): String = "${year}年${monthValue}月${dayOfMonth}日"

/** 同一天只显示一次，跨年区间显示完整年份。 */
internal fun DayRange.label(): String = when {
    start == end -> start.displayDate()
    start.year != end.year -> "${start.displayDate()} 至 ${end.displayDate()}"
    else -> "${start.displayDate()} 至 ${end.monthValue}月${end.dayOfMonth}日"
}

/** 开放区间只着色至今天。 */
internal fun CycleBook.periodAt(date: LocalDate, today: LocalDate): CyclePeriod? {
    if (date > today) return null
    val key = date.toString()
    return periods.firstOrNull { key >= it.start && (it.end.isEmpty() || key <= it.end) }
}

/** 每日标记可重叠。伴侣日历的输入已去掉私人数据。 */
@Immutable
private data class Marks(
    val actual: Boolean = false,
    val expected: Boolean = false,
    val fertile: Boolean = false,
    val ovulation: Boolean = false,
    val logged: Boolean = false,
) {
    /** 读屏与选中日摘要共享同一组描述。 */
    fun labels(): String = buildList {
        if (actual) add("经期")
        if (expected) add("预计开始")
        if (fertile) add("预计易孕期")
        if (ovulation) add("预计排卵期")
        if (logged) add("有记录")
    }.joinToString(" · ")
}

/** 包括区间首尾两天。 */
private fun DayRange?.covers(date: LocalDate): Boolean = this != null && date in start..end

/** 为整月预先提取的只读数据。 */
@Immutable
private data class MonthMarks(val days: Map<LocalDate, Marks>)

/** 一个月只处理一次记录列表，换选中日不重新扫描。 */
private fun monthMarks(month: YearMonth, today: LocalDate, book: CycleBook, stats: CycleStats): MonthMarks {
    val logged = book.days.mapTo(mutableSetOf()) { it.date }
    return MonthMarks((1..month.lengthOfMonth()).associate { day ->
        val date = month.atDay(day)
        date to Marks(book.periodAt(date, today) != null, stats.expected.covers(date),
            stats.fertile.covers(date), stats.ovulation.covers(date), date.toString() in logged)
    })
}

/** 实际记录、推算和操作共用选中日 [selected]。仅有 [cards] 时提供发到私语入口。 */
@Composable
internal fun CycleCalendar(
    book: CycleBook, stats: CycleStats, today: LocalDate, selected: LocalDate, partner: Boolean,
    select: (LocalDate) -> Unit, sharedView: PartnerCycle? = null, cards: CycleCardTarget?,
    actions: @Composable (FluentMenuItem?) -> Unit,
): Unit {
    val p = LocalFluentPalette.current
    val month = YearMonth.from(selected)
    // 实际记录受授权地日界约束，今日高亮仍按查看者的本地日期。
    val through = remember(sharedView?.visibleThrough, today, book.periods) {
        sharedView?.visibleThrough?.takeIf { it.isNotEmpty() }?.let(LocalDate::parse)
            ?: maxOf(today, book.periods.lastOrNull()?.end?.takeIf { it.isNotEmpty() }?.let(LocalDate::parse) ?: today)
    }
    val marks = remember(month, through, book, stats) { monthMarks(month, through, book, stats) }
    val period = remember(selected, book, through) { book.periodAt(selected, through) }
    GlassCard(if (partner) "伴侣的日历 · 只读" else "我的日历", "cycle.calendar") {
        if (partner) stats.expected?.let {
            val label = if (it.end < today) "已过预计开始范围" else "下次月经可能开始于"
            CycleText("$label ${it.label()}")
        }
        CalendarGrid(selected, today, select, marks)
        FlowRow(horizontalArrangement = Arrangement.spacedBy(12.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            if (!partner || sharedView?.fields?.contains(CycleField.Period) == true)
                Legend("经期", p.loveAccent, "period")
            if (stats.expected != null) Legend("预计开始", p.primary, "expected")
            if (stats.fertile != null) Legend("预计易孕期", p.success, "fertile")
            if (stats.ovulation != null) Legend("预计排卵期", p.secondary, "ovulation")
            if (!partner || book.days.isNotEmpty()) Legend("有记录", p.warning, "logged")
        }
        Muted("点下划线看解释 · 点日期查看详情")
        val summary = marks.days[selected]?.labels().orEmpty()
        Heading(selected.displayDate() + if (selected == today) " · 今天" else "")
        if (summary.isNotEmpty()) CycleText(summary)
        if (!partner && (stats.ovulation != null || stats.fertile != null)) {
            CycleText("日期推算无法确认排卵，也不能用于避孕。")
        }
        if (period != null) {
            val first = LocalDate.parse(period.start)
            val day = ChronoUnit.DAYS.between(first, selected) + 1
            val end = if (period.end.isBlank()) "仍在进行" else LocalDate.parse(period.end).displayDate() + "结束"
            val duration = if (partner) "" else "第 $day 天 · "
            val clipped = sharedView?.clippedStart == true && period == book.periods.firstOrNull()
            Muted(if (clipped) "从${first.displayDate()}起可见，$end" else "$duration${first.displayDate()}开始，$end")
        } else if (summary.isEmpty()) {
            Muted(when {
                partner -> "当天没有可见内容"
                selected > today -> "这一天还没到"
                else -> "当天没有记录"
            })
        }
        DayCardEntry(cards, book, selected, today, sharedView, content = actions)
    }
}

/** 图例色点和网格下标一致。 */
@Composable
private fun Legend(label: String, color: Color, tag: String): Unit {
    Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        Dot(color)
        CycleText(label, Modifier.testTag("cycle.term.$tag"))
    }
}

/** 编辑时复用同一网格，禁止选中未来日期。 */
@Composable
internal fun DateGrid(selected: LocalDate, today: LocalDate, select: (LocalDate) -> Unit): Unit {
    CalendarGrid(selected, today, select, null)
}

/** 周一起始。翻月按当月天数截断，始终保持选中日可见。 */
@Composable
private fun CalendarGrid(
    date: LocalDate, today: LocalDate, select: (LocalDate) -> Unit, marks: MonthMarks?,
): Unit {
    val month = YearMonth.from(date)
    val offset = month.atDay(1).dayOfWeek.value - 1
    val count = month.lengthOfMonth()
    val prefix = if (marks == null) "cycle.picker" else "cycle"
    Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(6.dp), Alignment.CenterVertically) {
        FluentIconButton(Icons.Rounded.ChevronLeft, "上个月", "$prefix.prev") {
            if (date.year > 1 || date.monthValue > 1) select(date.minusMonths(1))
        }
        Heading("${date.year}年${date.monthValue}月", Modifier.weight(1f))
        FluentButton("今天", ButtonStyle.Ghost, Modifier.testTag("$prefix.today")) { select(today) }
        FluentIconButton(Icons.Rounded.ChevronRight, "下个月", "$prefix.next") {
            if (date.year < 9999 || date.monthValue < 12) {
                val next = date.plusMonths(1)
                select(if (marks == null) minOf(next, today) else next)
            }
        }
    }
    Column {
        Row {
            "一二三四五六日".forEach { label ->
                Box(Modifier.weight(1f).padding(vertical = 4.dp), contentAlignment = Alignment.Center) {
                    Muted(label.toString())
                }
            }
        }
        repeat((count + offset + 6) / 7) { week ->
            Row {
                repeat(7) { column ->
                    val day = week * 7 + column + 1 - offset
                    if (day in 1..count) {
                        val value = month.atDay(day)
                        DayCell(value, value == date, value == today, marks?.days?.get(value),
                            marks != null || value <= today,
                            Modifier.weight(1f).testTag("$prefix.date.$value")) { select(value) }
                    } else Spacer(Modifier.weight(1f))
                }
            }
        }
    }
}

/** 多个日期推算可同时命中，分别绘制色点，选中状态只绘制外框。 */
@Composable
private fun DayCell(
    date: LocalDate, chosen: Boolean, today: Boolean, marks: Marks?, enabled: Boolean,
    modifier: Modifier, choose: () -> Unit,
): Unit {
    val p = LocalFluentPalette.current
    val shape = RoundedCornerShape(12.dp)
    val fill = when {
        marks?.actual == true -> p.loveAccent.copy(.19f)
        today -> p.primary.copy(.12f)
        else -> Color.Transparent
    }
    val description = date.displayDate() + (if (today) "，今天" else "") + marks?.labels().orEmpty()
    Column(modifier.padding(1.dp).clip(shape).background(fill)
        .then(if (chosen) Modifier.border(1.5.dp, p.primary, shape) else Modifier)
        .semantics { selected = chosen; contentDescription = description }
        .clickable(enabled = enabled, onClick = choose).heightIn(min = 41.dp).alpha(if (enabled) 1f else .33f),
        verticalArrangement = Arrangement.Center, horizontalAlignment = Alignment.CenterHorizontally) {
        Text(date.dayOfMonth.toString(), fontSize = 14.sp, lineHeight = 20.sp,
            color = if (today) p.primary else p.textPrimary,
            fontWeight = if (today || chosen) FontWeight.Bold else FontWeight.Normal)
        Row(Modifier.heightIn(min = 6.dp), Arrangement.spacedBy(2.dp)) {
            if (marks?.actual == true) Dot(p.loveAccent)
            if (marks?.expected == true) Dot(p.primary)
            if (marks?.fertile == true) Dot(p.success)
            if (marks?.ovulation == true) Dot(p.secondary)
            if (marks?.logged == true) Dot(p.warning)
        }
    }
}

/** 不写死色值，跟随用户的主题设置。 */
@Composable
private fun Dot(color: Color): Unit {
    Spacer(Modifier.size(5.dp).background(color, CircleShape))
}

/** 预览本人月历、选中日摘要和补录入口。 */
@Preview(widthDp = 360)
@Composable
private fun CycleCalendarPreview(): Unit {
    val today = LocalDate.of(2026, 5, 10)
    val book = CycleBook(periods = listOf(CyclePeriod("2026-05-08")))
    FluentGlassTheme {
        CycleGlossary {
            CycleCalendar(book, cycleStats(book.periods, today, book.paused), today, today, false, {}, cards = null) {
                CycleActions(book, today, today, true, {})
            }
        }
    }
}
