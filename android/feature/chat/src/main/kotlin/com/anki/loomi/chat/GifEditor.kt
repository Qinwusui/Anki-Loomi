package com.anki.loomi.chat

import android.content.ActivityNotFoundException
import android.net.Uri
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.*
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.anki.loomi.designsystem.*
import java.io.IOException
import kotlin.math.roundToInt
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.delay
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.koin.compose.koinInject

/** 分组沿用收藏的标签与范围；不向测试索引写入用户标签。 */
@Composable
internal fun GifGroups(view: StarView, shared: Boolean, group: String?, select: (String?) -> Unit): Unit {
    val groups = remember(view.items, shared) {
        view.items.gifFolder(shared, null).flatMap { it.groups() }.distinct()
    }
    LazyRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
        item {
            FluentChip("全部 GIF", group == null, onClick = { select(null) }, tag = "gif.all")
        }
        itemsIndexed(groups) { index, name ->
            FluentChip(name.ifBlank { "未分组" }, group == name, onClick = { select(name) }, tag = "gif.group.$index")
        }
    }
}

/** 每个 GIF 面板单独注册系统文档选择器。退出编辑器、换号或进程中断均不恢复原件。 */
@Composable
internal fun GifPanel(ticket: GifTicket, view: StarView, visible: Boolean, urgent: Boolean, send: (Intent) -> Unit): Unit {
    var pending by remember { mutableStateOf<GifTicket?>(null) }
    var selection by remember { mutableStateOf<List<Uri>>(emptyList()) }
    var notice by remember { mutableStateOf("") }
    val picker = rememberLauncherForActivityResult(ActivityResultContracts.OpenMultipleDocuments()) { uris ->
        val requested = pending
        pending = null
        if (requested !== ticket || requested !== view.gif || !view.open || view.busy || view.target != null) {
            return@rememberLauncherForActivityResult
        }
        if (uris.size <= 9) selection = uris else notice = "每次最多选 9 张照片或一段视频"
    }
    // 选择器回传可能早于恢复；暂停期间不展示内容、不读取素材，也不持有上次编码结果。
    if (!visible) return
    fun pick(): Unit {
        if (pending != null) return
        pending = ticket
        notice = ""
        try {
            picker.launch(arrayOf("image/*", "video/*"))
        } catch (_: ActivityNotFoundException) {
            pending = null
            notice = "没有可用的系统选择器，可从聊天发送现有 GIF"
        } catch (_: SecurityException) {
            pending = null
            notice = "无法访问文件，请检查系统设置"
        }
    }
    StarSheet(view, send) {
        FluentListRow("选照片或短视频制作 GIF", tag = "gif.pick", showChevron = true,
            enabled = !view.busy && pending == null) { pick() }
        Muted("单张制作静图，2–9 张轮播，视频可截取最多 4 秒。仅本机制作，每个文件最多 64 MiB。")
        if (notice.isNotEmpty()) Text(notice)
    }
    if (selection.isNotEmpty() && view.target == null) {
        val io = koinInject<CoroutineDispatcher>()
        GifEditor(selection, io, view.busy, view.error, urgent, { selection = emptyList() },
            { selection = emptyList(); pick() }) { send(Intent.SendGif(ticket, it)) }
    }
}

/** 编辑过程没有磁盘草稿。参数变化立即使旧预览和发送动作失效。 */
@Composable
private fun GifEditor(
    uris: List<Uri>, io: CoroutineDispatcher, busy: Boolean, error: String, urgent: Boolean,
    cancel: () -> Unit, reselect: () -> Unit, confirm: (ByteArray) -> Unit,
): Unit {
    val context = LocalContext.current
    var edit by remember { mutableStateOf(GifEdit()) }
    var attempt by remember { mutableIntStateOf(0) }
    var duration by remember { mutableIntStateOf(0) }
    var preview by remember(edit, attempt) { mutableStateOf<GifPreview?>(null) }
    var failure by remember(edit, attempt) { mutableStateOf("") }
    val decoder = remember { Mutex() }
    LaunchedEffect(edit, attempt) {
        val snapshot = edit
        delay(220)
        try {
            val result = withContext(io) {
                decoder.withLock { renderGif(context, uris, snapshot) }
            }
            duration = result.durationMs
            preview = result
        } catch (cancelled: CancellationException) {
            throw cancelled
        } catch (_: SecurityException) {
            failure = "读取授权已失效，请重新选择"
        } catch (_: IllegalArgumentException) {
            failure = "请选择本机照片或单段短视频，检查尺寸、格式与大小。旧设备请使用 1080p 以内视频。"
        } catch (_: IOException) {
            failure = "无法读取素材，请重试或重新选择"
        } catch (_: RuntimeException) {
            failure = "系统无法解码此素材，请换用其他照片或视频"
        }
    }
    FluentSheet("预览 GIF", { if (!busy) cancel() }, Modifier.testTag("gif.editor"), sheetGesturesEnabled = !busy,
        headerActions = {
            FluentMoreMenu(tag = "gif.editor.menu", items = listOf(
                FluentMenuItem("重新选择素材", "gif.reselect", enabled = !busy, onClick = reselect),
            ))
        },
    ) {
        val palette = LocalFluentPalette.current
        Column(Modifier.fillMaxWidth().then(if (busy) Modifier.verticalScroll(rememberScrollState()) else Modifier),
            verticalArrangement = Arrangement.spacedBy(10.dp)) {
            val ready = preview
            if (ready != null) {
                LoomiImage(ready.bytes, "GIF 裁剪预览", Modifier.fillMaxWidth().height(180.dp).testTag("gif.preview"))
                Text("${edit.edge} × ${edit.edge} · ${ready.frames} 帧 · ${attachmentSize(ready.bytes.size.toLong())}（${ready.bytes.size} 字节）",
                    Modifier.testTag("gif.size"), color = palette.textPrimary)
            } else if (failure.isEmpty()) {
                Box(Modifier.fillMaxWidth().height(180.dp), contentAlignment = Alignment.Center) { Muted("正在本机制作…") }
            } else {
                Text(failure, color = palette.textPrimary)
                FluentListRow("重试", tag = "gif.retry") { attempt++ }
            }
            if (!busy) GifControls(edit, duration, uris.size) { edit = it }
            Muted("只发送上方 GIF 给对方，不含原片、声音或输入框草稿。" + if (urgent) "同时发送加急提醒。" else "")
            if (error.isNotEmpty()) Text(error, color = palette.textPrimary)
            FluentButton(if (busy) "保存中…" else "确认发送 GIF", ButtonStyle.Primary,
                Modifier.fillMaxWidth().testTag("gif.send"), enabled = ready != null && !busy) {
                if (ready != null && ready === preview) confirm(ready.bytes)
            }

        }
    }
}

/** 视频按毫秒选起点和片长，照片按帧间隔轮播。尺寸改变后自动刷新实际字节数。 */
@Composable
private fun GifControls(edit: GifEdit, duration: Int, photos: Int, change: (GifEdit) -> Unit): Unit {
    Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
        for (edge in listOf(160, 240, 320)) {
            FluentChip("${edge}px", edge == edit.edge, onClick = { change(edit.copy(edge = edge)) }, tag = "gif.edge.$edge")
        }
    }
    if (duration > 0) {
        val minLength = minOf(250, duration)
        val length = minOf(edit.lengthMs, duration - edit.startMs)
        Muted("视频 ${duration}ms · 已选 ${edit.startMs}–${edit.startMs + length}ms")
        if (duration > minLength) {
            GifSlider("起点", "start", edit.startMs.toFloat(), 0f..(duration - minLength).toFloat()) {
                change(edit.copy(startMs = it.roundToInt()))
            }
        }
        val maxLength = minOf(4000, duration - edit.startMs)
        if (maxLength > minLength) {
            GifSlider("片长", "length", length.toFloat(), minLength.toFloat()..maxLength.toFloat()) {
                change(edit.copy(lengthMs = it.roundToInt()))
            }
        }
    } else if (photos > 1) {
        GifSlider("每帧 ${edit.interval * 10}ms", "interval", edit.interval.toFloat(), 10f..100f) {
            change(edit.copy(interval = it.roundToInt()))
        }
    }
    var expanded by remember { mutableStateOf(false) }
    FluentListRow(if (expanded) "收起裁剪" else "调整方形裁剪", tag = "gif.crop", showChevron = !expanded) { expanded = !expanded }
    if (expanded) {
        GifSlider("缩放", "zoom", edit.zoom, 1f..3f) { change(edit.copy(zoom = it)) }
        GifSlider("水平位置", "x", edit.x, 0f..1f) { change(edit.copy(x = it)) }
        GifSlider("垂直位置", "y", edit.y, 0f..1f) { change(edit.copy(y = it)) }
    }
}

/** 补全项目滑块的读屏调节动作。 */
@Composable
private fun GifSlider(label: String, tag: String, value: Float, range: ClosedFloatingPointRange<Float>,
    change: (Float) -> Unit): Unit {
    Muted(label)
    FluentSlider(value, range, Modifier.heightIn(min = 48.dp).testTag("gif.$tag").semantics {
        contentDescription = label
        progressBarRangeInfo = ProgressBarRangeInfo(value, range)
        setProgress { change(it.coerceIn(range)); true }
    }, change)
}

@Preview @Composable
private fun GifControlsPreview(): Unit {
    FluentGlassTheme { Column { GifControls(GifEdit(), 7500, 1) {} } }
}
