package com.anki.loomi.chat

import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.tooling.preview.Preview
import com.anki.loomi.designsystem.*
import com.anki.loomi.model.*
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter

private val markerFormat = DateTimeFormatter.ofPattern("MM-dd HH:mm")

/** 长期置顶不显示虚构截止时间。 */
private fun markerTime(at: Long): String = if (at == 0L) "长期" else
    markerFormat.format(Instant.ofEpochSecond(at).atZone(ZoneId.systemDefault()))

/** 只在有置顶、邀请或到期记录时占一行，不推送邀请通知。 */
@Composable
internal fun MarkerStrip(view: MarkerView, uid: String, state: State, send: (Intent) -> Unit): Unit {
    val first = view.book.remote.pins.firstOrNull() ?: view.book.pins.firstOrNull()
    val hidden = LocalDecisions.current?.invitations.orEmpty()
    val summary = remember(first, state.items, hidden) {
        if (first == null || first.message in hidden) null else state.markerPreview(first.message, first.seq)
    }
    val label = remember(view.book, view.time, uid, summary) {
        val book = view.book
        val received = book.remote.invites.filter { it.sender != uid }
        val pending = received.count { it.state == MarkerStatus.Pending && it.at > view.time }
        val due = received.count { it.at <= view.time && it.state in setOf(MarkerStatus.Accepted, MarkerStatus.Claimed) } +
            book.snoozes.count { it.at <= view.time }
        val count = book.pins.size + book.remote.pins.size
        buildList {
            if (pending > 0) add("待接受 $pending")
            if (due > 0) add("到期 $due")
            if (count > 0) add("置顶 $count" + (summary?.let { " · " + it.take(12) } ?: ""))
        }.joinToString(" · ")
    }
    if (label.isNotEmpty()) FluentButton(label, ButtonStyle.Tonal, Modifier.fillMaxWidth().testTag("marker.strip")) {
        send(Intent.Markers(MarkerAction.Open()))
    }
}

/** 直接设置或移除当前消息的提醒，共同操作缺服务时禁用。 */
@Composable
private fun MarkerEditor(view: MarkerView, row: Marker, uid: String, submit: (MarkerAction) -> Unit): Unit {
    var duration by remember(row) { mutableIntStateOf(0) }
    var minutes by remember(row) { mutableStateOf("10") }
    val book = view.book
    val mine = book.pins.find { it.message == row.message }
    val shared = book.remote.pins.find { it.message == row.message }
    val old = book.snoozes.find { it.message == row.message }
    val sent = book.remote.invites.any { it.message == row.message && it.sender == uid }
    val online = view.online && !view.busy
    fun expires(): Long = if (duration == 0) 0 else now() + duration * 3600L
    if (mine == null || shared == null) Row {
        for (hours in listOf(0, 1, 24)) {
            FluentButton(if (hours == 0) "长期" else "$hours 小时",
                if (duration == hours) ButtonStyle.Tonal else ButtonStyle.Ghost,
                Modifier.weight(1f).testTag("marker.expiry.$hours")) { duration = hours }
        }
    }
    FluentButton(if (mine == null) "私人置顶 · 仅本机" else "取消私人置顶", ButtonStyle.Primary,
        Modifier.fillMaxWidth().testTag("marker.pin"), enabled = !view.busy) {
        submit(MarkerAction.Pin(mine ?: row.copy(at = expires()), mine != null))
    }
    FluentButton(if (shared == null) "共同置顶 · 双方可见（${book.remote.pins.size}/3）" else "取消共同置顶",
        ButtonStyle.Tonal, Modifier.fillMaxWidth().testTag("marker.share"),
        enabled = online && (shared != null || book.remote.pins.size < 3)) {
        submit(if (shared == null) MarkerAction.Send(MarkerOp.Pin, row.message, expires())
            else MarkerAction.Send(MarkerOp.Unpin, row.message))
    }
    FluentInput("多少分钟后提醒", minutes, Modifier.testTag("marker.minutes")) {
        if (it.length <= 6 && it.all(Char::isDigit)) minutes = it
    }
    val delay = (minutes.toLongOrNull() ?: 0) * 60
    FluentButton(if (old == null) "稍后提醒自己 · 仅本机" else "更新自己的提醒", ButtonStyle.Tonal,
        Modifier.fillMaxWidth().testTag("marker.later"), enabled = !view.busy && delay > 0) {
        submit(MarkerAction.Later(row.copy(at = now() + delay)))
    }
    Text("对方接受后才提醒。每人每条消息一次，每天最多 10 次（UTC+8）。")
    FluentButton(if (sent) "已邀请过" else "邀请对方接收提醒", ButtonStyle.Ghost,
        Modifier.fillMaxWidth().testTag("marker.invite"), enabled = online && !sent && delay > 0) {
        submit(MarkerAction.Send(MarkerOp.Invite, row.message, now() + delay))
    }
}

/** 本机通知、免打扰和接收新邀请是三个独立设置。 */
@Composable
private fun MarkerOptions(view: MarkerView, submit: (MarkerAction) -> Unit): Unit {
    val prefs = view.book.settings
    var start by remember(prefs.start) { mutableStateOf(prefs.start.toString()) }
    var end by remember(prefs.end) { mutableStateOf(prefs.end.toString()) }
    Text("关闭通知、未授权或免打扰时仅留页内记录，不补发。普通聊天通知不受影响。")
    FluentButton(if (prefs.enabled) "关闭本机提醒通知" else "开启本机提醒通知", ButtonStyle.Tonal,
        Modifier.testTag("marker.notifications"), enabled = !view.busy) {
        submit(MarkerAction.Settings(prefs.copy(enabled = !prefs.enabled)))
    }
    FluentButton(if (prefs.quiet) "关闭免打扰" else "开启免打扰（${prefs.start} 时至 ${prefs.end} 时）",
        ButtonStyle.Ghost, Modifier.testTag("marker.quiet"), enabled = !view.busy) {
        submit(MarkerAction.Settings(prefs.copy(quiet = !prefs.quiet)))
    }
    if (prefs.quiet) {
        Text("按本机时间，支持跨午夜")
        Row {
            FluentInput("起始小时", start, Modifier.weight(1f).testTag("marker.start")) { start = it.take(2) }
            FluentInput("结束小时", end, Modifier.weight(1f).testTag("marker.end")) { end = it.take(2) }
        }
        val from = start.toIntOrNull() ?: -1
        val until = end.toIntOrNull() ?: -1
        FluentButton("保存时段", ButtonStyle.Ghost, Modifier.testTag("marker.hours"),
            enabled = !view.busy && from in 0..23 && until in 0..23 && from != until) {
            submit(MarkerAction.Settings(prefs.copy(start = from, end = until)))
        }
    }
    val muted = view.book.remote.muted
    FluentButton(if (muted) "恢复接收新邀请" else "停止接收新邀请", ButtonStyle.Ghost,
        Modifier.testTag("marker.mute"), enabled = view.online && !view.busy) {
        submit(MarkerAction.Send(if (muted) MarkerOp.Unmute else MarkerOp.Mute))
    }
}

/** 只展示引用，定位时沿用收藏的原文查找与已读逻辑。 */
@Composable
internal fun MarkerSheet(view: MarkerView, uid: String, state: State, send: (Intent) -> Unit): Unit {
    fun submit(action: MarkerAction): Unit = send(Intent.Markers(action))
    var options by remember { mutableStateOf(false) }
    var limit by remember { mutableIntStateOf(12) }
    val target = view.target
    val book = view.book
    val online = view.online && !view.busy
    FluentSheet("置顶和提醒", { submit(MarkerAction.Close) }, Modifier.testTag("marker.sheet")) {
        if (!view.online) Text("暂未连接服务。仅本机可用，共同记录为上次同步结果。")
        if (view.error.isNotEmpty()) Text(view.error)
        if (target != null) {
            MarkerEditor(view, target, uid, ::submit)
        } else {
            FluentButton("提醒设置", ButtonStyle.Ghost, Modifier.testTag("marker.options")) { options = !options }
            if (options) MarkerOptions(view, ::submit)
            if (book.pins.isEmpty() && book.remote.pins.isEmpty() && book.snoozes.isEmpty() && book.remote.invites.isEmpty())
                Text("长按聊天消息，选择「置顶和提醒」")
            for ((kind, rows) in listOf("shared" to book.remote.pins, "mine" to book.pins, "later" to book.snoozes)) {
                val shared = kind == "shared"
                val later = kind == "later"
                for (row in rows.take(limit)) {
                    val label = when {
                        shared -> "共同置顶"
                        !later -> "私人置顶"
                        row.at > view.time -> "提醒自己"
                        else -> "已到期"
                    }
                    MarkerLink(kind, row.message, row.seq, "$label · ${markerTime(row.at)}", state, send)
                    FluentButton(if (later) "移除提醒" else "取消置顶", ButtonStyle.Ghost,
                        Modifier.testTag("marker.remove.$kind.${row.message}"), enabled = if (shared) online else !view.busy) {
                        submit(when {
                            shared -> MarkerAction.Send(MarkerOp.Unpin, row.message)
                            later -> MarkerAction.Later(row, remove = true)
                            else -> MarkerAction.Pin(row, remove = true)
                        })
                    }
                }
            }
            val invites = remember(book.remote.invites, uid, view.time) {
                book.remote.invites.sortedByDescending {
                    it.sender != uid && it.state == MarkerStatus.Pending && it.at > view.time
                }
            }
            for (row in invites.take(limit)) {
                val mine = row.sender == uid
                val future = row.at > view.time
                val label = when (row.state) {
                    MarkerStatus.Pending -> if (future) "待接受" else "已过期"
                    MarkerStatus.Accepted -> if (future) "已接受" else "已到期"
                    MarkerStatus.Declined -> "已拒绝"
                    MarkerStatus.Canceled -> "已取消"
                    MarkerStatus.Claimed -> "已到期"
                }
                val name = if (mine) "发出的邀请" else "对方的邀请"
                MarkerLink(if (mine) "out" else "in", row.message, row.seq, "$name · $label · ${markerTime(row.at)}", state, send)
                if (!mine && row.state == MarkerStatus.Pending) Row {
                    if (future) FluentButton("接受提醒", ButtonStyle.Primary, Modifier.weight(1f).testTag("marker.accept.${row.message}"),
                        enabled = online) { submit(MarkerAction.Send(MarkerOp.Accept, row.message)) }
                    FluentButton(if (future) "拒绝" else "移除", ButtonStyle.Ghost,
                        Modifier.weight(1f).testTag("marker.decline.${row.message}"), enabled = online) {
                        submit(MarkerAction.Send(MarkerOp.Decline, row.message))
                    }
                } else if (row.state == MarkerStatus.Accepted || (mine && row.state == MarkerStatus.Pending) ||
                    (!mine && row.state == MarkerStatus.Claimed)) {
                    FluentButton(if (mine) "取消邀请" else "移除提醒", ButtonStyle.Ghost,
                        Modifier.testTag("marker.cancel.$mine.${row.message}"), enabled = online) {
                        submit(MarkerAction.Send(if (mine) MarkerOp.Cancel else MarkerOp.Dismiss, row.message))
                    }
                }
            }
            if (maxOf(book.pins.size, book.snoozes.size, invites.size) > limit)
                FluentButton("查看更多", ButtonStyle.Ghost, Modifier.testTag("marker.more")) { limit += 12 }
        }
        FluentButton("刷新共同记录", ButtonStyle.Ghost, Modifier.testTag("marker.refresh"), enabled = !view.busy) {
            submit(MarkerAction.Refresh)
        }
    }
}

/** 直接使用当前聊天气泡的安全正文，卡片、附件地址和未加载原件只显示定位入口。 */
private fun State.markerPreview(id: String, seq: Long): String? {
    val row = items.firstOrNull { it is BubbleItem && it.messageId == id && it.seq == seq } as? BubbleItem
    return row?.translationBody()?.lineSequence()?.firstOrNull { it.isNotBlank() }?.take(48)
}

/** 只传递消息编号，跳转前先移除遮挡。 */
@Composable
private fun MarkerLink(kind: String, id: String, seq: Long, label: String, state: State, send: (Intent) -> Unit): Unit {
    val hidden = id in LocalDecisions.current?.invitations.orEmpty()
    val summary = remember(state.items, id, seq, hidden) { if (hidden) null else state.markerPreview(id, seq) }
    Text(label)
    if (summary != null) Text(summary, Modifier.testTag("marker.preview.$kind.$id"))
    FluentButton("查看第 $seq 条原消息", ButtonStyle.Tonal, Modifier.testTag("marker.locate.$kind.$id")) {
        send(Intent.Markers(MarkerAction.Close))
        send(Intent.JumpToQuote(id))
    }
}

@Preview
@Composable
private fun MarkerPreview(): Unit = FluentGlassTheme {
    val view = MarkerView(book = ChatMarkers(pins = listOf(Marker("m", 1, 0))))
    MarkerStrip(view, "me", State()) {}
    MarkerSheet(view, "me", State()) {}
}
