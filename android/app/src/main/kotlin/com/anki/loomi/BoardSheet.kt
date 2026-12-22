package com.anki.loomi

import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Undo
import androidx.compose.material.icons.rounded.ChevronLeft
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.anki.loomi.designsystem.*
import com.anki.loomi.model.*
import com.anki.loomi.sync.Sync
import kotlinx.coroutines.launch

/** 宿主随账号和配对销毁；预览冻结为不可变笔画列表，离开后释放。 */
@Composable
internal fun BoardRoute(sync: Sync, member: Membership, session: String, close: () -> Unit): Unit {
    val active by sync.board.collectAsStateWithLifecycle()
    val room = active?.takeIf { it.matches(member, session) }
    if (room == null) {
        FluentSheet("双人白板", close) { Muted("请联网核实登录与配对，核实后恢复本机笔画") }
        return
    }
    key(room) {
        val book by room.book.collectAsStateWithLifecycle()
        val notice by room.notice.collectAsStateWithLifecycle()
        val online by room.online.collectAsStateWithLifecycle()
        val scope = rememberCoroutineScope()
        var preview by remember { mutableStateOf<List<BoardRow>?>(null) }
        LaunchedEffect(room) { room.refresh() }
        BoardSheet(book, member.uid, online, notice, close, room::edit,
            { scope.launch { room.vote(it) } }, { preview = it }, { room.edit { it } })
        preview?.let { BoardExport(it, member, session, room) { preview = null } }
    }
}

/** 确认框绑定版本，任何远端变更都撤销旧选择。 */
private enum class BoardPrompt { New, Copy, Recover, Publish, Ask, Clear, Reject }

/** 入口只展示画板与常用工具，更多笔色、历史、双人清空和另存按需展开。 */
@Composable
internal fun BoardSheet(book: BoardBook, uid: String, online: Boolean, notice: String, close: () -> Unit,
    edit: ((BoardBook) -> BoardBook) -> Unit, vote: (BoardOp) -> Unit, preview: (List<BoardRow>) -> Unit,
    retry: () -> Unit = {}): Unit {
    val boards = remember(book) { book.boards }
    var selected by remember { mutableStateOf(boards.lastOrNull()?.board.orEmpty()) }
    val board = boards.find { it.board == selected }?.board ?: boards.lastOrNull()?.board.orEmpty()
    LaunchedEffect(board) { if (selected.isEmpty()) selected = board }
    var picker by remember { mutableStateOf(false) }
    val pending = remember(book, board) { book.pending(board) }
    val versions = remember(book.rows, pending, board) {
        book.rows.filter { it.op.board == board } + pending.map { it.row }
    }
    // 本机事件尚无服务器序号。按操作编号选版，即使恰好收到回执也不会跳到其他笔画。
    var selectedVersion by remember(board) { mutableStateOf<String?>(null) }
    val versionIndex = versions.indexOfFirst { it.op.id == selectedVersion }
    val history = versions.getOrNull(versionIndex)
    val view = remember(book, board, history) {
        if (history == null) book.view(board) else book.preview(board, history)
    }
    val conflicts = remember(book, board) { book.conflicts(board) }
    val local = pending.any { it.local }
    val editable = history == null && board.isNotEmpty() && conflicts.none { it.row.op.epoch == view.epoch }
    var prompt by remember(board, history) { mutableStateOf<BoardPrompt?>(null) }
    var title by remember(board, history) { mutableStateOf("") }
    var brush by remember { mutableStateOf(false) }
    var erase by remember { mutableStateOf(false) }
    var width by remember { mutableIntStateOf(8) }
    var color by remember { mutableIntStateOf(0) }
    var confirm by remember(board, view.version, history, pending, online) { mutableStateOf<BoardPrompt?>(null) }
    fun command(op: BoardOp, anchor: Long? = null) {
        // 权限只可收紧。落笔时看到仅本机，即使写盘前服务恢复也须保留此限制。
        val privateAtInput = !book.supported || (op.board == board && local)
        edit { it.enqueue(op, uid, anchor, localOnly = privateAtInput) }
    }
    fun named(action: BoardPrompt) {
        picker = false
        title = when (action) {
            BoardPrompt.New -> "白板 ${boards.size + 1}"
            BoardPrompt.Copy -> view.name.boardNamePrefix() + " · 副本"
            BoardPrompt.Recover -> view.name.boardNamePrefix() + " · 旧稿"
            BoardPrompt.Publish, BoardPrompt.Ask, BoardPrompt.Clear, BoardPrompt.Reject -> return
        }
        prompt = action
    }
    val scroll = rememberScrollState()
    FluentSheet("双人白板", close, Modifier.testTag("board.sheet"), sheetGesturesEnabled = false,
        onBack = when {
            confirm != null -> ({ confirm = null })
            prompt != null -> ({ prompt = null })
            else -> null
        }, backTag = if (confirm != null) "board.cancel" else "board.cancelName", headerActions = {
            FluentMoreMenu(tag = "board.menu", items = buildList {
                add(FluentMenuItem("新建", "board.new") { named(BoardPrompt.New) })
                if (versions.isNotEmpty()) add(FluentMenuItem(if (history == null) "历史" else "回到当前", "board.history") {
                    selectedVersion = if (history == null) versions.last().op.id else null
                })
                if (board.isNotEmpty()) add(FluentMenuItem("导图或发到聊天", "board.export") { preview(view.ink) })
                if (history != null) add(FluentMenuItem("另存", "board.copy") { named(BoardPrompt.Copy) })
                if (!online || notice.isNotEmpty()) add(FluentMenuItem("重试", "board.retry", onClick = retry))
                if (board.isNotEmpty() && history == null) {
                    if (conflicts.isNotEmpty()) {
                        add(FluentMenuItem("预览旧稿", "board.old") { preview(book.recovery(board).ink) })
                        add(FluentMenuItem("另存旧稿", "board.recover") { named(BoardPrompt.Recover) })
                    }
                    if (local && online) add(FluentMenuItem("同步此板", "board.publish") { confirm = BoardPrompt.Publish })
                    if (pending.isEmpty()) {
                        val proposal = view.proposal
                        if (proposal == null) add(FluentMenuItem("申请清空", "board.ask", destructive = true, enabled = online) {
                            confirm = BoardPrompt.Ask
                        }) else {
                            val mine = proposal.actor == uid
                            if (!mine) add(FluentMenuItem("同意清空", "board.clear", destructive = true, enabled = online) {
                                confirm = BoardPrompt.Clear
                            })
                            add(FluentMenuItem(if (mine) "撤回申请" else "保留画面", "board.reject", enabled = online) {
                                confirm = BoardPrompt.Reject
                            })
                        }
                    }
                }
            })
        }) {
        Column(Modifier.fillMaxWidth().imePadding().verticalScroll(scroll),
            verticalArrangement = Arrangement.spacedBy(8.dp)) {
            val status = when {
                local || !book.supported -> "仅本机 · 可画图与导出"
                conflicts.isNotEmpty() -> "待处理 · 旧稿不会自动补回"
                pending.isNotEmpty() -> "待同步 · ${pending.size} 笔"
                !online -> "仅本机缓存 · 联网后刷新"
                else -> "已同步 · 双方可见"
            }
            if (board.isNotEmpty()) FluentListRow(view.name, showChevron = true, tag = "board.choose") { picker = !picker }
            if (picker) for (choice in boards) {
                FluentListRow(choice.name, tag = "board.pick.${choice.id}") {
                    selected = choice.id
                    picker = false
                }
            }
            if (prompt != null) {
                FluentInput("画板名称 · 最多 40 字", title, Modifier.testTag("board.name")) {
                    if (it.codePointCount(0, it.length) <= 40) title = it
                }
                Actions {
                    FluentButton(if (prompt == BoardPrompt.New) "创建" else "另存为新画板", ButtonStyle.Primary,
                        Modifier.testTag("board.create"), enabled = title.trim().validBoardName()) {
                        val name = title.trim()
                        val action = prompt
                        if (action == BoardPrompt.Recover) {
                            val target = messageKey()
                            edit { it.recover(board, name, uid, target) }
                            selected = target
                        } else if (action == BoardPrompt.Copy && history?.seq == 0L) {
                            val target = messageKey()
                            // 另存依据当前预览；排队期间的新回执和对方操作只更新写入目标。
                            edit { latest -> book.copyLocal(board, history, name, uid, target, destination = latest) }
                            selected = target
                        } else {
                            val id = messageKey()
                            val source = if (action == BoardPrompt.Copy) board else ""
                            command(BoardOp(BoardKind.Create, id, id, name = name, source = source,
                                base = if (source.isBlank()) 0 else view.version))
                            selected = id
                        }
                        selectedVersion = null
                        prompt = null
                    }
                }
            }
            Muted(status)
            if (notice.isNotEmpty()) Muted(notice)
            if (!online && !book.supported) Muted("离线或服务暂未支持，本机作品需在联网后确认同步")
            if (book.example) {
                Muted("示例 · 一起画今晚的月亮。橡皮可擦双方的笔画，撤销只回退自己的一笔。")
                FluentListRow("跳过示例", tag = "board.skip") { edit { it.copy(example = false) } }
            }
            if (board.isEmpty()) return@Column
            if (editable) {
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    FluentChip(if (erase) "切回画笔" else "画笔 · ${BoardColor.entries[color].label}",
                        selected = brush && !erase, tag = "board.brush", onClick = {
                            if (erase) erase = false else brush = !brush
                        })
                    FluentChip("橡皮", selected = erase, tag = "board.eraser", onClick = { erase = !erase; brush = false })
                    val undo = view.undo(uid)
                    FluentIconButton(Icons.AutoMirrored.Rounded.Undo, "撤销", "board.undo", enabled = undo != null) {
                        if (undo != null) command(BoardOp(BoardKind.Undo, messageKey(), board, view.epoch, target = undo.op.id))
                    }
                }
                if (brush) {
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        for (tone in BoardColor.entries) FluentChip(tone.label, color == tone.ordinal,
                            { color = tone.ordinal }, tag = "board.color.${tone.ordinal}")
                    }
                    FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                        for ((size, label) in listOf(4 to "细", 8 to "中", 20 to "粗"))
                            FluentChip(label, width == size, { width = size }, tag = "board.width.$size")
                    }
                }
            }
            if (history != null) {
                val localIndex = versionIndex + 1 - (versions.size - pending.size)
                val version = if (history.seq > 0L) "版本 ${history.seq}" else "本机记录 $localIndex / ${pending.size}"
                FluentListRow(version, subtitle = "${if (history.actor == uid) "我" else "对方"} · ${history.op.label()}",
                    trailing = {
                        FluentIconButton(Icons.Rounded.ChevronLeft, "上一版", "board.previous", enabled = versionIndex > 0) {
                            selectedVersion = versions[versionIndex - 1].op.id
                        }
                        FluentIconButton(Icons.Rounded.ChevronRight, "下一版", "board.next", enabled = versionIndex < versions.lastIndex) {
                            selectedVersion = versions[versionIndex + 1].op.id
                        }
                    })
            }
            if (editable) key(board) {
                BoardPad(view.ink, width, color, erase) { points ->
                    if (erase) {
                        val hit = points.firstNotNullOfOrNull(view::hit)
                        if (hit != null) command(BoardOp(BoardKind.Erase, messageKey(), board, view.epoch, target = hit.op.id), view.version)
                    } else command(BoardOp(BoardKind.Draw, messageKey(), board, view.epoch,
                        points = points, color = color, width = width), view.version)
                }
            } else BoardPad(view.ink)
            if (history != null) return@Column
            if (conflicts.isNotEmpty()) Muted("旧版未同步的笔画已隔离，可预览后另存，原板不受影响。")
            if (pending.isEmpty()) view.proposal?.let { proposal ->
                val mine = proposal.actor == uid
                Muted(if (mine) "等待对方同意，继续绘画会取消申请" else "对方希望清空此版本，继续绘画会取消申请")
            }
            val action = confirm
            if (action != null) {
                if (action == BoardPrompt.Publish) {
                    val localRows = pending.filter { it.local }
                    Muted("仅同步「${view.name}」的 ${localRows.size} 条本机记录。对方可逐版查看绘制、擦除和撤销历史，包含已删除的笔画。")
                    FluentListRow("逐版预览", showChevron = true, tag = "board.review") {
                        selectedVersion = localRows.last().row.op.id
                        confirm = null
                    }
                }
                Muted(when (action) {
                    BoardPrompt.Publish -> "将这块本机画板的名称及全部笔画历史同步给对方？"
                    BoardPrompt.Ask, BoardPrompt.Clear -> "双方同意后仅清空当前画面，历史仍可查看和另存。确认版本 ${view.version}？"
                    BoardPrompt.Reject -> "取消清空申请，保留当前画面？"
                    BoardPrompt.New, BoardPrompt.Copy, BoardPrompt.Recover -> return@Column
                })
                val style = if (action == BoardPrompt.Clear || action == BoardPrompt.Ask) ButtonStyle.Danger else ButtonStyle.Primary
                FluentButton("确认", style, Modifier.testTag("board.confirm")) {
                    val kind = when (action) {
                        BoardPrompt.Ask -> BoardKind.Ask
                        BoardPrompt.Clear -> BoardKind.Clear
                        BoardPrompt.Reject -> BoardKind.Reject
                        BoardPrompt.Publish -> { edit { it.publish(board, pending) }; null }
                        BoardPrompt.New, BoardPrompt.Copy, BoardPrompt.Recover -> null
                    }
                    if (kind != null) vote(BoardOp(kind, messageKey(), board, view.epoch, view.version))
                    confirm = null
                }
            }
        }
    }
}

/** 历史展示动作发起者，另存不篡改原笔画的归属。 */
private fun BoardOp.label(): String = when (kind) {
    BoardKind.Create -> if (source.isBlank()) "创建" else "另存版本 $base"
    BoardKind.Draw -> "画了一笔"
    BoardKind.Erase -> "擦除一笔"
    BoardKind.Undo -> "撤销一笔"
    BoardKind.Ask -> "申请清空"
    BoardKind.Clear -> "同意并清空"
    BoardKind.Reject -> "取消清空"
}

@Preview @Composable
private fun BoardPreview(): Unit {
    FluentGlassTheme { BoardSheet(BoardBook(), "me", false, "", {}, {}, {}, {}) }
}
