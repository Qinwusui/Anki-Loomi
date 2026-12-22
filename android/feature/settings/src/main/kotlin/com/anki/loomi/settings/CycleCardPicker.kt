package com.anki.loomi.settings

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Send
import androidx.compose.material.icons.rounded.Check
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.anki.loomi.designsystem.FluentListRow
import com.anki.loomi.designsystem.FluentMenuItem
import com.anki.loomi.designsystem.ButtonStyle
import com.anki.loomi.designsystem.FluentButton
import com.anki.loomi.designsystem.FluentGlassTheme
import com.anki.loomi.designsystem.FluentSheet
import com.anki.loomi.designsystem.Heading
import com.anki.loomi.designsystem.LocalFluentPalette
import com.anki.loomi.designsystem.Muted
import com.anki.loomi.model.CycleBook
import com.anki.loomi.model.CycleCardItem
import com.anki.loomi.model.CycleCardSelection
import com.anki.loomi.model.CycleField
import com.anki.loomi.model.CycleStats
import com.anki.loomi.model.PartnerCycle
import com.anki.loomi.model.cycleCardLabel
import java.time.LocalDate
import java.time.OffsetDateTime

/**
 * [coupleId] 限定当前配对，[ownerId] 是日历所属账号，[partner] 标识只读来源。
 * [enabled] 为真时才允许调用 [prepare] 请求预览，实际发送在私语中确认。
 */
@Immutable
internal class CycleCardTarget(
    val coupleId: String, val ownerId: String, val partner: Boolean, val enabled: Boolean,
    val prepare: (CycleCardSelection) -> Unit,
)

/** [date] 为空表示统计与推算。只读选项仅供核对，不随请求提交展示值。 */
@Immutable
private data class CardOptions(val date: LocalDate?, val items: List<CycleCardItem>)

/** [view] 为空时读取本人记录。伴侣只可选授权时间内真实存在的项目，不能从推算反推经期。 */
private fun dayOptions(book: CycleBook, date: LocalDate, today: LocalDate, view: PartnerCycle?): CardOptions {
    val key = date.toString()
    if (date > today || view != null && (key < view.visibleFrom ||
            view.visibleThrough.isNotBlank() && key > view.visibleThrough)) return CardOptions(date, emptyList())
    val items = buildList<CycleCardItem> {
        fun offer(field: CycleField, value: String?) {
            if (!value.isNullOrBlank() && (view == null || field in view.fields)) add(CycleCardItem(field.wire, value))
        }
        book.periodAt(date, today)?.let { period ->
            val clipped = view?.clippedStart == true && period == book.periods.firstOrNull()
            val range = when {
                clipped -> "从 ${period.start} 起可见，" + if (period.end.isBlank()) "仍在进行" else "${period.end} 结束"
                period.end.isBlank() -> "${period.start} 至今"
                else -> "${period.start} 至 ${period.end}"
            }
            offer(CycleField.Period, range)
        }
        book.days.firstOrNull { it.date == key }?.let { day ->
            offer(CycleField.Flow, day.flow)
            if (day.spotting) offer(CycleField.Spotting, "有")
            offer(CycleField.Pain, day.pain?.let { "$it / 10" })
            offer(CycleField.Symptoms, day.symptoms.filter(String::isNotBlank).joinToString("、"))
            offer(CycleField.Mood, day.mood)
            offer(CycleField.Impact, day.impact)
        }
    }
    return CardOptions(date, items)
}

/** [quick] 绑定今天，月历入口绑定当前选中的 [date]。 */
@Composable
internal fun DayCardEntry(
    target: CycleCardTarget?, book: CycleBook, date: LocalDate, today: LocalDate,
    view: PartnerCycle?, quick: Boolean = false, content: @Composable (FluentMenuItem?) -> Unit,
): Unit {
    if (target == null || target.partner != (view != null) || view?.authorized == false) {
        content(null)
        return
    }
    val options = remember(book, date, today, view) { dayOptions(book, date, today, view) }
    val tag = when {
        quick -> "today"
        target.partner -> "partner.day"
        else -> "day"
    }
    val reason = if (date > today) "只能选择今天或过去的记录" else "当天没有可发送的记录"
    CardEntry(target, options, view, tag, "发到私语", reason, content)
}

/** 伴侣的 [stats] 来自服务端授权范围。只允许本人选择平均值。 */
@Composable
internal fun StatsCardEntry(target: CycleCardTarget, stats: CycleStats, view: PartnerCycle?): Unit {
    if (target.partner != (view != null) || view?.authorized == false) return
    val options = remember(stats, view) {
        CardOptions(null, buildList {
            if (view == null) {
                stats.averageLength?.let { add(CycleCardItem("average_cycle", it.averageDays())) }
                stats.averageDuration?.let { add(CycleCardItem("average_duration", it.averageDays())) }
            }
            fun allowed(field: CycleField): Boolean = view == null || field in view.fields
            if (allowed(CycleField.Expected)) stats.expected?.let { add(CycleCardItem("expected", it.label())) }
            if (allowed(CycleField.Ovulation)) stats.ovulation?.let { add(CycleCardItem("ovulation", it.label())) }
            if (allowed(CycleField.Fertile)) stats.fertile?.let { add(CycleCardItem("fertile", it.label())) }
        })
    }
    if (target.partner) CardEntry(target, options, view, "partner.stats", "将推算发到私语", "暂无可发送的推算")
    else CardEntry(target, options, view, "stats", "发到私语", "暂无可发送的统计或推算")
}

/** 选择不进入保存状态。账号、日期、可选内容或共享范围变动时立即收起。 */
@Composable
private fun CardEntry(
    target: CycleCardTarget, options: CardOptions, view: PartnerCycle?, tag: String, label: String, empty: String,
    content: (@Composable (FluentMenuItem?) -> Unit)? = null,
): Unit {
    val reason = when {
        target.ownerId.isBlank() -> "暂时无法确认伴侣身份"
        options.items.isEmpty() -> empty
        else -> ""
    }
    val enabled = target.enabled && reason.isEmpty()
    var open by remember(target.coupleId, target.ownerId, options, view, enabled) { mutableStateOf(false) }
    val item = FluentMenuItem(label, "cycle.card.$tag", icon = Icons.AutoMirrored.Rounded.Send, enabled = enabled) {
        open = true
    }
    if (content != null) {
        content(item)
        if (reason.isNotEmpty()) Muted(reason)
    } else {
        FluentListRow(label, subtitle = reason.ifEmpty { null }, leadingIcon = item.icon,
            showChevron = true, enabled = enabled, tag = item.tag, onClick = item.onClick)
    }
    if (open && enabled) {
        FluentSheet("选择日历卡片内容", { open = false }, Modifier.testTag("cycle.card.sheet"),
            onBack = { open = false }, backTag = "cycle.card.cancel") {
            CardPicker(target, options) { open = false }
        }
    }
}

/** 默认不选，按界面顺序提交字段。不将选择器中显示的健康数据写进意图。 */
@Composable
private fun CardPicker(target: CycleCardTarget, options: CardOptions, close: () -> Unit): Unit {
    var checked by remember(options) { mutableStateOf(emptySet<String>()) }
    val who = if (target.partner) "伴侣的日历" else "我的日历"
    val what = options.date?.displayDate() ?: if (target.partner) "推算" else "统计与推算"
    Heading("$who · $what")
    Muted(if (target.partner) "只能发回伴侣已共享的内容。对方停止共享、缩小范围或更改记录后，相应内容会隐藏。"
        else "本次发送会保留快照。即使修改记录或停止共享，伴侣仍可查看，直到你撤回消息。")
    if (options.date == null) CycleText("日期推算只供参考，不能确认排卵，也不能用于避孕。")
    options.items.forEach { item ->
        CardChoice(item, item.field in checked) { on ->
            checked = if (on) checked + item.field else checked - item.field
        }
    }
    Muted("仅带入勾选内容和对应日期。下一步到私语预览，确认后再发送。")
    FluentButton("下一步 · 去私语", ButtonStyle.Primary, Modifier.fillMaxWidth().testTag("cycle.card.next"),
        enabled = checked.isNotEmpty()) {
        val fields = options.items.map { it.field }.filter { it in checked }
        close()
        target.prepare(CycleCardSelection(target.coupleId, target.ownerId, options.date?.toString().orEmpty(),
            fields, OffsetDateTime.now().offset.totalSeconds / 60))
    }
}

/** 选项整行可勾选，术语单独打开解释，用户填写的值始终只显示纯文本。 */
@Composable
private fun CardChoice(item: CycleCardItem, checked: Boolean, change: (Boolean) -> Unit): Unit {
    val p = LocalFluentPalette.current
    val shape = remember { RoundedCornerShape(13.dp) }
    val box = remember { RoundedCornerShape(5.dp) }
    Row(Modifier.fillMaxWidth().testTag("cycle.card.field.${item.field}")
        .clip(shape).background(if (checked) p.primary.copy(.13f) else p.textPrimary.copy(.06f))
        .toggleable(checked, role = Role.Checkbox, onValueChange = change)
        .heightIn(min = 48.dp).padding(horizontal = 12.dp, vertical = 8.dp),
        Arrangement.spacedBy(10.dp), Alignment.CenterVertically) {
        Box(Modifier.size(20.dp).border(1.5.dp, if (checked) p.primary else p.textSecondary, box),
            contentAlignment = Alignment.Center) {
            if (checked) Icon(Icons.Rounded.Check, null, Modifier.size(16.dp), tint = p.primary)
        }
        Column(Modifier.weight(1f)) {
            CycleText(cycleCardLabel(item.field))
            Text(item.value, color = p.textPrimary, fontSize = 14.sp, lineHeight = 21.sp)
        }
    }
}

/** 使用虚构数据预览窄屏选择与说明。 */
@Preview(widthDp = 340, heightDp = 640)
@Composable
private fun CardPickerPreview(): Unit {
    val target = remember { CycleCardTarget("pair", "owner", false, true) {} }
    val options = remember { CardOptions(LocalDate.of(2026, 5, 1),
        listOf(CycleCardItem("period", "2026-05-01 至今"), CycleCardItem("mood", "平静"))) }
    FluentGlassTheme {
        CycleGlossary {
            Column(Modifier.padding(18.dp), verticalArrangement = Arrangement.spacedBy(12.dp)) {
                CardPicker(target, options) {}
            }
        }
    }
}
