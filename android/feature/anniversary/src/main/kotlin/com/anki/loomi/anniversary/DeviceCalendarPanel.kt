package com.anki.loomi.anniversary

import android.Manifest
import android.content.pm.PackageManager
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.anki.loomi.designsystem.*
import com.anki.loomi.sync.*
import java.time.LocalDate
import java.time.YearMonth

/** 仅在主动预览时请求权限。系统权限弹窗可暂停宿主，等本机日历恢复就绪后再读取。 */
@Composable
internal fun DeviceCalendarPanel(s: CalendarState, date: LocalDate, close: () -> Unit, send: (CalendarIntent) -> Unit,
    back: () -> Unit): Unit {
    val permissions = remember { arrayOf(Manifest.permission.READ_CALENDAR, Manifest.permission.WRITE_CALENDAR) }
    val context = LocalContext.current
    var denied by remember { mutableStateOf(false) }
    var granted by remember { mutableStateOf(false) }
    val request = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) { result ->
        denied = !permissions.all { result[it] == true }
        granted = !denied
    }
    val enabled = s.ready && !s.busy && LocalMember.current.writable
    LaunchedEffect(granted, enabled) {
        if (granted && enabled) {
            granted = false
            send(CalendarIntent.Device(date))
        }
    }
    FluentSheet("系统日历 · ${YearMonth.from(date)}", close, Modifier.testTag("life.device.sheet"),
        sheetGesturesEnabled = false, onBack = back, backTag = "device.back") {
        LazyColumn(Modifier.fillMaxWidth().testTag("device.body"), verticalArrangement = Arrangement.spacedBy(10.dp)) {
            item {
                Text("仅手动同步。系统会请求全部日历读写权限，恋屿只创建和访问当前配对的本机「恋屿」日历。")
                Muted("逐项确认标题、时间和时区。获日历权限的应用也能看到系统副本。退出、解绑或关闭权限后，副本仍留在系统日历，可自行删除。")
                Muted("重复安排按次处理。仅同步本人可编辑的安排，跳过经期、邀请和系统全天或重复事件。新导入仅本机，不带备注和提醒。")
                if (denied) Text("未授权，仍可用恋屿日历。可在系统设置中开启日历权限。")
                if (s.deviceIssue.isNotEmpty()) Text(s.deviceIssue)
                FluentButton(if (s.device == null) "授权并预览差异" else "重新预览", ButtonStyle.Primary, Modifier.testTag("device.preview"), enabled = enabled) {
                    if (permissions.all { context.checkSelfPermission(it) == PackageManager.PERMISSION_GRANTED }) {
                        denied = false
                        send(CalendarIntent.Device(date))
                    } else request.launch(permissions)
                }
                if (s.device != null && s.deviceUnsupported > 0) {
                    Text("专用日历共 ${s.deviceUnsupported} 项保持原样。全天、系统重复、起止时区不同或无法完整转换的事件不参与同步。",
                        Modifier.testTag("device.unsupported"))
                }
                if (s.device?.isEmpty() == true) Muted("所选月份暂无可处理的差异")
            }
            items(s.device.orEmpty(), key = { it.token }) { change ->
                DeviceDifferenceCard(change, enabled, s.online) { send(CalendarIntent.Device(date, it)) }
            }
        }
    }
}

/** 删除和上传多一步确认，其余操作先展示完整差异再选择方向。 */
@Composable
private fun DeviceDifferenceCard(change: DeviceChange, enabled: Boolean, online: Boolean,
    apply: (DeviceChoice) -> Unit): Unit {
    val token = change.token
    var confirm by remember(change) { mutableStateOf<DeviceChoice?>(null) }
    val pending = confirm
    val remote = (change.before?.revision ?: 0L) > 0
    fun choose(direction: DeviceDirection) {
        val deleting = if (direction == DeviceDirection.ToApp) change.event == null else change.app == null
        val choice = DeviceChoice(change, direction)
        if (deleting || direction == DeviceDirection.ToApp && remote) confirm = choice
        else apply(choice)
    }
    GlassCard("", "device.row.$token") {
        FluentListRow(change.difference.label)
        if (change.difference == DeviceDifference.Conflict) Muted("上次 · ${change.link?.base?.summary() ?: "未关联"}")
        Text("恋屿 · ${change.app?.summary() ?: if (change.link == null) "尚未导入" else "已删除或取消"}")
        Text("系统 · ${change.event?.slot?.summary() ?: if (change.link == null) "尚未写入" else "已删除"}")
        if (pending != null) {
            val toApp = pending.direction == DeviceDirection.ToApp
            val destination = if (!toApp) "系统日历" else if (remote) "恋屿及本人云端" else "恋屿本机"
            val action = if (toApp && change.event != null) "更新" else "删除"
            Text("确认$action${destination}中的这一次安排？")
            FluentButton("确认$action", ButtonStyle.Danger, Modifier.testTag("device.confirm.$token"), enabled = enabled) { confirm = null; apply(pending) }
            FluentButton("取消本次同步", ButtonStyle.Ghost, Modifier.testTag("device.cancel.$token")) { confirm = null }
        } else if (change.difference == DeviceDifference.Recover) {
            FluentListRow("确认两边一致", tag = "device.recover.$token", enabled = enabled) {
                apply(DeviceChoice(change, DeviceDirection.ToSystem))
            }
        } else {
            if (change.app != null || change.link != null) {
                FluentListRow(if (change.app == null) "删除系统这次" else "以恋屿为准，写入系统", tag = "device.toSystem.$token",
                    enabled = enabled) { choose(DeviceDirection.ToSystem) }
            }
            if (change.event != null || change.link != null) {
                if (change.importable) {
                    val label = when {
                        change.event == null -> "删除恋屿这次"
                        change.before == null -> "导入本机"
                        else -> "以系统为准，更新恋屿"
                    }
                    if (remote && !online) Muted("更新已上传的恋屿日程需联网")
                    FluentListRow(label, tag = "device.toApp.$token", enabled = enabled && (!remote || online)) {
                        choose(DeviceDirection.ToApp)
                    }
                } else if (change.app == null && change.before != null) {
                    Muted("该期次与当前规则不兼容。已保留系统副本，不会覆盖现有日程。")
                } else Muted("无法完整导入。请核对标题和时间，重复安排仅支持单次改期或取消。")
            }
        }
    }
}

@Preview
@Composable
private fun DeviceCalendarPreview(): Unit {
    FluentGlassTheme { DeviceCalendarPanel(CalendarState(ready = true), LocalDate.of(2026, 12, 18), {}, {}, {}) }
}
