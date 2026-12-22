package com.anki.loomi.settings

import android.Manifest
import android.app.NotificationManager
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import androidx.compose.ui.tooling.preview.Preview
import com.anki.loomi.designsystem.FluentChip
import com.anki.loomi.designsystem.FluentGlassTheme
import com.anki.loomi.designsystem.FluentListRow
import com.anki.loomi.designsystem.LocalMember
import com.anki.loomi.designsystem.FluentSheet
import com.anki.loomi.designsystem.GlassCard
import com.anki.loomi.designsystem.Muted
import com.anki.loomi.model.CycleBook
import com.anki.loomi.model.CycleStats
import com.anki.loomi.model.nextReminder
import java.util.Locale

/** 用一位小数显示样本平均值，没有完整记录时不显示 0 天。 */
internal fun Double?.averageDays(): String =
    if (this == null) "暂无" else String.format(Locale.CHINA, "%.1f 天", this)

/** 本人的统计与本机提醒独立管理，共享卡显示已生效的授权状态。 */
private enum class CycleManagement { Sharing, Reminder, Stats }

/** 在账号和日历的现有授权范围内打开各项管理抽屉。 */
@Composable
internal fun CyclePreferences(
    book: CycleBook, stats: CycleStats, state: MyState, enabled: Boolean, reminderChoice: ReminderChoice,
    cards: CycleCardTarget?, decisions: (@Composable () -> Unit)?, send: (MyIntent) -> Unit,
): Unit {
    var section by remember { mutableStateOf<CycleManagement?>(null) }
    val close = { section = null }
    val member = LocalMember.current
    val sharing = when {
        !member.writable -> "仅自己可见 · 配对生效后可共享"
        state.sharingUnknown || book.sharing != (book.scope != null) -> "共享状态待核实"
        book.sharing -> "正在与 ${member.partnerName} 共享"
        else -> "仅自己可见"
    }
    val days = state.reminderDays
    val averages = "平均周期 ${stats.averageLength.averageDays()} · 平均经期 ${stats.averageDuration.averageDays()}"
    GlassCard("更多与管理", "cycle.preferences") {
        FluentListRow("日历共享", subtitle = sharing, showChevron = true, tag = "cycle.sharing.manage") {
            section = CycleManagement.Sharing
        }
        FluentListRow("本机提醒", subtitle = if (days == 0) "已关闭" else "提前 $days 天",
            showChevron = true, tag = "cycle.reminder.toggle") { section = CycleManagement.Reminder }
        FluentListRow("统计与推算", subtitle = averages, showChevron = true, tag = "cycle.stats.toggle") {
            section = CycleManagement.Stats
        }
        decisions?.invoke()
    }
    when (section) {
        CycleManagement.Sharing -> FluentSheet("日历共享", close, Modifier.testTag("cycle.sharing.management")) {
            CycleSharing(book, state, enabled, send)
        }
        CycleManagement.Reminder -> FluentSheet("本机提醒", close, Modifier.testTag("cycle.reminder.sheet")) {
            Muted("在预计最早开始日前提醒一次。尚无推算、提醒日期已过或暂停推算时不会通知。")
            ReminderPicker(days, enabled, reminderChoice)
            val reminder = remember(book, state.today, days) {
                nextReminder(book.periods, state.today, book.paused, days)
            }
            if (reminder != null) Muted("预计提醒日  ${reminder.displayDate()}")
        }
        CycleManagement.Stats -> CycleInsights(stats, averages, book.paused, enabled, cards, close) {
            send(MyIntent.Save(book.copy(paused = !book.paused)))
        }
        null -> Unit
    }
}

/** 统计详情沿用原有推算限制及发送入口。 */
@Composable
private fun CycleInsights(
    stats: CycleStats, averages: String, paused: Boolean, enabled: Boolean, cards: CycleCardTarget?,
    close: () -> Unit, toggle: () -> Unit,
): Unit {
    var details by remember { mutableStateOf(false) }
    if (details) {
        FluentSheet("如何推算", { details = false }, Modifier.testTag("cycle.rules.sheet")) {
            CycleText("平均月经周期取最近最多 6 个开始日间隔。平均经期取最近最多 6 次已结束的记录，首尾两天都算。")
            CycleText("请连续记下至少 4 次开始日期。用最近 3 至 6 个间隔中最短和最长的天数，分别加到最后一次开始日期上，得到下次月经可能开始的范围。")
            CycleText("如果最短与最长间隔相差超过 7 天、有间隔不在 21 至 35 天内，或已过预计日期，就不显示排卵期和易孕期。")
            CycleText("漏记、压力和作息变化都会影响结果。推算无法确认排卵期，也不能用于避孕。暂停后仍可继续记录，推算和提醒会暂停。")
            CycleText("怀孕、产后或使用影响排卵的药物时，建议暂停推算。记录数量和波动范围是本应用的保守规则，不是医学诊断标准。")
        }
    } else {
        FluentSheet("统计与推算", close, Modifier.testTag("cycle.stats")) {
            CycleText(averages)
            if (paused) Muted("已暂停推算和提醒")
            if (stats.intervals.isNotEmpty()) {
                Muted("最近的开始日间隔（天）  ${stats.intervals.joinToString(" · ")}")
            }
            if (stats.reason.isNotBlank()) CycleText(stats.reason)
            stats.fertile?.let { CycleText("预计易孕期  ${it.label()}") }
            stats.ovulation?.let { CycleText("预计排卵期  ${it.label()}") }
            CycleText("日期推算不能确认排卵期，也不能用于避孕或诊断。")
            FluentListRow("怎么算的？", showChevron = true, tag = "cycle.rules") { details = true }
            FluentListRow(if (paused) "恢复推算" else "暂停推算", tag = "cycle.pause", enabled = enabled, onClick = toggle)
            if (cards != null) StatsCardEntry(cards, stats, null)
            CycleText("如果出血或疼痛影响日常生活，建议就医。突然剧痛或大量出血伴头晕、气短时，请立即寻求急诊帮助。")
        }
    }
}

/** 通知权限状态挂在页面，避免系统弹窗暂停页面后随列表项销毁。 */
@Immutable
internal data class ReminderChoice(val pending: Boolean, val denied: Boolean, val request: (Int) -> Unit)

/** 权限回调可能早于恢复会话，在同一账号的日历恢复可写后再分发。 */
@Composable
internal fun rememberReminderChoice(ready: Boolean, choose: (Int) -> Unit): ReminderChoice {
    val context = LocalContext.current
    var requested by remember { mutableIntStateOf(0) }
    var denied by remember { mutableStateOf(false) }
    var granted by remember { mutableStateOf(false) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { allowed ->
        denied = !allowed
        granted = allowed
        if (!allowed) requested = 0
    }
    LaunchedEffect(ready, granted) {
        if (ready && granted && requested in 1..3) {
            choose(requested)
            requested = 0
            granted = false
        }
    }
    return ReminderChoice(requested != 0, denied) { advance ->
        denied = false
        when {
            advance == 0 -> choose(0)
            Build.VERSION.SDK_INT >= 33 &&
                context.checkSelfPermission(Manifest.permission.POST_NOTIFICATIONS) != PackageManager.PERMISSION_GRANTED -> {
                requested = advance
                permission.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
            context.getSystemService(NotificationManager::class.java)?.areNotificationsEnabled() != true ||
                context.getSystemService(NotificationManager::class.java)?.getNotificationChannel("personal-reminders")
                    ?.importance == NotificationManager.IMPORTANCE_NONE ->
                denied = true
            else -> choose(advance)
        }
    }
}

/** 只在用户主动选择 1 至 3 天时请求权限，拒绝后不启用提醒。 */
@Composable
private fun ReminderPicker(days: Int, enabled: Boolean, choice: ReminderChoice): Unit {
    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        for (advance in 0..3) {
            val label = if (advance == 0) "关闭" else "提前 $advance 天"
            FluentChip(label, selected = days == advance, tag = "cycle.reminder.$advance",
                enabled = enabled && !choice.pending, onClick = { choice.request(advance) })
        }
    }
    if (choice.denied) Muted("通知未开启，请在系统设置里允许本应用发送通知后重试。")
}

/** 预览本人日历的管理入口。 */
@Preview
@Composable
private fun CycleManagementPreview(): Unit {
    FluentGlassTheme {
        CyclePreferences(CycleBook(), CycleStats(null, null, emptyList(), null, null, null, ""),
            MyState(), true, ReminderChoice(false, false) {}, null, null) {}
    }
}
