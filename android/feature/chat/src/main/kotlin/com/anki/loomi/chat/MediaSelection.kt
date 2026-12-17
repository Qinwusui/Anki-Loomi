package com.anki.loomi.chat

import android.graphics.Bitmap
import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.InsertDriveFile
import androidx.compose.material.icons.rounded.CheckBox
import androidx.compose.material.icons.rounded.CheckBoxOutlineBlank
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.listSaver
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.anki.loomi.designsystem.*
import com.anki.loomi.model.MediaPick
import com.anki.loomi.sync.inspectMedia
import com.anki.loomi.sync.loadPickerThumbnail
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import org.koin.compose.koinInject
import java.util.Locale

/** 一次系统选择，仅相机结果可指定类型。旋转后只恢复来源，文件元数据重新读取。 */
@Immutable
internal data class MediaSelection(
    val uris: List<Uri> = emptyList(),
    val inline: Boolean = false,
    val forcedKind: String? = null,
)

/** 不把位图、预览内容或大文件存入 Activity 状态。 */
internal val SelectionSaver = listSaver<MediaSelection, String>(
    save = { listOf(it.inline.toString(), it.forcedKind.orEmpty()) + it.uris.map(Uri::toString) },
    restore = { fields ->
        MediaSelection(fields.drop(2).map(Uri::parse), fields[0].toBoolean(), fields[1].ifEmpty { null })
    },
)

/** 以二进制单位显示所选文件大小，云文件可能在真正读取前无法获知大小。 */
internal fun attachmentSize(bytes: Long): String = when {
    bytes < 0 -> "大小未知"
    bytes < 1024 -> "$bytes B"
    bytes < 1024 * 1024 -> String.format(Locale.ROOT, "%.1f KiB", bytes / 1024.0)
    else -> String.format(Locale.ROOT, "%.1f MiB", bytes / 1048576.0)
}

/** 只在对话框生命周期内读取元数据。未确认时不上传，也不改写输入框。 */
@Composable
internal fun MediaSelectionDialog(
    selection: MediaSelection,
    urgent: Boolean,
    preparingImages: Boolean,
    onConfirm: (List<MediaPick>) -> Unit,
    onDismiss: () -> Unit,
): Unit {
    val io = koinInject<CoroutineDispatcher>()
    val context = LocalContext.current
    val picks by produceState<List<MediaPick>>(emptyList(), selection, context) {
        value = withContext(io) {
            selection.uris.map { uri ->
                ensureActive()
                inspectMedia(context, uri, selection.forcedKind)
            }
        }
    }
    Dialog(onDismiss, DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false)) {
        val p = LocalFluentPalette.current
        Box(
            Modifier.fillMaxSize().background(p.micaStart).safeDrawingPadding().padding(16.dp)
                .testTag("media.preview"),
            contentAlignment = Alignment.Center,
        ) {
            if (picks.isEmpty()) {
                Column(horizontalAlignment = Alignment.CenterHorizontally, verticalArrangement = Arrangement.spacedBy(16.dp)) {
                    CircularProgressIndicator(color = p.primary)
                    FluentButton("取消", ButtonStyle.Ghost, Modifier.testTag("media.dismiss"), onClick = onDismiss)
                }
            } else {
                SelectionContent(picks, selection.inline, urgent, preparingImages, io, onConfirm, onDismiss)
            }
        }
    }
}

/** 允许逐项预览和移除，原图选项仅作用于当批图片，且每批默认关闭。 */
@Composable
private fun SelectionContent(
    picks: List<MediaPick>,
    inline: Boolean,
    urgent: Boolean,
    preparingImages: Boolean,
    io: CoroutineDispatcher,
    onConfirm: (List<MediaPick>) -> Unit,
    onDismiss: () -> Unit,
): Unit {
    var removed by rememberSaveable { mutableStateOf(intArrayOf()) }
    var index by rememberSaveable { mutableIntStateOf(0) }
    var original by rememberSaveable { mutableStateOf(false) }
    val activeIndices = remember(picks, removed) { picks.indices.filterNot { it in removed } }
    val remaining = remember(picks, activeIndices) { activeIndices.map(picks::get) }
    val current = remaining[index]
    val hasImages = remaining.any { it.kind == "image" }
    val error = when {
        inline && remaining.any { it.kind != "image" } -> "插图仅支持图片，请移除其他文件"
        remaining.any { it.sizeBytes > 64L * 1024 * 1024 } -> "请移除超过 64 MiB 的附件"
        remaining.any { it.sizeBytes == 0L } -> "请移除空文件"
        else -> null
    }
    val p = LocalFluentPalette.current
    val title = if (inline) "插入图片" else "发送预览"
    Column(
        Modifier.widthIn(max = 640.dp).fillMaxSize(),
        verticalArrangement = Arrangement.spacedBy(12.dp),
    ) {
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Heading("$title  ${index + 1} / ${remaining.size}", Modifier.weight(1f))
            IconPill(Icons.Rounded.Close, "取消选择", "media.dismiss", onClick = onDismiss)
        }
        Column(
            Modifier.weight(1f).fillMaxWidth().verticalScroll(rememberScrollState()),
            verticalArrangement = Arrangement.spacedBy(12.dp, Alignment.CenterVertically),
        ) {
            key(current.uri) { SelectedPreview(current, io) }
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Column(Modifier.weight(1f)) {
                    Text(current.name, color = p.textPrimary, maxLines = 2, overflow = TextOverflow.Ellipsis)
                    Muted(remember(current.sizeBytes) { attachmentSize(current.sizeBytes) })
                }
                GlassPillButtons {
                    FluentButton("移除", ButtonStyle.Danger, Modifier.testTag("media.remove.$index")) {
                        if (remaining.size == 1) {
                            onDismiss()
                        } else {
                            removed += activeIndices[index]
                            index = index.coerceAtMost(remaining.size - 2)
                        }
                    }
                }
            }
            Row(
                Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
                horizontalArrangement = Arrangement.spacedBy(8.dp),
            ) {
                remaining.forEachIndexed { i, pick ->
                    val shape = RoundedCornerShape(12.dp)
                    Box(
                        Modifier.size(66.dp).testTag("media.pick.$i").clip(shape)
                            .background(p.cardSurface)
                            .border(if (index == i) 3.dp else 1.dp, if (index == i) p.primary else p.borderHighlight, shape)
                            .clickable { index = i }.padding(4.dp).clip(shape),
                        contentAlignment = Alignment.Center,
                    ) {
                        val uri = remember(pick.uri) { Uri.parse(pick.uri) }
                        when (pick.kind) {
                            "image" -> LoomiImage(uri, pick.name, Modifier.fillMaxSize(), ContentScale.Crop)
                            "video" -> LoomiVideoThumbnail(uri, Modifier.fillMaxSize()) { index = i }
                            else -> Icon(Icons.AutoMirrored.Rounded.InsertDriveFile, pick.name, tint = p.primary)
                        }
                    }
                }
            }
            if (hasImages) Muted(
                if (original) "原图可能包含拍摄时间、地点等 EXIF 隐私信息。" else "普通图片将压缩，动图保留原文件。"
            )
            if (hasImages) Muted("聊天助手只使用本机提取的场景标签，不会把聊天图片传给云端 AI。")
            if (error != null) Text(error, color = p.danger, fontSize = 13.sp)
        }
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(10.dp)) {
            if (hasImages) {
                Row(
                    Modifier.testTag("media.original").clip(RoundedCornerShape(20.dp))
                        .toggleable(original, role = Role.Checkbox) { original = it }
                        .padding(horizontal = 8.dp, vertical = 12.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp),
                ) {
                    Icon(
                        if (original) Icons.Rounded.CheckBox else Icons.Rounded.CheckBoxOutlineBlank,
                        null, tint = if (original) p.primary else p.textSecondary,
                    )
                    Text("原图", color = p.textPrimary)
                }
            }
            val action = when {
                inline -> "插入"
                urgent -> "紧急发送"
                else -> "发送"
            }
            GlassPillButtons {
                FluentButton(
                    "$action (${remaining.size})", ButtonStyle.Primary,
                    Modifier.weight(1f).testTag("media.confirm"),
                    enabled = error == null && !(inline && preparingImages),
                ) {
                    onConfirm(remaining.map { it.copy(original = original && it.kind == "image") })
                }
            }
        }
    }
}

/** 对当前项展示大图或播放入口；文档仅向系统提供方索取缩略图，不能预览时仍可发送。 */
@Composable
private fun SelectedPreview(pick: MediaPick, io: CoroutineDispatcher): Unit {
    val p = LocalFluentPalette.current
    val uri = remember(pick.uri) { Uri.parse(pick.uri) }
    var expanded by remember { mutableStateOf(false) }
    Box(
        Modifier.fillMaxWidth().height(264.dp).clip(RoundedCornerShape(18.dp)).background(p.cardSurface),
        contentAlignment = Alignment.Center,
    ) {
        when (pick.kind) {
            "image" -> {
                LoomiImage(uri, pick.name, Modifier.fillMaxSize().clickable { expanded = true })
                if (expanded) FullscreenImageDialog(uri) { expanded = false }
            }
            "video" -> {
                LoomiVideoThumbnail(uri, Modifier.fillMaxSize()) { expanded = true }
                if (expanded) FullscreenVideoDialog(uri) { expanded = false }
            }
            else -> {
                val context = LocalContext.current
                val cover by produceState<Bitmap?>(null, context, uri) {
                    value = withContext(io) { loadPickerThumbnail(context, uri) }
                }
                val bitmap = cover
                if (bitmap != null) LoomiImage(bitmap, pick.name, Modifier.fillMaxSize())
                else Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Icon(Icons.AutoMirrored.Rounded.InsertDriveFile, "文件", Modifier.size(56.dp), tint = p.primary)
                    Muted(pick.mime)
                }
            }
        }
    }
}

/** 文档选择预览，不依赖系统选择器或登录状态。 */
@Preview @Composable
private fun SelectionPreview(): Unit {
    FluentGlassTheme {
        SelectionContent(
            listOf(MediaPick("content://preview/report", "旅行计划.pdf", "application/pdf", "file", 35123)),
            false, false, false, Dispatchers.Unconfined, {}, {},
        )
    }
}
