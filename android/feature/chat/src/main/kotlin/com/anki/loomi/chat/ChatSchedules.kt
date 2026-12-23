package com.anki.loomi.chat

import android.Manifest
import android.content.pm.PackageManager
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.anki.loomi.designsystem.*
import com.anki.loomi.model.ScheduledChat
import com.anki.loomi.model.now
import com.anki.loomi.sync.ScheduleAction
import com.anki.loomi.sync.ScheduleView
import java.io.File
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.launch
import java.time.Instant
import java.time.LocalDateTime
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException
import java.time.format.ResolverStyle

/** 使用本地时间预览，落盘前转为绝对时刻，拒绝夏令时跳过的时段。 */
private val scheduleFormat = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm").withResolverStyle(ResolverStyle.STRICT)

internal fun parseSchedule(value: String, zone: ZoneId, at: Long): Long? = try {
    val local = LocalDateTime.parse(value.trim(), scheduleFormat)
    val offset = zone.rules.getValidOffsets(local).singleOrNull()
    offset?.let { local.toEpochSecond(it) }?.takeIf { it > at }
} catch (_: DateTimeParseException) {
    null
}

private fun scheduleTime(value: Long): String = Instant.ofEpochSecond(value).atZone(ZoneId.systemDefault()).format(scheduleFormat)

/** 对私密计划使用独立输入，关闭后释放尚未提交的录音，不复制或改写聊天草稿。 */
@Composable
internal fun ChatSchedules(
    view: ScheduleView,
    busy: Boolean,
    saved: Int,
    submit: (ScheduleAction) -> Unit,
    previewFile: Pair<String, File>?,
    show: (ScheduledChat?) -> Unit,
    close: () -> Unit,
): Unit {
    val context = LocalContext.current
    var editing by remember(saved) { mutableStateOf<ScheduledChat?>(null) }
    var text by remember(saved) { mutableStateOf("") }
    var time by remember(saved) { mutableStateOf(scheduleTime(now() + 600)) }
    var pick by remember(saved) { mutableStateOf<Uri?>(null) }
    var voice by remember(saved) { mutableStateOf<File?>(null) }
    var recording by remember(saved) { mutableStateOf<VoiceRecorderSession?>(null) }
    var error by remember(saved) { mutableStateOf("") }
    var preview by remember(saved) { mutableStateOf<ScheduledChat?>(null) }
    // 切到后台立即停止录音，不把中断的片段当作已确认附件。
    LifecycleResumeEffect(Unit) {
        onPauseOrDispose {
            preview = null
            recording?.finish(false)
            recording = null
        }
    }
    DisposableEffect(voice) {
        val file = voice
        onDispose { file?.delete() }
    }
    val sleeping = LocalSleepVoice.current
    fun start(): Unit {
        if (sleeping) return
        try {
            recording = startVoiceSession(context)
            error = ""
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            error = "录音不可用，可以选择文件或输入文字"
        }
    }
    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestPermission()) { granted ->
        if (granted) start() else error = "未允许录音，可以选择文件或输入文字"
    }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) pick = uri
    }
    val activePreview = preview?.takeIf { it in view.rows && it.revision == 0L && view.supported && !it.attempted }
    FluentSheet(if (editing == null) "定时发送" else "改期", close, Modifier.testTag("scheduled.sheet"),
        onBack = when {
            busy -> null
            editing != null -> { { editing = null } }
            activePreview != null -> { { preview = null } }
            else -> null
        },
        headerActions = {
            FluentMoreMenu(tag = "scheduled.menu", items = listOf(
                FluentMenuItem("刷新计划", "scheduled.refresh", enabled = !busy) { submit(ScheduleAction.Refresh) },
            ))
        },
    ) {
        Text(if (view.supported) "保存后上传至服务端，仅自己可见，到时发给对方。"
            else "仅本机排队，需保持登录。断网或省电模式可能延迟。")
        if (!view.supported) Text("本机计划中的语音会作为可播放的 M4A 音频文件发送。")
        Text("晚到超过 30 分钟会暂停，确认改期后再发。解除配对将取消计划。")
        if (view.warning.isNotEmpty()) Text(view.warning)
        val target = editing
        if (target != null) {
            Text("改期 · ${target.body}", maxLines = 3)
            if (target.delegating) Text("将先联网核对原计划，仅在未接管且未送达时按新时间移交服务端。")
        } else if (pick != null || voice != null) {
            Text(if (voice != null) "已录制语音" else "已选择图片或文件 · ${pick?.lastPathSegment?.substringAfterLast('/')}")
            FluentListRow("移除附件", tag = "scheduled.remove", enabled = !busy, destructive = true) {
                voice = null
                pick = null
            }
        } else {
            if (recording == null) FluentInput("要发送的文字", text, Modifier.testTag("scheduled.text"), lines = 3) { if (!busy) text = it }
            if (text.isBlank()) {
                if (recording == null) FluentListRow("图片或文件", tag = "scheduled.pick", enabled = !busy) { picker.launch(arrayOf("*/*")) }
                if (!sleeping || recording != null) FluentListRow(if (recording == null) "录制语音" else "完成录音",
                    tag = "scheduled.record", enabled = !busy) {
                    val active = recording
                    when {
                        active != null -> {
                            recording = null
                            voice = active.finish(true)
                            if (voice == null) error = "录音太短，请重录"
                        }
                        context.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED -> start()
                        else -> permission.launch(Manifest.permission.RECORD_AUDIO)
                    }
                }
            }
        }
        FluentInput("当地时间 · 年-月-日 时:分", time, Modifier.testTag("scheduled.time")) { if (!busy) time = it }
        if (error.isNotBlank()) Text(error)
        FluentButton(if (target == null) "保存计划" else "确认改期", ButtonStyle.Primary,
            Modifier.fillMaxWidth().testTag("scheduled.save"),
            enabled = !busy && recording == null && (target != null || text.isNotBlank() || pick != null || voice != null)) {
            val due = parseSchedule(time, ZoneId.systemDefault(), now())
            if (due == null) error = "请输入有效的未来时间，例如 ${scheduleTime(now() + 600)}"
            else if (target != null) submit(ScheduleAction.Move(target, due))
            else submit(ScheduleAction.Create(due, text, voice?.let(Uri::fromFile) ?: pick, voice != null, view.supported))
        }
        if (busy) Muted("处理中…")
        for (row in view.rows) key(row.id) {
            val scope = when {
                row.awaitingReceipt -> "发送结果未知 · 本机已停发，请联网刷新核对"
                row.delegating -> "移交待核对 · 本机已停发"
                row.revision > 0 -> "已同步 · 服务端"
                row.attempted -> "仅本机 · 待核对发送结果"
                else -> "仅本机 · 可能延迟"
            }
            val late = if (now() - row.due > 1800) " · 已暂停，待确认" else ""
            val originalCannotClose = row.awaitingReceipt && row.kind == "text" && !view.supported
            val canPreview = row.revision == 0L && view.supported && !row.attempted
            val actions = if (originalCannotClose) emptyList() else listOf(
                FluentMenuItem(if (late.isEmpty()) "改期" else "确认新时间", "scheduled.move.${row.id}",
                    enabled = !busy && recording == null) {
                    editing = row
                    preview = null
                    time = scheduleTime(maxOf(now() + 600, row.due))
                },
                FluentMenuItem(if (row.awaitingReceipt) "核实并取消" else "取消发送", "scheduled.cancel.${row.id}",
                    destructive = true, enabled = !busy) { submit(ScheduleAction.Cancel(row)) },
            )
            Box(Modifier.testTag("scheduled.item.${row.id}")) {
                FluentListRow(scheduleTime(row.due),
                    subtitle = scope + late, tag = if (canPreview) "scheduled.preview.${row.id}" else "scheduled.row.${row.id}",
                    trailing = if (actions.isEmpty()) null else {
                        { FluentMoreMenu(tag = "scheduled.menu.${row.id}", items = actions) }
                    },
                    showChevron = canPreview && activePreview != row, enabled = !busy,
                    onClick = if (canPreview && activePreview != row) { { preview = row } } else null,
                )
            }
            Text(row.body, maxLines = if (activePreview == row) Int.MAX_VALUE else 5)
            if (row.kind == "voice" && row.revision == 0L && !row.delegating) Text("仅本机发送时为 M4A 音频文件")
            if (canPreview && activePreview != row) Muted(if (row.delegating) "点按核对移交内容" else "点按预览移交")
            if (canPreview && activePreview == row) {
                val needsFile = row.kind in setOf("voice", "image")
                val file = previewFile?.takeIf { it.first == row.id }?.second
                if (needsFile) DisposableEffect(row) {
                    show(row)
                    onDispose { show(null) }
                }
                row.prepared?.let { meta ->
                    Text("${meta.mime} · ${meta.sizeBytes} 字节", Modifier.testTag("scheduled.info.${row.id}"))
                }
                if (needsFile && file == null) Text("正在准备预览，失败可关闭后重试")
                if (file != null && row.kind == "image") LoomiImage(file, "待移交的图片",
                    Modifier.fillMaxWidth().heightIn(max = 240.dp).testTag("scheduled.image.${row.id}"))
                if (file != null && row.kind == "voice") {
                    val palette = LocalFluentPalette.current
                    Box(Modifier.testTag("scheduled.voice.${row.id}")) {
                        VoiceWaveformPlayer(file, palette.textPrimary, palette.primary)
                    }
                }
                if (row.due > now()) {
                    Text("将此条内容及发送时间上传至服务端。确认后本机即停发，其他计划不变。")
                    FluentButton("确认移交", ButtonStyle.Primary, Modifier.testTag("scheduled.confirm.${row.id}"),
                        enabled = !busy && (!needsFile || file != null)) { submit(ScheduleAction.Delegate(row)) }
                } else Text("原定时间已过，请先确认新时间。")
            }
            if (originalCannotClose) {
                var choosing by remember(row) { mutableStateOf(false) }
                FluentListRow(if (choosing) "继续等待回执" else "处理未决文字",
                    tag = "scheduled.resolve.${row.id}", enabled = !busy) { choosing = !choosing }
                if (choosing) {
                    Text("原请求仍可能到达。立即重试会使用同一消息编号防止重复。仅删除本机记录不会撤回消息，也不能阻止原请求送达。")
                    FluentListRow("确认立即重试", tag = "scheduled.retry.${row.id}", enabled = !busy,
                        trailing = {
                            FluentMoreMenu(tag = "scheduled.resolve.menu.${row.id}", items = listOf(
                                FluentMenuItem("仅删除本机记录", "scheduled.discard.${row.id}", destructive = true,
                                    enabled = !busy) { submit(ScheduleAction.DiscardText(row)) },
                            ))
                        },
                    ) { submit(ScheduleAction.RetryText(row)) }
                }
            } else if (row.awaitingReceipt) {
                Text("将先核对服务端。只有确认尚未送达并阻止原请求后，才能改期或取消。")
            }
        }
        Spacer(Modifier.height(8.dp))
    }
}

/** 预览只含示例，不读取登录或持久化数据。 */
@Preview
@Composable
private fun ChatSchedulesPreview(): Unit {
    ChatSchedules(ScheduleView(listOf(ScheduledChat("demo", now() + 300, "text", "晚安"))), false, 0, {}, null, {}, {})
}

/** 睡眠陪伴只开放独立文字留言。使用 C01 同一排程入口，不触碰聊天草稿或语音录制。 */
@Composable
fun WakeMessage(submit: suspend (ScheduleAction) -> ScheduleView, close: () -> Unit): Unit {
    val scope = rememberCoroutineScope()
    var text by remember { mutableStateOf("") }
    var time by remember {
        val now = LocalDateTime.now()
        val morning = now.toLocalDate().atTime(7, 0)
        mutableStateOf(scheduleFormat.format(if (morning.isAfter(now)) morning else morning.plusDays(1)))
    }
    var remote by remember { mutableStateOf<Boolean?>(null) }
    var saving by remember { mutableStateOf(false) }
    var saved by remember { mutableStateOf(false) }
    var hint by remember { mutableStateOf("") }

    LaunchedEffect(Unit) {
        remote = try {
            submit(ScheduleAction.Refresh).supported
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            false
        }
    }
    val dismiss = { if (!saving) close() }
    FluentSheet("起床留言", dismiss, Modifier.testTag("wake.sheet")) {
        if (!saved) {
            Text(when (remote) {
                true -> "确认后将内容和时间交给服务端，到时发到双方聊天。"
                false -> "仅本机排队，需保持登录。断网或省电模式可能延迟。"
                null -> "正在核对定时发送服务…"
            })
            Text("晚到超过 30 分钟会暂停。挂断不会取消留言，可在聊天的「定时发送」里管理。")
            FluentInput("留言内容", text, Modifier.testTag("wake.text"), lines = 3) { if (!saving) text = it }
            FluentInput("当地时间 · 年-月-日 时:分", time, Modifier.testTag("wake.time")) { if (!saving) time = it }
            FluentButton("确认定时发送", ButtonStyle.Primary, Modifier.fillMaxWidth().testTag("wake.submit"),
                enabled = remote != null && !saving && text.isNotBlank()) {
                val due = parseSchedule(time, ZoneId.systemDefault(), now())
                if (due == null) {
                    hint = "请输入有效的未来时间，例如 ${scheduleTime(now() + 600)}"
                } else if (!saving) {
                    saving = true
                    scope.launch {
                        try {
                            val result = submit(ScheduleAction.Create(due, text, null, false, remote == true))
                            saved = true
                            hint = result.warning.ifBlank { "已保存计划，请在聊天的「定时发送」里查看同步状态或取消。" }
                        } catch (cancel: CancellationException) {
                            throw cancel
                        } catch (_: Exception) {
                            hint = "保存未确认，请先在「定时发送」核对，再重试。"
                        } finally {
                            saving = false
                        }
                    }
                }
            }
        }
        if (hint.isNotBlank()) Text(hint, Modifier.testTag("wake.hint"))
    }
}

@Preview @Composable
private fun WakePreview(): Unit {
    FluentGlassTheme { WakeMessage({ ScheduleView() }) {} }
}
