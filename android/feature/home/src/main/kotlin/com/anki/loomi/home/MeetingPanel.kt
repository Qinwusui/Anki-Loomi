package com.anki.loomi.home

import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.tooling.preview.Preview
import com.anki.loomi.designsystem.*
import com.anki.loomi.model.*
import com.anki.loomi.sync.WithdrawalPhase

/** 到达摘要保留在位置卡，完整地点预览和两组授权在同一个抽屉。 */
@Composable
internal fun MeetingPanel(s: State, send: (MeetingRequest?) -> Unit): Unit {
    val member = LocalMember.current
    var open by remember(s.memberKey) { mutableStateOf(false) }
    val shared = s.meeting
    val days = s.meetingDays
    val countdown = when {
        days == null -> "见面日待约定"
        days == 0L -> "今天见面"
        days > 0 -> "距见面还有 $days 天"
        else -> "见面日已过 ${-days} 天"
    }
    val place = shared?.place
    val arrival = "我 · ${s.myArrival?.label.orEmpty()} · ${member.partnerName} · ${s.peerArrival?.label.orEmpty()}"
    val label = when {
        shared?.place != null && !shared.confirmed && !shared.mine -> "查看待确认的见面地"
        shared?.trendPeer == true && !shared.trendMine -> "查看距离趋势邀请"
        else -> "到达与距离"
    }
    val withdrawal = when (s.withdrawal) {
        WithdrawalPhase.Sending -> "正在确认停记和清除…"
        WithdrawalPhase.Unconfirmed -> "未确认停记和清除，可能仍在记录。请联网刷新后重试。"
        null -> null
    }
    if (withdrawal != null) Muted(withdrawal, Modifier.testTag("meeting.withdrawal"))
    val confirmedPlace = place?.takeIf { shared.confirmed }
    FluentListRow(
        label, subtitle = confirmedPlace?.let { "$countdown · ${it.name}\n$arrival" } ?: countdown,
        tag = "meeting.open", showChevron = true, onClick = { open = true },
    )
    if (open) {
        var editing by remember(s.memberKey) { mutableStateOf(false) }
        FluentSheet(
            if (editing) "提议见面地点" else "到达与距离", { open = false }, Modifier.testTag("meeting.sheet"),
            onBack = if (editing) { { editing = false } } else null,
        ) {
            if (!editing) {
                Muted("$countdown · 两分钟内的前台精确位置才参与判断，离开前台可能漏报。",
                    Modifier.testTag("meeting.countdown"))
                if (confirmedPlace != null) Muted(arrival, Modifier.testTag("meeting.arrival"))
                if (withdrawal != null) Muted(withdrawal, Modifier.testTag("meeting.withdrawal.detail"))
                if (s.meetingError.isNotBlank()) Muted(s.meetingError)
                if (s.meetingError.isNotBlank() || s.withdrawal == WithdrawalPhase.Unconfirmed) {
                    FluentListRow("刷新状态", tag = "meeting.retry") { send(null) }
                } else if (shared == null && withdrawal == null) Muted("正在同步…")
                if (shared != null) {
                    PlaceDetails(shared, s.meetingBusy, send)
                    TrendDetails(shared, s.meetingBusy, s.finePermission && s.sharing == SharingMode.Precise, send)
                }
                FluentListRow(if (place == null) "约定见面地点" else "更换地点",
                    tag = "meeting.edit", enabled = shared != null, showChevron = true) { editing = true }
            }
            PlaceEditor(s, editing, { editing = false }, send)
        }
    }
}

/** 明示名称、坐标与半径，让接收人核对完整地点后确认。 */
@Composable
private fun PlaceDetails(shared: MeetingState, busy: Boolean, send: (MeetingRequest?) -> Unit): Unit {
    val place = shared.place ?: return
    var preview by remember(place) { mutableStateOf(false) }
    FluentListRow(place.name, tag = "meeting.place", trailing = {
        FluentMoreMenu(tag = "meeting.place.menu", items = listOf(
            FluentMenuItem(if (shared.confirmed) "取消地点" else "撤销提议", "meeting.remove",
                Icons.Rounded.DeleteOutline, destructive = true, enabled = !busy) {
                send(shared.command(MeetingAction.Remove))
            },
        ))
    })
    if (preview) MeetingMap(place.latitude, place.longitude, place.radius, null)
    else FluentListRow("在地图预览", tag = "meeting.preview", showChevron = true) { preview = true }
    Muted("纬度 ${place.latitude} · 经度 ${place.longitude}\n半径 ${place.radius} 米 · " + when {
        shared.confirmed -> "双方已确认"
        shared.mine -> "等待对方确认"
        else -> "对方提议，待你确认"
    })
    if (!shared.mine && !shared.confirmed) {
        FluentListRow("确认这个地点", tag = "meeting.confirm", enabled = !busy) {
            send(shared.command(MeetingAction.Confirm))
        }
    }
}

/** 已有样本只填本地预览，用户仍需显式提交。手工输入不需要设备定位权限。 */
@Composable
private fun PlaceEditor(
    s: State, editing: Boolean, onBack: () -> Unit, send: (MeetingRequest?) -> Unit,
): Unit {
    val scope = s.meetingMapScope()
    val manualScope = remember(scope) { scope.manual }
    // 用户主动填入前台位置后，后续选点也可能来自同一街区，整份编辑随来源失效。
    val typed = remember(manualScope) { mutableStateOf(PlaceDraft()) }
    val filled = remember(scope) { mutableStateOf(PlaceDraft()) }
    var fromFix by remember(scope) { mutableStateOf(false) }
    var draft by (if (fromFix) filled else typed)
    var manual by remember(s.memberKey) { mutableStateOf(false) }
    val value = remember(draft) { draft.value() }
    val current = s.meeting
    if (!editing) return
    val point = remember(s) { s.freshMeetingPoint(now()) }
    if (point != null) {
        FluentListRow("填入我的前台位置", tag = "meeting.fill") {
            s.freshMeetingPoint(now())?.let {
                filled.value = draft.copy(latitude = it.latitude.toString(), longitude = it.longitude.toString())
                typed.value = PlaceDraft()
                fromFix = true
            }
        }
    }
    Muted("缩放并点按底图选点，可再点一次更换。")
    // 只清空草稿无法重置原生地图镜头，授权失效必须销毁整个地图子树。
    key(if (fromFix) scope else manualScope) {
        MeetingMap(draft.latitude.toDoubleOrNull(), draft.longitude.toDoubleOrNull(),
            draft.radius.toIntOrNull()?.coerceIn(50, 1000) ?: 100) { lat, lon ->
            draft = draft.copy(latitude = lat.toString(), longitude = lon.toString())
        }
    }
    FluentInput("地点名（最多 60 字）", draft.name, Modifier.testTag("meeting.name")) { draft = draft.copy(name = it) }
    FluentInput("半径（50 至 1000 米）", draft.radius, Modifier.testTag("meeting.radius")) { draft = draft.copy(radius = it) }
    if (draft.latitude.isNotBlank()) Muted("纬度 ${draft.latitude} · 经度 ${draft.longitude}")
    FluentButton(if (manual) "收起坐标" else "手动输入坐标", ButtonStyle.Ghost, Modifier.testTag("meeting.manual")) { manual = !manual }
    if (manual) {
        FluentInput("纬度（-90 至 90）", draft.latitude, Modifier.testTag("meeting.latitude")) { draft = draft.copy(latitude = it) }
        FluentInput("经度（-180 至 180）", draft.longitude, Modifier.testTag("meeting.longitude")) { draft = draft.copy(longitude = it) }
    }
    Muted("对方将看到名称、坐标和半径。更换后原地点立即失效，需要对方重新确认。")
    FluentButton("发送地点并确认", ButtonStyle.Primary, Modifier.fillMaxWidth().testTag("meeting.propose"),
        enabled = value != null && current != null && !s.meetingBusy) {
        if (current != null && value != null) send(current.command(MeetingAction.Propose, value))
    }
    LaunchedEffect(current?.version) {
        if (value != null && current?.mine == true && current.place == value) {
            onBack()
            draft = PlaceDraft()
            fromFix = false
        }
    }
}

/** 双方都要主动选择，开关操作不接触设备定位或个人安全区域。 */
@Composable
private fun TrendDetails(shared: MeetingState, busy: Boolean, precise: Boolean, send: (MeetingRequest?) -> Unit): Unit {
    Heading("七天距离趋势")
    Muted(when {
        shared.trend -> "双方已开启 · 每天显示首尾样本（UTC+8）"
        shared.trendMine -> "已同意，等待对方"
        shared.trendPeer -> "对方已同意，等你确认"
        else -> "尚未开启"
    })
    Muted("双方另行同意且共享精确位置后，每小时最多取首个合格样本。双方可见，仅存时间和取整到百米的距离，最多七天，不留路线。")
    if (shared.trend) {
        val days = remember(shared.samples) { shared.dailyDistances() }
        if (days.isEmpty()) Muted("暂无可用样本")
        for (day in days) Muted(day)
    }
    if (shared.trendMine) {
        var confirm by remember(shared.round) { mutableStateOf(false) }
        if (!confirm) {
            FluentListRow("关闭趋势", tag = "meeting.disable", enabled = !busy, showChevron = true) { confirm = true }
        } else {
            Muted("确认后立即停记，并清除双方全部历史距离。再次开启需要双方重新同意。")
            FluentListRow("确认关闭并清除", tag = "meeting.erase", enabled = !busy, destructive = true) {
                send(shared.command(MeetingAction.Disable))
            }
            FluentButton("保留", ButtonStyle.Ghost, Modifier.testTag("meeting.keep"), enabled = !busy) { confirm = false }
        }
    } else {
        if (!precise) Muted("请先在位置设置中同意共享精确位置。")
        FluentListRow("同意记录七天距离趋势", tag = "meeting.enable", enabled = !busy && precise) {
            send(shared.command(MeetingAction.Enable))
        }
    }
}

/** 无需真实账号和连接的独立预览。 */
@Preview @Composable
private fun MeetingPanelPreview() {
    FluentGlassTheme { MeetingPanel(State(meetingDays = 3)) {} }
}
