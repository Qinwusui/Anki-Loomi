package com.anki.loomi.settings

import android.Manifest
import android.app.NotificationManager
import android.content.pm.PackageManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableIntStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.unit.dp
import com.anki.loomi.designsystem.Action
import com.anki.loomi.designsystem.ButtonStyle
import com.anki.loomi.designsystem.FluentButton
import com.anki.loomi.designsystem.FluentSheet
import com.anki.loomi.designsystem.GlassCard
import com.anki.loomi.designsystem.Heading
import com.anki.loomi.designsystem.Muted
import com.anki.loomi.model.CycleBook
import com.anki.loomi.model.CycleStats
import com.anki.loomi.model.nextReminder
import java.util.Locale

/** 用一位小数显示样本平均值，没有完整记录时不显示 0 天。 */
internal fun Double?.averageDays(): String =
    if (this == null) "暂无" else String.format(Locale.CHINA, "%.1f 天", this)

/** 仅本人可查看的统计和推算限制。折叠详情时保留 [cards] 提供的发送入口。 */
@Composable
internal fun CycleInsights(
    stats: CycleStats, paused: Boolean, enabled: Boolean, cards: CycleCardTarget?, toggle: () -> Unit,
): Unit {
    var expanded by rememberSaveable { mutableStateOf(false) }
    var details by remember { mutableStateOf(false) }
    GlassCard("", "cycle.stats") {
        PreferenceHeader("统计与推算", "cycle.stats.toggle", expanded) { expanded = !expanded }
        CycleText("平均月经周期  ${stats.averageLength.averageDays()}    平均经期  ${stats.averageDuration.averageDays()}")
        if (paused) Muted("已暂停推算和提醒")
        if (cards != null) StatsCardEntry(cards, stats, null)
        if (!expanded) return@GlassCard
        if (stats.intervals.isNotEmpty()) {
            Muted("最近的开始日间隔（天）  ${stats.intervals.joinToString(" · ")}")
        }
        if (stats.reason.isNotBlank()) CycleText(stats.reason)
        stats.fertile?.let { CycleText("预计易孕期  ${it.label()}") }
        stats.ovulation?.let { CycleText("预计排卵期  ${it.label()}") }
        CycleText("日期推算不能确认排卵期，也不能用于避孕或诊断。")
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            Action("怎么算的？", "cycle.rules") { details = true }
            Action(if (paused) "恢复推算" else "暂停推算", "cycle.pause", enabled, toggle)
        }
        CycleText("如果出血或疼痛影响日常生活，建议就医。突然剧痛或大量出血伴头晕、气短时，请立即寻求急诊帮助。")
    }
    if (details) {
        FluentSheet("如何推算", { details = false }, Modifier.testTag("cycle.rules.sheet")) {
            CycleText("平均月经周期取最近最多 6 个开始日间隔。平均经期取最近最多 6 次已结束的记录，首尾两天都算。")
            CycleText("请连续记下至少 4 次开始日期。用最近 3 至 6 个间隔中最短和最长的天数，分别加到最后一次开始日期上，得到下次月经可能开始的范围。")
            CycleText("如果最短与最长间隔相差超过 7 天、有间隔不在 21 至 35 天内，或已过预计日期，就不显示排卵期和易孕期。")
            CycleText("漏记、压力和作息变化都会影响结果。推算无法确认排卵期，也不能用于避孕。暂停后仍可继续记录，推算和提醒会暂停。")
            CycleText("怀孕、产后或使用影响排卵的药物时，建议暂停推算。记录数量和波动范围是本应用的保守规则，不是医学诊断标准。")
        }
    }
}

/** 仅折叠详情，保留 [title] 和当前状态。通过 [toggle] 切换展开状态。 */
@Composable
private fun PreferenceHeader(title: String, tag: String, expanded: Boolean, toggle: () -> Unit): Unit {
    Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
        Heading(title, Modifier.weight(1f))
        FluentButton(if (expanded) "收起" else "展开", ButtonStyle.Ghost, Modifier.testTag(tag), onClick = toggle)
    }
}

/** [book] 提供已保存的范围。共享状态始终可见，本机提醒通过 [reminderChoice] 单独授权。 */
@Composable
internal fun CyclePreferences(
    book: CycleBook, state: MyState, enabled: Boolean, reminderChoice: ReminderChoice, send: (MyIntent) -> Unit,
): Unit {
    var expanded by rememberSaveable { mutableStateOf(false) }
    GlassCard("日历共享", "cycle.preferences") {
        CycleSharing(book, state, enabled, send)
        val days = state.reminderDays
        val label = if (days == 0) "已关闭" else "提前 $days 天"
        PreferenceHeader("本机提醒 · $label", "cycle.reminder.toggle", expanded) { expanded = !expanded }
        if (!expanded) return@GlassCard
        Muted("在预计最早开始日前提醒一次。尚无推算、提醒日期已过或暂停推算时不会通知。")
        ReminderPicker(state.reminderDays, enabled, reminderChoice)
        val reminder = remember(book, state.today, state.reminderDays) {
            nextReminder(book.periods, state.today, book.paused, state.reminderDays)
        }
        if (reminder != null) Muted("预计提醒日  ${reminder.displayDate()}")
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
            FluentButton(if (advance == days) "✓ $label" else label,
                if (days == advance) ButtonStyle.Primary else ButtonStyle.Ghost,
                Modifier.testTag("cycle.reminder.$advance"), enabled = enabled && !choice.pending) {
                choice.request(advance)
            }
        }
    }
    if (choice.denied) Muted("通知未开启，请在系统设置里允许本应用发送通知后重试。")
}
