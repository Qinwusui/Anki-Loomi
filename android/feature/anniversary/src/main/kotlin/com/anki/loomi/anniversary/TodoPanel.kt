package com.anki.loomi.anniversary

import android.Manifest
import android.app.NotificationManager
import android.os.Build
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.ui.Alignment
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.TextRange
import androidx.compose.ui.text.input.TextFieldValue
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.anki.loomi.designsystem.*
import com.anki.loomi.model.*
import com.anki.loomi.sync.changesTo
import com.anki.loomi.sync.TextEdit
import com.anki.loomi.sync.LifeEdit
import com.anki.loomi.sync.TaskEdit
import com.anki.loomi.sync.taskEdit
import com.anki.loomi.sync.ordinary
import java.time.LocalDate
import java.time.ZoneId

/** 今日、近期仅展示本人负责的未完成项。 */
internal fun TodoState.upcoming(uid: String, day: LocalDate, zone: ZoneId): List<AgendaDate> = rows.mapNotNull {
    if (it.task.done || !it.personal(uid)) return@mapNotNull null
    val time = it.task.deadline()?.atZone(zone) ?: return@mapNotNull null
    val due = time.toLocalDate()
    if (due > day.plusDays(7)) return@mapNotNull null
    val label = if (due < day) "已逾期" else time.toLocalTime().toString()
    AgendaDate(maxOf(day, due), "待办 · $label  ${it.task.title}")
}

/** 指派和冲突展示相同的完整内容，接受不触发系统写入或提醒。 */
@Composable
internal fun TodoSummary(task: Todo, modifier: Modifier = Modifier): Unit {
    Heading(if (task.done) "已完成 · ${task.title}" else task.title)
    task.shopping?.let { Muted(it.summary(), modifier) }
    if (task.date.isNotEmpty()) Muted(task.deadlineLabel(), modifier)
    task.steps.forEach { Text((if (it.done) "完成 · " else "未完成 · ") + it.title) }
}

/** 月底顺延到二月后仍以最初的日号为准。 */
private fun Todo.deadlineLabel(): String {
    val rule = if (repeat == Rhythm.Monthly) {
        val day = anchor.takeIf { it > 0 } ?: LocalDate.parse(date).dayOfMonth
        "每月 $day 日（短月取月末）"
    } else repeat.label
    return "$date  $time  $zone · $rule"
}

/** 仅展示对方发起的邀请。 */
@Composable
internal fun TodoInbox(s: TodoState, send: (TodoIntent) -> Unit): Unit {
    s.inbox(LocalMember.current.uid).forEach { item ->
        Heading(if (item.task.shopping == null) "待办 · 伴侣希望你负责" else "购物 · 伴侣希望你负责")
        TodoSummary(item.task)
        Muted("接受后由你负责，不会自动开启提醒")
        FlowRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FluentButton("接受", ButtonStyle.Primary, Modifier.testTag("todo.accept.${item.id}"), enabled = s.online && !s.busy) {
                send(TodoIntent.Change(item, TodoAction.Accept))
            }
            FluentButton("拒绝", ButtonStyle.Ghost, Modifier.testTag("todo.decline.${item.id}"), enabled = s.online && !s.busy) {
                send(TodoIntent.Change(item, TodoAction.Decline))
            }
        }
    }
}

/** 只记用户编辑的差异。离线时表单退出组合，原始标题和子任务不保留。 */
@Immutable
private data class TodoEditor(
    val id: String? = null, val revision: Long = 0,
    val title: TextEdit? = null, val steps: TextEdit? = null,
    val due: Boolean? = null, val date: String? = null, val time: String? = null,
    val zone: String? = null, val repeat: Rhythm? = null, val minutes: String? = null,
)

/** 待办主页、详情与编辑复用同一个 FluentSheet 容器。 */
@Composable
internal fun TodoPanel(s: TodoState, exchange: () -> Unit, close: () -> Unit, initialId: String? = null,
    send: (TodoIntent) -> Unit): Unit {
    val uid = LocalMember.current.uid
    val enabled = LocalMember.current.writable && s.ready && !s.busy && !s.checking
    val key = LocalMember.current.key
    // 系统权限弹窗会触发暂停。新建的本机输入在同一登录内保留，不进入可保存状态。
    var draft by remember(key, s.saved) { mutableStateOf<TodoEditor?>(null) }
    var editor by remember(key, s.scope, s.saved) { mutableStateOf<TodoEditor?>(null) }
    // 离线只留下最后一次有效差异，不在编辑器保存共享内容。
    var submission by remember(key, s.scope, s.saved, editor) { mutableStateOf<LifeEdit?>(null) }
    var detail by remember(key, s.scope) { mutableStateOf(initialId) }
    val tag = if (initialId == null) "life.todos" else "life.link"
    val conflict = s.conflict
    val other = conflict?.let { change -> s.rows.find { it.id == change.before?.id } }?.takeIf { s.online }
    val creating = draft
    val edit = editor
    val row = s.rows.find { it.id == detail }
    val editing = edit != null && (edit.id == null || (row != null && row.id == edit.id))
    val back: (() -> Unit)? = when {
        creating != null -> ({ draft = null })
        editing -> ({ editor = null })
        else -> null
    }
    if (!s.checking && other == null && creating == null && edit == null && row != null) {
        TodoDetails(row, s, close, tag, { if (initialId != null) close() else detail = null },
            { editor = TodoEditor(row.id, row.revision) }, send)
        return
    }
    FluentSheet(when {
        other != null -> "核对最新版本"
        creating != null -> "新建待办"
        editing -> "编辑待办"
        else -> "待办"
    }, close, Modifier.imePadding().testTag(tag), onBack = back, backTag = "todo.back", backEnabled = !s.busy,
        headerActions = {
            if (!s.checking && other == null && creating == null && !editing) {
                val menu = buildList {
                    if (edit == null || s.online) add(FluentMenuItem("加密交换", "todo.exchange", enabled = enabled, onClick = exchange))
                    if (s.problem.isNotEmpty() || edit == null) {
                        val refreshTag = if (s.problem.isNotEmpty()) "todo.retry" else "todo.refresh"
                        add(FluentMenuItem("刷新", refreshTag, enabled = !s.busy) { send(TodoIntent.Refresh) })
                    }
                }
                if (menu.isNotEmpty()) FluentMoreMenu(menu, tag = "todo.menu")
            } else if (!s.checking && s.problem.isNotEmpty()) {
                FluentMoreMenu(listOf(FluentMenuItem("刷新", "todo.retry", enabled = !s.busy) { send(TodoIntent.Refresh) }), tag = "todo.menu")
            }
        }) {
    if (s.checking) {
        Muted("正在核对最新版本…")
        return@FluentSheet
    }
        if (s.problem.isNotEmpty()) Muted(s.problem)
        if (conflict != null && other != null) {
            Heading("最新版本")
            TodoSummary(other.task)
            Heading("我的修改")
            var choice by remember(other, conflict) { mutableStateOf(conflict.task) }
            val resolved = conflict.copy(task = choice)
            TodoSummary(choice)
            if (s.unresolved.isNotEmpty()) {
                Muted(s.unresolved)
                FluentButton("重新编辑", ButtonStyle.Ghost, Modifier.testTag("todo.recheck")) {
                    detail = other.id
                    // 只恢复本人相对已授权新版本的修改，未变字段仍跟随当前版本。
                    val mine = conflict.task
                    val latest = other.task
                    editor = TodoEditor(other.id, other.revision, conflict.changes?.title, conflict.changes?.steps,
                        due = mine.date.isNotEmpty().takeIf { it != latest.date.isNotEmpty() },
                        date = mine.date.takeUnless { it == latest.date },
                        time = mine.time.takeUnless { it == latest.time },
                        zone = mine.zone.takeUnless { it == latest.zone },
                        repeat = mine.repeat.takeUnless { it == latest.repeat },
                        minutes = conflict.minutes.toString())
                    send(TodoIntent.Dismiss)
                }
            }
            if (s.reselect) {
                Muted("子任务已变更，请在最新清单中重新选择要更改的项目。")
                choice.steps.forEachIndexed { index, step ->
                    FluentListRow((if (step.done) "取消完成 · " else "标记完成 · ") + step.title, tag = "todo.reselect.$index",
                        enabled = enabled) {
                        choice = choice.copy(steps = choice.steps.mapIndexed { i, item ->
                            if (i == index) item.copy(done = !item.done) else item
                        })
                    }
                }
            }
            val confirmed = enabled && s.unresolved.isEmpty() && (!s.reselect || choice.steps != conflict.task.steps)
            FluentButton("保留最新版本", ButtonStyle.Primary, Modifier.testTag("todo.keep"), enabled = enabled) {
                editor = null
                send(TodoIntent.Dismiss)
            }
            FluentButton("我的另存为本机副本", ButtonStyle.Ghost, Modifier.testTag("todo.copy"), enabled = confirmed) {
                send(resolved.copy(before = null))
            }
            FluentButton("确认将我的修改同步给双方", ButtonStyle.Danger, Modifier.testTag("todo.overwrite"), enabled = confirmed && s.online) {
                send(resolved.copy(before = other))
            }
            return@FluentSheet
        }
        if (creating != null) {
            if (s.ready) TodoForm(null, creating, s, { draft = it }, send)
            else Muted("正在读取本机待办…")
            return@FluentSheet
        }
        if (edit != null) {
            if (edit.id == null || (row != null && row.id == edit.id)) {
                if (row != null && row.revision != edit.revision) {
                    Heading("当前版本 · 请对照确认修改")
                    TodoSummary(row.task)
                }
                TodoForm(row, edit, s, { editor = it }, send) { submission = it }
                return@FluentSheet
            }
            if (edit.revision > 0 && !s.online) {
                Muted("共享内容已隐藏。联网重新核对后可继续编辑。")
                submission?.let { pending ->
                    FluentButton("提交修改 · 联网后双方可见", ButtonStyle.Ghost, Modifier.testTag("todo.queue"), enabled = enabled) { send(TodoIntent.Queue(pending)) }
                }
                if (s.problem.isEmpty()) FluentButton("重新连接", ButtonStyle.Ghost, Modifier.testTag("todo.reconnect")) { send(TodoIntent.Refresh) }
                FluentButton("放弃本次修改", ButtonStyle.Ghost, Modifier.testTag("todo.discard")) { editor = null; detail = null; send(TodoIntent.Dismiss) }
                return@FluentSheet
            }
            if (s.ready) LaunchedEffect(edit) { editor = null; detail = null }
        }
        if (row != null) return@FluentSheet
        FluentButton("新建待办", ButtonStyle.Primary, Modifier.testTag("todo.add"), enabled = enabled) { draft = TodoEditor() }
        Muted(if (s.online) "新建仅本机。选择同步后，双方可查看和修改。" else "仅本机。联网且服务支持后可协作和指派。")
        if (s.ready && s.rows.isEmpty()) Muted("还没有待办，可先记下一件小事。")
        s.rows.forEach { item ->
            key(item.id) {
                val task = item.task
                val status = when {
                    item.id in s.pendingEdits -> "有修改待同步 · 见生活待处理"
                    item.revision == 0L -> "仅本机"
                    item.requestedBy == uid -> "已同步 · 等待对方接受"
                    item.requestedBy.isNotBlank() -> "已同步 · 请在待处理答复"
                    item.assignee == uid -> "已同步 · 我负责"
                    item.assignee.isNotBlank() -> "已同步 · 伴侣负责"
                    else -> "已同步 · 可认领"
                }
                val due = if (task.date.isEmpty()) "" else " · ${task.date} ${task.time} ${task.zone}"
                FluentListRow(task.title, subtitle = status + due, badgeText = "已完成".takeIf { task.done },
                    badgeTone = Tone.Success, showChevron = true, tag = "todo.open.${item.id}") { detail = item.id }
            }
        }
    }
}

/** 两人均可操作完成与子任务。只有发起人能撤销指派，只有负责人能释放认领。 */
@Composable
private fun TodoDetails(row: TodoItem, s: TodoState, close: () -> Unit, tag: String, back: () -> Unit, edit: () -> Unit, send: (TodoIntent) -> Unit): Unit {
    val task = row.task
    val uid = LocalMember.current.uid
    val local = row.revision == 0L
    val enabled = !s.busy && LocalMember.current.writable && (local || s.online) && row.id !in s.pendingEdits
    val minutes = s.minutes[row.id] ?: 0
    var deleting by remember(row) { mutableStateOf(false) }
    fun save(next: Todo) { send(TodoIntent.Save(row, next, minutes)) }
    fun change(action: TodoAction) { send(TodoIntent.Change(row, action)) }
    FluentSheet(task.title, close, Modifier.testTag(tag), onBack = back, backTag = "todo.back", headerActions = {
        FluentMoreMenu(buildList {
            add(FluentMenuItem("编辑及提醒", "todo.edit", enabled = enabled, onClick = edit))
            if (s.problem.isNotEmpty()) {
                add(FluentMenuItem("刷新", "todo.retry", enabled = !s.busy) { send(TodoIntent.Refresh) })
            }
            when {
                local -> add(FluentMenuItem("确认同步给双方", "todo.publish", enabled = enabled && s.online) {
                    change(TodoAction.Save)
                })
                row.requestedBy == uid -> add(FluentMenuItem("撤销指派", "todo.cancel", enabled = enabled) { change(TodoAction.Cancel) })
                row.requestedBy.isNotEmpty() -> Unit
                row.assignee == uid -> add(FluentMenuItem("放弃认领", "todo.release", enabled = enabled) { change(TodoAction.Release) })
                row.assignee.isNotBlank() || task.done -> Unit
                else -> {
                    add(FluentMenuItem("我来认领", "todo.claim", enabled = enabled) { change(TodoAction.Claim) })
                    add(FluentMenuItem("请伴侣接受指派", "todo.assign", enabled = enabled) { change(TodoAction.Assign) })
                }
            }
            if (row.owner == uid && !deleting) {
                add(FluentMenuItem("删除", "todo.delete", destructive = true, enabled = enabled) { deleting = true })
            }
        }, tag = "todo.detail.menu")
    }) {
        if (s.problem.isNotEmpty()) Muted(s.problem)
        if (row.id in s.pendingEdits) Muted("修改待同步 · 请在生活页待处理核对")
        if (task.date.isNotEmpty()) Muted(task.deadlineLabel())
        if (minutes > 0) Muted("仅此设备提前 $minutes 分钟提醒")
        task.steps.forEachIndexed { index, step ->
            FluentListRow(step.title, subtitle = if (step.done) "已完成" else "未完成", tag = "todo.step.$index",
                enabled = enabled) {
                save(task.copy(steps = task.steps.mapIndexed { i, v -> if (index == i) v.copy(done = !v.done) else v }))
            }
        }
        if (row.requestedBy.isNotEmpty()) Muted("修改内容会取消本次指派")
        if (local) Muted("同步以上内容后双方可查看、编辑和完成。提醒仅留在本机。")
        else if (row.requestedBy.isNotEmpty() && row.requestedBy != uid) TodoInbox(s.copy(rows = listOf(row)), send)
        else if (row.requestedBy.isEmpty() && row.assignee.isNotEmpty() && row.assignee != uid) Muted("伴侣负责")
        if (deleting && row.owner == uid) {
            FluentButton(if (local) "确认删除" else "确认从双方清单删除", ButtonStyle.Danger,
                Modifier.testTag("todo.delete"), enabled = enabled) { change(TodoAction.Delete) }
        } else {
            val completion = when {
                task.done -> "重新打开"
                task.repeat == Rhythm.Once -> "完成"
                else -> "完成这次并进入下期"
            }
            FluentButton(completion, ButtonStyle.Primary, Modifier.testTag("todo.done"), enabled = enabled) { save(task.complete()) }
        }
    }
}

/** 冲突只能在重新授权的当前版本上由本人重新提交。旧行号不参与勾选。 */
@Composable
internal fun ReviewTaskChange(row: LifeEdit, change: TaskEdit, latest: TodoItem, state: TodoState,
    send: (LifeAction) -> Unit): Unit {
    var editing by remember(row.token, latest) { mutableStateOf(false) }
    if (!editing) {
        FluentButton("对照最新版本重新编辑", ButtonStyle.Ghost, Modifier.testTag("edit.review.${row.token}")) { editing = true }
        return
    }
    fun submit(next: Todo, minutes: Int, changes: TodoFormChanges? = null) {
        val body = taskEdit(latest, next, changes?.title, changes?.steps)
        send(LifeAction.Tasks(TodoIntent.Queue(LifeEdit(body, minutes), row.token)))
    }
    val task = latest.task
    Row(verticalAlignment = Alignment.CenterVertically) {
        FluentIconButton(Icons.AutoMirrored.Rounded.ArrowBack, "返回待处理",
        if (change.complete || change.check != null) "edit.back.${row.token}" else "todo.back",
        enabled = !state.busy) { editing = false }
    Heading("对照最新版本")
}
    if (change.complete || change.check != null) {
        if (change.complete) {
            val next = task.complete()
            TodoSummary(next)
            FluentButton("确认同步以上状态给双方", ButtonStyle.Primary, Modifier.testTag("edit.complete.${row.token}"), enabled = !state.busy) { submit(next, row.minutes) }
        } else {
            Muted("请重新选择要更改的子任务，点击后同步给双方")
            task.steps.forEachIndexed { index, child ->
                val label = if (child.done) "取消完成" else "标为完成"
                FluentListRow("$label · ${child.title}", tag = "edit.step.${row.token}.$index", enabled = !state.busy) {
                    submit(task.copy(steps = task.steps.mapIndexed { i, step ->
                        if (i == index) step.copy(done = !step.done) else step
                    }), row.minutes)
                }
            }
        }
        return
    }
    var form by remember(row.token, latest) {
        mutableStateOf(TodoEditor(latest.id, latest.revision, change.title, change.steps,
            change.date?.isNotEmpty(), change.date, change.time, change.zone, change.repeat, row.minutes.toString()))
    }
    TodoForm(latest, form, state, { form = it }, { intent ->
        if (intent is TodoIntent.Save && intent.task != task) submit(intent.task, intent.minutes, intent.changes)
    }, requireChange = true)
}

/** 默认只需标题。逐行编辑保留仍存在的子任务完成状态。 */
@Composable
private fun TodoForm(row: TodoItem?, edit: TodoEditor, s: TodoState, change: (TodoEditor) -> Unit,
    send: (TodoIntent) -> Unit, requireChange: Boolean = false, onReady: (LifeEdit?) -> Unit = {}): Unit {
    val original = row?.task ?: Todo("")
    val title = edit.title?.applyTo(original.title) ?: original.title
    val lines = remember(original.steps) { original.lines() }
    val steps = edit.steps?.applyTo(lines) ?: lines
    val reviewTitle = edit.title?.needsReview(original.title) == true
    val reviewSteps = edit.steps?.needsReview(lines) == true
    val due = edit.due ?: original.date.isNotEmpty()
    val date = edit.date ?: original.date.ifEmpty { LocalDate.now().toString() }
    val time = edit.time ?: original.time.ifEmpty { "18:00" }
    val zone = edit.zone ?: original.zone.ifEmpty { ZoneId.systemDefault().id }
    val repeat = edit.repeat ?: original.repeat
    val minutes = edit.minutes ?: (s.minutes[row?.id] ?: 0).toString()
    val context = LocalContext.current
    var allowed by remember { mutableStateOf(context.getSystemService(NotificationManager::class.java).areNotificationsEnabled()) }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { allowed = it }
    if (reviewTitle || reviewSteps) {
        Muted("原内容已更新。请重新编辑下列冲突项，或使用最新内容。")
        if (reviewTitle) Muted("本人输入的标题文字 · ${edit.title.additions()}")
        if (reviewSteps) Muted("本人输入的子任务文字 · ${edit.steps.additions()}")
        FluentButton("冲突项使用最新内容", ButtonStyle.Ghost, Modifier.testTag("todo.review.latest")) {
            change(edit.copy(title = edit.title.takeUnless { reviewTitle }, steps = edit.steps.takeUnless { reviewSteps }))
        }
    }
    EditField("待办标题", "todo.title", original.title, title, edit.title, 1) { change(edit.copy(title = it)) }
    EditField("子任务 · 每行一项", "todo.steps", lines, steps, edit.steps, 5) { change(edit.copy(steps = it)) }
    FluentChip(if (due) "移除截止和提醒" else "设置截止、重复和提醒", selected = due, tag = "todo.due", onClick = { change(edit.copy(due = !due)) })
    if (due) {
        FluentInput("日期 · 年-月-日", date, Modifier.testTag("todo.date")) { change(edit.copy(date = it)) }
        FluentInput("截止 · 时:分", time, Modifier.testTag("todo.time")) { change(edit.copy(time = it)) }
        FluentInput("时区", zone, Modifier.testTag("todo.zone")) { change(edit.copy(zone = it)) }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            Rhythm.entries.filterNot { it == Rhythm.Rotation }.forEach { rule ->
                FluentChip(rule.label, selected = repeat == rule, enabled = repeat != rule, tag = "todo.$rule", onClick = { change(edit.copy(repeat = rule)) })
            }
        }
        FluentInput("本机提前分钟 · 0 关闭，最多 7 天", minutes, Modifier.testTag("todo.minutes")) { change(edit.copy(minutes = it)) }
        if (minutes != "0" && !allowed) {
            Muted("通知已关闭，仍可在生活页查看截止时间。")
            if (Build.VERSION.SDK_INT >= 33) FluentButton("允许通知", ButtonStyle.Ghost, Modifier.testTag("todo.permission")) {
                permission.launch(Manifest.permission.POST_NOTIFICATIONS)
            }
            FluentButton("关闭提醒", ButtonStyle.Ghost, Modifier.testTag("todo.mute")) { change(edit.copy(minutes = "0")) }
        }
    }
    val subtasks = remember(original.steps, steps) { original.editedSteps(steps) }
    val base = Todo(title.trim(), subtasks, done = original.done)
    val task = if (!due) base else base.copy(date = date, time = time, zone = zone, repeat = repeat,
        anchor = if (date == original.date && repeat == original.repeat) original.anchor else 0)
    val alarm = if (!due) 0 else minutes.toIntOrNull()
    val valid = remember(task, alarm) { task.valid() && alarm in 0..10080 }
    if (!valid) Muted("标题和每项子任务限 80 字，最多 50 项。请核对日期、时间、时区及提醒。")
    if (s.problem.isNotEmpty()) Muted(s.problem)
    val shared = row != null && row.revision > 0
    val submission = remember(row, task, alarm, edit) {
        if (row != null && row.ordinary() && row.task != task && valid && !reviewTitle && !reviewSteps)
            LifeEdit(taskEdit(row, task, edit.title, edit.steps), requireNotNull(alarm)) else null
    }
    SideEffect { onReady(submission) }
    FluentButton(if (shared) "保存修改 · 双方可见" else "保存 · 仅本机", ButtonStyle.Primary, Modifier.testTag("todo.save"),
        enabled = valid && !reviewTitle && !reviewSteps && !s.busy && (!shared || s.online) && (!requireChange || task != original)) {
        val changes = if (shared) TodoFormChanges(edit.title, edit.steps) else null
        send(TodoIntent.Save(row, task, requireNotNull(alarm), changes))
    }
}

/** 只记选区，实际文本每次从授权内容和本人的输入记录构造。 */
@Composable
private fun EditField(label: String, tag: String, original: String, text: String, edit: TextEdit?, lines: Int,
    change: (TextEdit?) -> Unit): Unit {
    var selection by remember { mutableStateOf(TextRange(text.length)) }
    var composition by remember { mutableStateOf<TextRange?>(null) }
    val value = TextFieldValue(text, selection, composition)
    FluentInput(label, value, Modifier.testTag(tag), lines = lines) { next ->
        if (next.text != text) {
            val range = value.selection.min..value.selection.max
            change(original.changesTo(next.text, edit, range, next.selection.end))
        }
        selection = next.selection
        composition = next.composition
    }
}

/** 清单独立预览。 */
@Composable @Preview
private fun PreviewTodoPanel(): Unit {
    FluentGlassTheme { Column { TodoPanel(TodoState(ready = true), {}, {}) {} } }
}
