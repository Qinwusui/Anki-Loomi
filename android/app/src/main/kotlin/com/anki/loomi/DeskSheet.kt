package com.anki.loomi

import android.appwidget.AppWidgetManager
import android.content.ComponentName
import android.content.Context
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.anki.loomi.designsystem.*
import com.anki.loomi.model.*
import com.anki.loomi.network.Api
import com.anki.loomi.sync.Sync
import java.time.Instant
import java.time.ZoneId

/** 由用户触发系统固定请求，未支持的桌面提供手动路径。 */
private fun pinDesk(context: Context): String {
    val manager = context.getSystemService(AppWidgetManager::class.java)
    val fallback = "长按桌面 → 小组件 → 恋屿 · 传情"
    if (!manager.isRequestPinAppWidgetSupported) return fallback
    return try {
        if (manager.requestPinAppWidget(ComponentName(context, DeskReceiver::class.java), null, null))
            "请在系统桌面确认添加" else fallback
    } catch (_: SecurityException) { fallback }
    catch (_: IllegalStateException) { fallback }
}

/** 由宿主以会话和配对作为组合键，关闭弹层立即取消请求和清空内存。 */
@Composable
internal fun DeskRoute(sync: Sync, api: Api, member: Membership, session: String,
    mode: DeskMode?, close: () -> Unit): Unit {
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val controller = remember { DeskController(scope, sync, api, member, session, mode) { pinDesk(context) } }
    val view by controller.state.collectAsStateWithLifecycle()
    LaunchedEffect(controller) { controller.observe() }
    var board by remember { mutableStateOf(false) }
    if (board) BoardRoute(sync, member, session) { board = false }
    else DeskSheet(view, member.uid, close, { board = true }, controller::accept)
}

/** 传情和桌面设置共用一个轻量弹层，历史最多显示一页。 */
@Composable
internal fun DeskSheet(view: DeskView, uid: String, close: () -> Unit, openBoard: (() -> Unit)? = null,
    send: (DeskAction) -> Unit): Unit {
    var expanded by remember { mutableStateOf(false) }
    var confirm by remember { mutableStateOf<String?>(null) }
    val enabled = view.ready && !view.busy
    FluentSheet("传情", close, Modifier.testTag("desk.sheet"), sheetGesturesEnabled = false, headerActions = {
        if (view.ready) FluentMoreMenu(tag = "desk.menu", items = buildList {
            add(FluentMenuItem("添加到桌面", "desk.pin") { send(DeskAction.Pin) })
            add(FluentMenuItem("桌面设置", "desk.settings") { expanded = !expanded })
            add(FluentMenuItem(if (view.older) "返回最新" else "刷新便签", "desk.latest", enabled = enabled) {
                send(DeskAction.Newest)
            })
        })
    }) {
        Column(Modifier.fillMaxWidth().imePadding().verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            Muted(view.status)
            if (view.ready) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    DeskMode.entries.forEach { mode ->
                        FluentChip(mode.title, mode == view.mode, { send(DeskAction.Mode(mode)) },
                            enabled = enabled, tag = "desk.mode.${mode.name}")
                    }
                }
                if (openBoard != null) FluentListRow("双人白板", showChevron = true, enabled = enabled, tag = "desk.board", onClick = openBoard)
                when (view.mode) {
                    DeskMode.Text -> FluentInput("给对方的便签 · 最多 240 字", view.draft.text,
                        Modifier.testTag("desk.text"), lines = 3) {
                        if (enabled && it.codePointCount(0, it.length) <= 240) send(DeskAction.Edit(DeskDraft(text = it)))
                    }
                    DeskMode.Ink -> {
                        InkPad(view.draft.ink, "desk.ink", enabled) { send(DeskAction.Edit(DeskDraft(ink = it))) }
                        FluentButton("撤销一笔", ButtonStyle.Ghost, Modifier.testTag("desk.undo"),
                            enabled = enabled && view.draft.ink.isNotEmpty()) {
                            send(DeskAction.Edit(DeskDraft(ink = view.draft.ink.dropLast(1))))
                        }
                    }
                    DeskMode.Nudge -> Muted("想你会发到聊天，沿用聊天提醒设置。")
                }
                if (view.mode != DeskMode.Nudge) Muted("仅你们可见，长期保留并加入桌面轮换。对方可开启正文。")
                FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    FluentButton(if (view.mode == DeskMode.Nudge) "发送想你" else "发送便签",
                        ButtonStyle.Love, Modifier.testTag("desk.send"),
                        enabled = enabled && (view.draft.valid || view.mode == DeskMode.Nudge)) {
                        send(DeskAction.Send)
                    }
                    if (view.mode != DeskMode.Nudge) {
                        FluentButton(if (view.draft.valid) "保存本机草稿" else "清除本机草稿", ButtonStyle.Ghost,
                            Modifier.testTag("desk.save"), enabled = enabled) { send(DeskAction.Save) }
                    }
                }
                if (view.result.isNotEmpty()) Text(view.result, Modifier.testTag("desk.result"))
                if (view.settings.example) {
                    Muted("示例 · 晚点一起看月亮？   草稿只保留最近手动保存的一份，不会自动发送。")
                    FluentButton("跳过示例", ButtonStyle.Ghost, Modifier.testTag("desk.skip"), enabled = enabled) {
                        send(DeskAction.Settings(view.settings.copy(example = false)))
                    }
                }
                if (expanded) DeskOptions(view.settings, enabled, send)
                view.rows.forEach { row ->
                    key(row.id) {
                        val date = remember(row.created) {
                            Instant.ofEpochSecond(row.created).atZone(ZoneId.systemDefault()).toLocalDate()
                        }
                        val status = "${if (row.sender == uid) "我" else "对方"} · $date · ${if (row.active) "轮换中" else "已移出"}"
                        FluentListRow(status, tag = "desk.row.${row.id}", trailing = {
                                if (confirm != row.id && (row.active || row.sender == uid)) {
                                    FluentMoreMenu(tag = "desk.note.${row.id}.menu", items = buildList {
                                        if (row.active) add(FluentMenuItem("移出双方轮换", "desk.remove.${row.id}", enabled = enabled) {
                                            send(DeskAction.Change(row.id, DeskOp.Remove))
                                        })
                                        if (row.sender == uid) add(FluentMenuItem("撤回", "desk.withdraw.${row.id}",
                                            destructive = true, enabled = enabled) { confirm = row.id })
                                    })
                                }
                            })
                        if (row.ink.isEmpty()) Text(row.text, Modifier.testTag("desk.note.${row.id}"))
                        else InkPad(row.ink, "desk.note.${row.id}", false) {}
                        if (confirm == row.id && row.sender == uid) {
                            FluentListRow("确认双方删除", destructive = true, tag = "desk.withdraw.${row.id}", enabled = enabled) {
                                confirm = null
                                send(DeskAction.Change(row.id, DeskOp.Withdraw))
                            }
                        }
                    }
                }
                if (view.more) FluentButton("更早的便签", ButtonStyle.Ghost, Modifier.testTag("desk.older"),
                    enabled = enabled) { send(DeskAction.Older) }
            }
        }
    }
}

/** 高级选项收起，关闭和安静时段均只影响本机桌面。 */
@Composable
private fun DeskOptions(settings: DeskSettings, enabled: Boolean, send: (DeskAction) -> Unit): Unit {
    val hours = settings.hours
    fun update(next: MarkerSettings): Unit = send(DeskAction.Settings(settings.copy(hours = next)))
    Muted("约半小时轮换一次，系统可能延迟。仅影响本机桌面，聊天提醒不变。开启正文后，使用此设备的人可能看到文字和手绘。")
    FluentListRow(if (hours.enabled) "关闭桌面传情" else "开启桌面传情", tag = "desk.toggle", enabled = enabled) { update(hours.copy(enabled = !hours.enabled)) }
    FluentListRow(if (settings.reveal) "隐藏桌面正文" else "显示桌面正文", tag = "desk.reveal", enabled = enabled && hours.enabled) {
        send(DeskAction.Settings(settings.copy(reveal = !settings.reveal)))
    }
    FluentListRow(if (hours.quiet) "关闭安静时段" else "启用安静时段",
        subtitle = "${hours.start} 时至 ${hours.end} 时", tag = "desk.quiet", enabled = enabled) { update(hours.copy(quiet = !hours.quiet)) }
    if (hours.quiet) {
        var from by remember(hours.start) { mutableStateOf(hours.start.toString()) }
        var until by remember(hours.end) { mutableStateOf(hours.end.toString()) }
        Row {
            FluentInput("开始小时", from, Modifier.weight(1f).testTag("desk.from")) { from = it.take(2) }
            FluentInput("结束小时", until, Modifier.weight(1f).testTag("desk.until")) { until = it.take(2) }
        }
        val a = from.toIntOrNull() ?: -1
        val b = until.toIntOrNull() ?: -1
        FluentButton("保存时段", ButtonStyle.Ghost, Modifier.testTag("desk.hours"),
            enabled = enabled && a in 0..23 && b in 0..23 && a != b) { update(hours.copy(start = a, end = b)) }
    }
}

/** 统一坐标系，手指按下即消费事件以免与弹层滚动竞争。每次抬手提交一条有界笔画。 */
@Composable
private fun InkPad(ink: List<List<Int>>, tag: String, editable: Boolean, edit: (List<List<Int>>) -> Unit): Unit {
    val color = LocalFluentPalette.current.primary
    val left = remember(ink) { 2048 - ink.sumOf { it.size } }
    val line = remember(ink, editable) { mutableStateListOf<Int>() }
    val input = if (!editable || left <= 0 || ink.size >= 64) Modifier else Modifier.pointerInput(ink, left) {
        awaitEachGesture {
            val down = awaitFirstDown()
            down.consume()
            line.clear()
            line.add(deskPoint(down.position.x / size.width, down.position.y / size.height))
            while (true) {
                val point = awaitPointerEvent().changes.firstOrNull { it.id == down.id } ?: break
                point.consume()
                if (!point.pressed) break
                val value = deskPoint(point.position.x / size.width, point.position.y / size.height)
                if (line.size < left && value != line.last()) line.add(value)
            }
            edit(ink + listOf(line.toList()))
            line.clear()
        }
    }
    Canvas(Modifier.fillMaxWidth().aspectRatio(2.5f).testTag(tag)
        .background(color.copy(alpha = .08f), RoundedCornerShape(14.dp)).then(input)
        .semantics { contentDescription = if (editable) "手绘板" else "手绘便签" }) {
        fun offset(point: Int): Offset = Offset(point / 1001 * size.width / 1000, point % 1001 * size.height / 1000)
        fun stroke(points: List<Int>) {
            if (points.size == 1) drawCircle(color, 1.5.dp.toPx(), offset(points.first()))
            for (i in 1 until points.size) drawLine(color, offset(points[i - 1]), offset(points[i]),
                3.dp.toPx(), StrokeCap.Round)
        }
        ink.forEach { stroke(it) }
        stroke(line)
    }
    if (editable && (left <= 0 || ink.size >= 64)) Muted("已达到画板上限，可撤销后继续")
}

@Preview @Composable
private fun DeskPreview(): Unit {
    FluentGlassTheme { DeskSheet(DeskView(ready = true), "me", {}) {} }
}
