package com.anki.loomi.anniversary

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.NavigateBefore
import androidx.compose.material.icons.automirrored.rounded.NavigateNext
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.compose.ui.window.SecureFlagPolicy
import com.anki.loomi.designsystem.*
import com.anki.loomi.model.*

/** 待处理只列出原因，不展示棋谱。 */
internal fun LineState.pendingLabel(): String = when {
    diskFailed -> "本机棋谱待核对"
    review || failed -> "待核对"
    book?.round?.undo != null -> "悔棋申请"
    book?.round?.phase == LinePhase.Invited -> "对方邀请你"
    else -> "轮到你了"
}

private val LineKind.label: String get() = when (this) {
    LineKind.Three -> "井字棋"
    LineKind.Five -> "五子棋"
}

private val LineMode.label: String get() = when (this) {
    LineMode.Local -> "仅本机"
    LineMode.Async -> "异步"
    LineMode.Live -> "实时"
}

private val LinePhase.label: String get() = when (this) {
    LinePhase.FirstWon -> "先手胜"
    LinePhase.SecondWon -> "后手胜"
    LinePhase.FirstResigned -> "先手认输 · 后手胜"
    LinePhase.SecondResigned -> "后手认输 · 先手胜"
    LinePhase.Draw -> "平局"
    LinePhase.Playing -> "对局中"
    LinePhase.Invited -> "等待接受"
    LinePhase.Closed -> "邀请已关闭"
}

/** 安全窗口内保留同机棋局和独立复盘快照，不把棋谱写入系统可恢复状态。 */
@Composable
internal fun LineDialog(state: LineState, close: () -> Unit, send: (LineIntent) -> Unit): Unit {
    val member = LocalMember.current
    var local by remember { mutableStateOf<LineRound?>(null) }
    var replay by remember { mutableStateOf<LineRecord?>(null) }
    var expanded by remember { mutableStateOf(false) }
    var quitting by remember { mutableStateOf(false) }
    val current = local
    val snapshot = replay
    val valid = member.writable && member.pair.id.isNotBlank() && member.pair.partnerId.isNotBlank() &&
        member.pair.partnerId != member.uid
    // 快速恢复可能合并暂停时的空状态。每次前台激活重新核对，读失败留给手动重试。
    val needsRecords = valid && state.owner == member.key && state.records == null && !state.saving && !state.diskFailed
    LaunchedEffect(state.activation, needsRecords) { if (needsRecords) send(LineIntent.Load) }
    fun leave() {
        if (local != null && local?.moves?.isNotEmpty() == true && local?.record !in state.records.orEmpty()) quitting = true
        else local = null
    }
    fun back() {
        when {
            snapshot != null -> replay = null
            quitting -> quitting = false
            current != null -> leave()
            else -> close()
        }
    }
    Dialog(::back, properties = DialogProperties(securePolicy = SecureFlagPolicy.SecureOn,
        usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        val theme = LocalTheme.current
        CompositionLocalProvider(LocalTheme provides remember(theme) { theme.copy(blur = 0f, tint = 1f) }) {
            Box(Modifier.fillMaxSize().safeDrawingPadding().padding(12.dp), Alignment.Center) {
                GlassSurface(Modifier.widthIn(max = 520.dp).fillMaxWidth().testTag("life.lines")) {
                    key(current != null, snapshot != null, quitting) {
                        var kind by remember { mutableStateOf(LineKind.Five) }
                        var mode by remember { mutableStateOf(LineMode.Async) }
                        Column(Modifier.verticalScroll(rememberScrollState()).padding(16.dp),
                            verticalArrangement = Arrangement.spacedBy(10.dp)) {
                            Row(verticalAlignment = Alignment.CenterVertically) {
                                Heading(if (snapshot == null) "双人下棋" else "逐步复盘", Modifier.weight(1f))
                                if (valid && snapshot == null && !quitting && (current == null || state.diskFailed)) {
                                    FluentMoreMenu(buildList {
                                        if (current == null) {
                                            val book = state.book
                                            if (book?.canInvite == true) {
                                                add(FluentMenuItem("邀请对方 · ${mode.label}${kind.label}", "lines.invite", enabled = !state.busy) {
                                                    send(LineIntent.Send(book, LineRequest(book.couple, LineAction.Invite,
                                                        book.revision, kind = kind, mode = mode)))
                                                })
                                            }
                                            add(FluentMenuItem("刷新联机棋局", "lines.refresh", enabled = !state.busy) {
                                                send(LineIntent.Refresh)
                                            })
                                        }
                                        if (state.diskFailed) add(FluentMenuItem("本机棋谱操作失败 · 重新读取", "lines.reload") {
                                            send(LineIntent.Load)
                                        })
                                    }, tag = "lines.menu")
                                }
                                when {
                                    snapshot != null -> FluentIconButton(Icons.AutoMirrored.Rounded.ArrowBack,
                                        "退出复盘", "lines.return", onClick = ::back)
                                    current != null && !quitting -> FluentIconButton(Icons.AutoMirrored.Rounded.ArrowBack,
                                        "返回选局", "lines.leave", enabled = !state.saving, onClick = ::back)
                                    else -> FluentIconButton(Icons.Rounded.Close, "返回", "lines.close", onClick = ::back)
                                }
                            }
                            if (!valid) {
                                Muted("请先完成配对，只有双方可以一起玩。")
                            } else if (snapshot != null) {
                                Replay(snapshot)
                            } else if (quitting) {
                                Text("离开后本局会清空。可以先返回保存棋谱，保存后仅供复盘。")
                                FluentButton("继续本局", ButtonStyle.Ghost, Modifier.testTag("lines.stay")) { quitting = false }
                                FluentButton("放弃本局", ButtonStyle.Ghost, Modifier.testTag("lines.discard")) { quitting = false; local = null }
                            } else {
                                if (current != null) {
                                    Match(current, state, send, { replay = it }) { action, cell ->
                                        if (local === current) current.change(action, cell)?.let { local = it }
                                    }
                                } else {
                                    Lobby(state, kind, mode, { kind = it }, { mode = it }, send, { replay = it }) {
                                        local = LineRound("", kind, LineMode.Local, LinePhase.Playing, true, emptyList())
                                    }
                                }
                                Archive(state, expanded, { expanded = !expanded }, send) { replay = it }
                            }
                        }
                    }
                }
            }
        }
    }
}

/** 联机局一直由服务端维持。同机开局不变更联机座次或回合。 */
@Composable
private fun Lobby(state: LineState, kind: LineKind, mode: LineMode, selectKind: (LineKind) -> Unit,
    selectMode: (LineMode) -> Unit, send: (LineIntent) -> Unit, replay: (LineRecord) -> Unit, start: () -> Unit): Unit {
    val book = state.book
    val round = book?.round
    if (state.review || state.failed) {
        Muted(if (book == null) "未能确认联机棋局，请刷新核对。不会自动重发。"
            else "上次操作未确认，已重新读取棋局。请核对后再操作。")
    }
    if (book == null) Muted(if (state.busy) "正在读取联机棋局…" else "仅本机 · 联机对局需要联网且服务端支持。")
    if (book != null && round != null) {
        Muted("已同步 · 仅配对双方可见，保留本局与上一局结果。")
        key(round.id) {
            Match(round, state, send, replay) { action, cell ->
                send(LineIntent.Send(book, LineRequest(book.couple, action, book.revision, round.id, cell = cell)))
            }
        }
    }
    Heading(if (book?.canInvite == false) "另开同机局" else "开一局")
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        for (option in LineKind.entries) {
            FluentChip(option.label, selected = kind == option, tag = "lines.$option", onClick = { selectKind(option) })
        }
    }
    Muted(if (kind == LineKind.Five) "15 路棋盘，横竖斜连成五子或更多即胜。"
        else "双方轮流画叉和圈，先连成一线的获胜。")
    FluentButton("同机轮流玩", ButtonStyle.Primary, Modifier.testTag("lines.local"), onClick = start)
    if (book?.canInvite == true) {
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            for (option in listOf(LineMode.Async, LineMode.Live)) {
                FluentChip(option.label, selected = mode == option, tag = "lines.$option", onClick = { selectMode(option) })
            }
        }
        Muted("你先手，仅配对双方可见。" + if (mode == LineMode.Live) "双方打开生活页即可实时跟进，断线后可续局。"
            else "各自在待处理里接着下，无需同时在线。")
    }
    book?.previous?.let { previous ->
        Heading("上一局 · ${previous.kind.label} · ${previous.phase.label}")
        RecordActions(previous.record, state, send, replay, "prior")
    }
}

/** 确认操作以当前版本为界。悔棋申请期间双方均不能落子。 */
@Composable
private fun Match(
    round: LineRound, state: LineState, send: (LineIntent) -> Unit, replay: (LineRecord) -> Unit,
    act: (LineAction, Int?) -> Unit,
): Unit {
    val local = round.mode == LineMode.Local
    val enabled = local || !state.busy
    val kind = round.kind
    val requester = round.undo
    val seat = if (local) "" else " · 我是${kind.side(round.first)}"
    Heading("${round.mode.label} · ${kind.label}$seat")
    @Composable fun action(label: String, command: LineAction): Unit {
        FluentButton(label, ButtonStyle.Ghost, Modifier.testTag("lines.$command"), enabled = enabled) { act(command, null) }
    }
    if (round.phase == LinePhase.Invited) {
        if (round.first) {
            Muted("已邀请对方，等待接受。")
            action("取消邀请", LineAction.Cancel)
        } else {
            Text("对方邀请你下棋，对方先手。")
            action("接受邀请", LineAction.Accept)
            action("拒绝邀请", LineAction.Decline)
        }
        return
    }
    if (round.phase.finished || round.phase == LinePhase.Closed) {
        Heading(round.phase.label, Modifier.testTag("lines.result"))
        if (round.phase == LinePhase.Closed) return
    } else if (requester != null) {
        val count = round.undoCount(requester)
        if (requester == round.first) {
            Text("已申请退回 $count 手，等待对方同意。")
            action("撤回申请", LineAction.Withdraw)
        } else {
            Text("对方申请悔棋。退回 $count 手后，对方重新落子。")
            FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                action("同意退回 $count 手", LineAction.Approve)
                action("拒绝悔棋", LineAction.Reject)
            }
        }
    } else {
        val turn = if (local) "轮到${kind.side(round.firstTurn)}" else if (round.canPlay) "轮到你了" else "等对方落子"
        Text("第 ${round.moves.size + 1} 手 · $turn", Modifier.testTag("lines.turn"))
        if (round.canPlay) Muted("先选点，再确认落子。")
    }
    val record = round.record
    record.moves.lastOrNull()?.let { Muted("上一手 · ${kind.side(!round.firstTurn)} · ${kind.location(it)}") }
    LineBoard(record, round.canPlay, ready = enabled) { cell -> act(LineAction.Play, cell) }
    if (round.canUndo) {
        action(if (local) "退回上一手" else "申请悔棋 · 退回 ${round.undoCount(round.first)} 手", LineAction.Undo)
    }
    RecordActions(record, state, send, replay)
    if (!local && round.phase == LinePhase.Playing) {
        var confirming by remember(state.book?.revision) { mutableStateOf(false) }
        if (confirming) {
            Text("确认认输并结束本局？")
            FluentButton("继续下棋", ButtonStyle.Ghost, Modifier.testTag("lines.keep")) { confirming = false }
            action("确认认输", LineAction.Resign)
        } else FluentButton("认输", ButtonStyle.Ghost, Modifier.testTag("lines.resign")) { confirming = true }
    }
}

/** 手动保存当前可见棋谱。达到上限时不自动清除任何旧棋谱。 */
@Composable
private fun RecordActions(
    record: LineRecord, state: LineState, send: (LineIntent) -> Unit, replay: (LineRecord) -> Unit, prefix: String = "lines",
): Unit {
    if (record.moves.isEmpty()) return
    val saved = state.records
    val canSave = saved != null && record !in saved && saved.size < 12
    FluentListRow("棋谱", subtitle = when {
        saved == null -> null
        record in saved -> "棋谱已存本机"
        saved.size >= 12 -> "已有 12 份，请先删除旧棋谱。"
        else -> null
    }, trailing = {
        FluentMoreMenu(buildList {
            add(FluentMenuItem("逐步复盘", "$prefix.replay") { replay(record) })
            if (canSave) add(FluentMenuItem("保存棋谱到本机", "$prefix.save", enabled = !state.saving) {
                send(LineIntent.Save(record))
            })
        }, tag = "$prefix.record.menu")
    })
}

/** 列表只引用本机快照，删除须确认。 */
@Composable
private fun Archive(
    state: LineState, expanded: Boolean, toggle: () -> Unit, send: (LineIntent) -> Unit, replay: (LineRecord) -> Unit,
): Unit {
    val rows = state.records.orEmpty()
    if (rows.isEmpty()) return
    var deleting by remember(rows) { mutableStateOf<LineRecord?>(null) }
    FluentListRow("本机棋谱 · ${rows.size} / 12", tag = "lines.records", showChevron = true) { toggle(); deleting = null }
    if (!expanded) return
    Muted("仅本机 · 保存时的棋谱只供复盘，解除配对后清除。")
    rows.forEachIndexed { index, row ->
        FluentListRow(row.kind.label, subtitle = "${row.moves.size} 手 · ${row.phase.label}", showChevron = true,
            tag = "lines.record.$index", trailing = if (deleting == row) null else ({
                FluentMoreMenu(listOf(FluentMenuItem("删除", "lines.remove.$index", destructive = true) {
                    deleting = row
                }), tag = "lines.record.menu.$index")
            })) { replay(row) }
        if (deleting == row) {
            FluentButton("取消删除", ButtonStyle.Ghost, Modifier.testTag("lines.keepRecord")) { deleting = null }
            FluentButton("确认删除", ButtonStyle.Danger, Modifier.testTag("lines.delete"),
                enabled = !state.saving) { send(LineIntent.Delete(row)) }
        }
    }
}

/** 步数只裁剪棋谱的只读视图，返回时不覆盖原局或联机新回合。 */
@Composable
private fun Replay(record: LineRecord): Unit {
    var step by remember(record) { mutableIntStateOf(0) }
    val total = record.moves.size
    val view = remember(record, step) { record.copy(moves = record.moves.take(step)) }
    Heading("${record.kind.label} · $step / $total 手", Modifier.testTag("lines.step"))
    if (step == total) Text(record.phase.label)
    view.moves.lastOrNull()?.let { Muted("${record.kind.side(step % 2 == 1)} · ${record.kind.location(it)}") }
    LineBoard(view, playable = false, ready = false) {}
    FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
        FluentIconButton(Icons.AutoMirrored.Rounded.NavigateBefore, "上一步", "lines.previous", enabled = step > 0) { step = (step - 1).coerceAtLeast(0) }
        FluentIconButton(Icons.AutoMirrored.Rounded.NavigateNext, "下一步", "lines.next", enabled = step < total) { step = (step + 1).coerceAtMost(total) }
        FluentButton("回到开局", ButtonStyle.Ghost, Modifier.testTag("lines.begin")) { step = 0 }
        FluentButton("最后一手", ButtonStyle.Ghost, Modifier.testTag("lines.end")) { step = total }
    }
}

@Preview
@Composable
private fun LineLobbyPreview(): Unit {
    FluentGlassTheme {
        var kind by remember { mutableStateOf(LineKind.Five) }
        var mode by remember { mutableStateOf(LineMode.Async) }
        Column { Lobby(LineState(), kind, mode, { kind = it }, { mode = it }, {}, {}, {}) }
    }
}
