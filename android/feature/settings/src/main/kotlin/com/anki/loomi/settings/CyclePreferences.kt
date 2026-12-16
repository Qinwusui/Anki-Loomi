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
import androidx.compose.runtime.setValue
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
import com.anki.loomi.designsystem.LocalMember
import com.anki.loomi.designsystem.Muted
import com.anki.loomi.model.CycleBook
import com.anki.loomi.model.CycleStats
import com.anki.loomi.model.nextReminder
import java.util.Locale

/** 用一位小数显示样本平均值，没有完整记录时不显示 0 天。 */
private fun Double?.averageDays(): String =
    if (this == null) "暂无" else String.format(Locale.CHINA, "%.1f 天", this)

/** 仅本人可查看的统计和推算限制。 */
@Composable
internal fun CycleInsights(
    stats: CycleStats, paused: Boolean, enabled: Boolean, toggle: () -> Unit,
): Unit {
    var details by remember { mutableStateOf(false) }
    GlassCard("统计与推算", "cycle.stats") {
        CycleText("平均月经周期  ${stats.averageLength.averageDays()}    平均经期  ${stats.averageDuration.averageDays()}")
        if (stats.intervals.isNotEmpty()) {
            Muted("最近的开始日间隔（天）  ${stats.intervals.joinToString(" · ")}")
        }
        if (stats.reason.isNotBlank()) CycleText(stats.reason)
        stats.fertile?.let { CycleText("预计易孕期  ${it.label()}") }
        stats.ovulation?.let { CycleText("预计排卵期  ${it.label()}") }
        CycleText("日期推算不能确认排卵期，也不能用于避孕或诊断。")
        Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(8.dp)) {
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

/** 共享和提醒是两个独立的明确选择。 */
@Composable
internal fun CyclePreferences(
    book: CycleBook, state: MyState, enabled: Boolean, reminderChoice: ReminderChoice, send: (MyIntent) -> Unit,
): Unit {
    val member = LocalMember.current
    var confirm by remember(member.key, book.sharing) { mutableStateOf(false) }
    GlassCard("共享与提醒", "cycle.preferences") {
        if (member.writable) {
            if (state.sharingUnknown) {
                Muted("共享状态待核实，伴侣可能仍能查看。请联网核对或停止共享。")
                Action("核对共享状态", "cycle.share.check", enabled) { send(MyIntent.Refresh) }
            } else if (book.sharing) {
                Muted("已与 ${member.partnerName} 共享日期。每日感受和备注仍然只有你能看到。")
            } else Muted("记录仅自己可见。你可以单独共享日期。")
            val mayShare = book.sharing || state.sharingUnknown
            Action(if (mayShare) "停止共享" else "与伴侣共享日期", "cycle.share", enabled) {
                if (mayShare) send(MyIntent.Share(false)) else confirm = true
            }
        } else Muted("记录仅自己可见，配对生效后可选择与伴侣共享日期。")
        Heading("本机提醒")
        Muted("在预计最早开始日前提醒一次。尚无推算、提醒日期已过或暂停推算时不会通知。")
        ReminderPicker(state.reminderDays, enabled, reminderChoice)
        val reminder = remember(book, state.today, state.reminderDays) {
            nextReminder(book.periods, state.today, book.paused, state.reminderDays)
        }
        if (reminder != null) Muted("预计提醒日  ${reminder.displayDate()}")
    }
    if (confirm && member.writable) {
        FluentSheet("确认共享范围", { confirm = false }, Modifier.testTag("cycle.share.sheet")) {
            CycleText("允许 ${member.partnerName} 只读查看全部历史和今后记录的经期日期，以及下次月经可能开始的日期范围。")
            CycleText("对方看不到经量、点滴出血、疼痛、症状、心情、生活影响、备注、排卵期或易孕期。")
            Muted("可随时停止共享。解除配对时会自动停止，恢复配对后需重新授权。")
            FluentButton("确认共享", ButtonStyle.Primary, Modifier.fillMaxWidth().testTag("cycle.share.confirm"),
                enabled = enabled) {
                confirm = false
                send(MyIntent.Share(true))
            }
            Action("取消", "cycle.share.cancel") { confirm = false }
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
            FluentButton(if (advance == days) "✓ $label" else label,
                if (days == advance) ButtonStyle.Primary else ButtonStyle.Ghost,
                Modifier.testTag("cycle.reminder.$advance"), enabled = enabled && !choice.pending) {
                choice.request(advance)
            }
        }
    }
    if (choice.denied) Muted("通知未开启，请在系统设置里允许本应用发送通知后重试。")
}
