package com.anki.loomi.chat

import android.net.Uri
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.InsertDriveFile
import androidx.compose.material.icons.automirrored.rounded.OpenInNew
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.withFrameNanos
import androidx.compose.runtime.remember
import androidx.compose.runtime.getValue
import androidx.compose.runtime.produceState
import com.anki.loomi.sync.Sync
import com.anki.loomi.sync.pendingGifThumb
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import org.koin.compose.koinInject
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.anki.loomi.designsystem.*
import com.anki.loomi.model.ChatAttachment
import com.anki.loomi.model.MediaPart
import com.anki.loomi.model.MediaPick
import com.anki.loomi.model.MediaTransfer
import com.anki.loomi.model.Outgoing
import com.anki.loomi.model.TransferPhase
import java.io.File
import java.util.Locale

/** 收集可见引用、独立附件与行内图片。旧消息没有预览 ID，模型只查本机缓存。 */
internal fun MutableSet<String>.addVisibleThumbnails(item: BubbleItem): Unit {
    if (item.recalled) return
    item.quoteMediaId?.let { add(it) }
    if (item.transfer != null) return
    // 语音和贴纸无独立缩略图，回到视口时需要重新核对离屏期间可能清理的副本。
    if (item.seq > 0 && (item.msgType == "voice" || item.msgType == "sticker")) item.mediaId?.let(::add)
    if (item.msgType == "image" || item.msgType == "video" || item.msgType == "file") {
        item.attachments.previewId(item.mediaId)?.let { add(it) }
    }
    if ("loomi://media/" in item.contentMd) {
        mdMediaRegex.findAll(item.contentMd).forEach { match ->
            item.attachments.previewId(match.groupValues[1])?.let { add(it) }
        }
    }
}

/** 还原该气泡自己的本地图片占位符。相邻两条图文的 [图片1] 不能相互覆盖。 */
@Composable
internal fun BubbleMarkdown(item: BubbleItem, onAction: (Intent) -> Unit, menu: ((String) -> Unit)?): Unit {
    val tag = "bubble." + item.stableKey
    val parts = item.transfer?.parts.orEmpty()
    if (parts.isEmpty() && "loomi://media/" !in item.contentMd) {
        LoomiMarkdown(item.contentMd, tag)
        return
    }
    val loader = LocalMediaLoader.current
    val text = remember(item.contentMd, parts) {
        parts.fold(item.contentMd) { text, part ->
            val token = part.pick.token
            if (token.isBlank()) text else text.replace(token, "\n![照片](loomi://media/local:$token)\n")
        }
    }
    val thumbnails: (String) -> File? = remember(parts, item.attachments, loader) {
        { id ->
            if (id.startsWith("local:")) {
                val token = id.removePrefix("local:")
                parts.firstOrNull { it.pick.token == token }?.pick?.uri?.let(loader)
            } else {
                val thumb = item.attachments.previewId(id)
                thumb?.let(loader) ?: loader(id)
            }
        }
    }
    val open: ((String) -> Unit)? = if (item.transfer == null) {
        { id -> onAction(Intent.OpenAttachment(id, "image")) }
    } else null
    CompositionLocalProvider(LocalMediaLoader provides thumbnails, LocalInlineMediaOpen provides open,
        LocalInlineMediaLongClick provides menu) {
        LoomiMarkdown(text, tag)
    }
}

/** 独立附件在一个气泡中展示一张卡片；图文只追加一次整条消息的上传进度。 */
@Composable
internal fun BubbleAttachments(item: BubbleItem, ink: Color, onAction: (Intent) -> Unit, menu: ((String) -> Unit)?): Unit {
    val transfer = item.transfer
    if (item.msgType == "image" || item.msgType == "video" || item.msgType == "file") {
        val id = item.mediaId
        val part = transfer?.parts?.singleOrNull()
        val metadata = item.attachments.firstOrNull { it.mediaId == id }
        val loader = LocalMediaLoader.current
        val thumb = part?.pick?.uri?.let(loader)
            ?: metadata?.thumbId?.takeIf { it.isNotBlank() }?.let(loader)
        val local = id?.let(loader)
        if (part != null || !id.isNullOrBlank()) {
            val request = if (transfer == null && !id.isNullOrBlank()) {
                Intent.OpenAttachment(id, item.msgType, metadata?.name.orEmpty(), metadata?.mime.orEmpty())
            } else null
            val progress = id?.let { LocalInlineProgress.current[it] }
            val modifier = if (request == null) Modifier.testTag("media.pending.${transfer?.id}")
                else Modifier.testTag("media.${request.id}").combinedClickable(enabled = progress == null,
                    onLongClick = if (menu == null) null else ({ menu(request.id) })) { onAction(request) }
            if (transfer != null && part?.pick?.uri == "gif:${transfer.id}") {
                PendingGif(transfer, ink, modifier)
            } else if (item.msgType == "file") {
                DocumentCard(
                    metadata?.name ?: part?.pick?.name.orEmpty(),
                    metadata?.sizeBytes ?: part?.prepared?.sizeBytes ?: part?.pick?.sizeBytes ?: -1,
                    thumb, ink, modifier, request != null,
                )
            } else {
                VisualCard(item.msgType, metadata, part, thumb, local, ink, modifier, request, onAction)
            }
            if (progress != null) {
                Text("下载中 $progress%", Modifier.testTag("media.download.$id"), color = ink, fontSize = 12.sp)
                TransferBar(progress, ink)
            }
        }
    }
    if (transfer != null) {
        if (transfer.phase == TransferPhase.Preparing &&
            transfer.parts.all { it.prepared != null || it.uploaded != null || it.pick.mediaId.isNotEmpty() }
        ) {
            LaunchedEffect(transfer.id) {
                // 让本地气泡先布局并绘制，避免极快的网络回执覆盖首帧预览。
                withFrameNanos {}
                withFrameNanos {}
                onAction(Intent.PreviewPresented(transfer.id))
            }
        }
        UploadControls(transfer, ink, onAction)
    }
}

/** 待发 GIF 只读取加密预览，不能把逻辑键当成设备路径或 URI 打开。 */
@Composable
private fun PendingGif(job: MediaTransfer, ink: Color, modifier: Modifier): Unit {
    val sync = koinInject<Sync>()
    val io = koinInject<CoroutineDispatcher>()
    val prepared = job.parts.single().prepared != null
    val thumb by produceState<ByteArray?>(null, job.owner, job.id, prepared) {
        value = if (prepared) withContext(io) { sync.pendingGifThumb(job) } else null
    }
    val image = thumb
    Box(modifier.fillMaxWidth().height(180.dp).clip(RoundedCornerShape(12.dp)), contentAlignment = Alignment.Center) {
        // 两种生成图片共用加密预览，白板保留整张画面的构图。
        val board = job.parts.single().pick.mime == "image/png"
        if (image == null) Text(if (board) "白板" else "GIF", color = ink)
        else LoomiImage(image, if (board) "待发白板预览" else "待发 GIF 预览", Modifier.fillMaxSize(),
            if (board) ContentScale.Fit else ContentScale.Crop)
    }
}

/** 文件根据提供方能力展示封面或通用文件图标，打开时始终使用原文件 ID。 */
@Composable
private fun DocumentCard(
    name: String,
    bytes: Long,
    thumb: File?,
    ink: Color,
    modifier: Modifier,
    canOpen: Boolean,
): Unit {
    Row(
        modifier.fillMaxWidth().padding(vertical = 6.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(
            Modifier.size(56.dp).clip(RoundedCornerShape(10.dp)).background(ink.copy(.12f)),
            contentAlignment = Alignment.Center,
        ) {
            if (thumb != null) LoomiImage(thumb, "文件预览", Modifier.fillMaxSize(), ContentScale.Crop)
            else Icon(Icons.AutoMirrored.Rounded.InsertDriveFile, "文件", tint = ink)
        }
        Column(Modifier.weight(1f)) {
            Text(name, color = ink, maxLines = 2, overflow = TextOverflow.Ellipsis, fontSize = 15.sp)
            Text(remember(bytes) { attachmentSize(bytes) }, color = ink.copy(.8f), fontSize = 12.sp)
        }
        if (canOpen) Icon(Icons.AutoMirrored.Rounded.OpenInNew, "打开文件", Modifier.size(21.dp), tint = ink)
    }
}

/** 新视频使用 JPEG 封面。仅无封面的本地旧视频用视频解码器取帧。 */
@Composable
private fun VisualCard(
    kind: String,
    metadata: ChatAttachment?,
    part: MediaPart?,
    thumb: File?,
    local: File?,
    ink: Color,
    modifier: Modifier,
    request: Intent.OpenAttachment?,
    onAction: (Intent) -> Unit,
): Unit {
    val video = kind == "video"
    val frame = Modifier.fillMaxWidth().height(180.dp).clip(RoundedCornerShape(12.dp))
    if (video && thumb == null && local != null && request != null) {
        LoomiVideoThumbnail(local, frame.testTag("media.${request.id}")) { onAction(request) }
        return
    }
    val fallback = remember(part?.pick?.uri) { part?.pick?.uri?.let(Uri::parse) }
    val source = thumb ?: if (video) null else local ?: fallback
    val p = LocalFluentPalette.current
    Box(modifier.then(frame).background(ink.copy(.09f)), contentAlignment = Alignment.Center) {
        if (source != null) {
            LoomiImage(source, if (video) "视频封面" else "图片", Modifier.fillMaxSize(), ContentScale.Crop)
        } else {
            Text(
                when {
                    part != null -> if (video) "视频" else "图片"
                    video -> "点击播放视频"
                    else -> "点击查看图片"
                },
                color = ink, fontSize = 14.sp,
            )
        }
        if (video && source != null) {
            Box(
                Modifier.size(42.dp).background(p.acrylicSurface.copy(.86f), CircleShape),
                contentAlignment = Alignment.Center,
            ) { Icon(Icons.Rounded.PlayArrow, "播放视频", tint = p.textPrimary) }
        }
        val duration = metadata?.durationMs ?: part?.prepared?.durationMs ?: 0L
        if (video && duration > 0L) {
            val label = remember(duration) { String.format(Locale.ROOT, "%d:%02d", duration / 60000, duration / 1000 % 60) }
            Text(
                label, Modifier.align(Alignment.BottomEnd).padding(6.dp)
                    .background(p.acrylicSurface.copy(.86f), CircleShape).padding(horizontal = 7.dp, vertical = 2.dp),
                color = p.textPrimary, fontSize = 11.sp,
            )
        }
    }
}

/** 提交阶段已交给服务器，避免在确认响应到达前显示无法兑现的取消操作。 */
@Composable
private fun UploadControls(task: MediaTransfer, ink: Color, onAction: (Intent) -> Unit): Unit {
    val label = when (task.phase) {
        TransferPhase.Preparing -> "准备中"
        TransferPhase.Uploading -> "上传中 ${task.progress}%"
        TransferPhase.Sending -> "发送中"
        TransferPhase.Failed -> task.error.ifBlank { "发送失败" }
    }
    Column(Modifier.fillMaxWidth().testTag("media.upload.${task.id}"), verticalArrangement = Arrangement.spacedBy(6.dp)) {
        Text(label, color = ink, fontSize = 13.sp)
        if (task.phase == TransferPhase.Uploading) TransferBar(task.progress, ink)
        if (task.phase != TransferPhase.Sending) {
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                GlassPillButtons {
                    FluentButton("取消", ButtonStyle.Ghost, Modifier.testTag("media.cancel.${task.id}")) {
                        onAction(Intent.CancelUpload(task.id))
                    }
                    if (task.phase == TransferPhase.Failed) {
                        FluentButton("重试", ButtonStyle.Primary, Modifier.testTag("media.retry.${task.id}")) {
                            onAction(Intent.RetryUpload(task.id))
                        }
                    }
                }
            }
        }
    }
}

/** 在发送与接收两种底色上沿用气泡前景色。 */
@Composable
private fun TransferBar(percent: Int, ink: Color): Unit {
    LinearProgressIndicator(
        progress = { percent.coerceIn(0, 100) / 100f }, modifier = Modifier.fillMaxWidth(),
        color = ink, trackColor = ink.copy(.22f),
    )
}

/** 文件及失败重试状态预览。 */
@Preview @Composable
private fun FileBubblePreview(): Unit {
    FluentGlassTheme {
        val pick = MediaPick("", "旅行清单.pdf", "application/pdf", "file", 128000)
        val task = MediaTransfer("preview", Outgoing("sample", "file"), listOf(MediaPart(pick)), 0, TransferPhase.Failed)
        val ink = LocalFluentPalette.current.textPrimary
        Column(Modifier.padding(12.dp)) {
            DocumentCard(pick.name, pick.sizeBytes, null, ink, Modifier, false)
            UploadControls(task, ink) {}
        }
    }
}
