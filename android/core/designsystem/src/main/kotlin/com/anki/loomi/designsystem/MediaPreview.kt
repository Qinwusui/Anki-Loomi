package com.anki.loomi.designsystem

import android.content.Context
import android.net.Uri
import android.os.Build
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectTransformGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.safeDrawingPadding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.VolumeOff
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.DisposableEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import androidx.lifecycle.compose.LifecycleResumeEffect
import androidx.media3.common.MediaItem
import androidx.media3.exoplayer.ExoPlayer
import androidx.media3.ui.PlayerView
import coil3.ImageLoader
import coil3.PlatformContext
import coil3.compose.AsyncImage
import coil3.gif.AnimatedImageDecoder
import coil3.gif.GifDecoder
import coil3.request.ImageRequest
import coil3.video.VideoFrameDecoder
import java.io.File

/** 全局 Coil 3 ImageLoader：支持 GIF / 动态 WebP 动图解码与视频首帧抽取。 */
fun createLoomiImageLoader(context: PlatformContext): ImageLoader =
    ImageLoader.Builder(context)
        .components {
            if (Build.VERSION.SDK_INT >= 28) add(AnimatedImageDecoder.Factory())
            else add(GifDecoder.Factory())
            add(VideoFrameDecoder.Factory())
        }
        .build()

/** 通过魔数探测文件是否为 GIF 或动态 WebP（兼容无扩展名的 `.bin` 缓存文件）。 */
fun isAnimatedImageFile(file: File): Boolean = runCatching {
    val head = ByteArray(32)
    val n = file.inputStream().use { it.read(head) }
    isAnimatedImageHeader(head, n)
}.getOrDefault(false)

/** 通过 MIME 或文件头探测 Uri 是否为 GIF / 动态 WebP。 */
fun isAnimatedImageUri(context: Context, uri: Uri): Boolean {
    val mime = context.contentResolver.getType(uri).orEmpty().lowercase()
    if (mime == "image/gif") return true
    return runCatching {
        val head = ByteArray(32)
        val n = context.contentResolver.openInputStream(uri)?.use { it.read(head) } ?: 0
        isAnimatedImageHeader(head, n)
    }.getOrDefault(false)
}

private fun isAnimatedImageHeader(head: ByteArray, len: Int): Boolean {
    if (len >= 6) {
        val sig = String(head, 0, 6, Charsets.US_ASCII)
        if (sig == "GIF87a" || sig == "GIF89a") return true
    }
    if (len >= 21 &&
        head[0] == 'R'.code.toByte() && head[1] == 'I'.code.toByte() &&
        head[2] == 'F'.code.toByte() && head[3] == 'F'.code.toByte() &&
        head[8] == 'W'.code.toByte() && head[9] == 'E'.code.toByte() &&
        head[10] == 'B'.code.toByte() && head[11] == 'P'.code.toByte() &&
        head[12] == 'V'.code.toByte() && head[13] == 'P'.code.toByte() &&
        head[14] == '8'.code.toByte() && head[15] == 'X'.code.toByte()
    ) {
        return (head[20].toInt() and 0x02) != 0
    }
    return false
}

/** 视频气泡首帧缩略图（使用 Coil 3 VideoFrameDecoder），点击打开全屏 ExoPlayer 预览。 */
@Composable
fun LoomiVideoThumbnail(
    source: Any,
    modifier: Modifier = Modifier,
    onClick: () -> Unit,
) {
    val context = LocalContext.current
    val request = remember(source, context) {
        ImageRequest.Builder(context)
            .data(source)
            .decoderFactory { result, options, _ -> VideoFrameDecoder(result.source, options) }
            .build()
    }
    Box(
        modifier
            .background(Color.Black.copy(alpha = 0.28f))
            .clickable(onClick = onClick),
        contentAlignment = Alignment.Center,
    ) {
        AsyncImage(
            model = request,
            contentDescription = "视频封面",
            modifier = Modifier.fillMaxSize(),
            contentScale = ContentScale.Crop,
        )
        Box(
            Modifier.size(48.dp)
                .clip(CircleShape)
                .background(Color.Black.copy(alpha = 0.48f))
                .border(1.dp, Color.White.copy(alpha = 0.55f), CircleShape),
            contentAlignment = Alignment.Center,
        ) {
            Icon(Icons.Rounded.PlayArrow, "播放视频", Modifier.size(28.dp), tint = Color.White)
        }
        Box(
            Modifier.align(Alignment.BottomEnd)
                .padding(8.dp)
                .clip(CircleShape)
                .background(Color.Black.copy(alpha = 0.52f))
                .border(1.dp, Color.White.copy(alpha = 0.35f), CircleShape)
                .padding(horizontal = 8.dp, vertical = 3.dp),
        ) {
            Text("视频", color = Color.White, fontSize = 10.5.sp, fontWeight = FontWeight.SemiBold)
        }
    }
}

/** 全屏 ExoPlayer 视频预览弹窗，支持进度条、暂停、静音与生命周期自动暂停/释放。 */
@Composable
fun FullscreenVideoDialog(source: Any, onDismiss: () -> Unit) {
    val context = LocalContext.current
    val uri = remember(source) { sourceToUri(source) }
    val player = remember(uri) {
        ExoPlayer.Builder(context).build().apply {
            setMediaItem(MediaItem.fromUri(uri))
            playWhenReady = true
            prepare()
        }
    }
    var muted by remember(player) { mutableStateOf(false) }
    DisposableEffect(player) { onDispose { player.release() } }
    LifecycleResumeEffect(player) { onPauseOrDispose { player.pause() } }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        Box(Modifier.fillMaxSize().background(Color.Black)) {
            AndroidView(
                factory = { ctx -> PlayerView(ctx).apply { this.player = player; useController = true } },
                update = { view -> if (view.player !== player) view.player = player },
                modifier = Modifier.fillMaxSize(),
            )
            Row(
                Modifier.align(Alignment.TopEnd)
                    .safeDrawingPadding()
                    .padding(16.dp),
                horizontalArrangement = Arrangement.spacedBy(10.dp),
            ) {
                Box(
                    Modifier.size(40.dp)
                        .clip(CircleShape)
                        .background(Color.Black.copy(alpha = 0.55f))
                        .border(1.dp, Color.White.copy(alpha = 0.35f), CircleShape)
                        .clickable {
                            muted = !muted
                            player.volume = if (muted) 0f else 1f
                        },
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(
                        if (muted) Icons.AutoMirrored.Rounded.VolumeOff else Icons.AutoMirrored.Rounded.VolumeUp,
                        if (muted) "取消静音" else "静音",
                        Modifier.size(20.dp),
                        tint = Color.White,
                    )
                }
                Box(
                    Modifier.size(40.dp)
                        .clip(CircleShape)
                        .background(Color.Black.copy(alpha = 0.55f))
                        .border(1.dp, Color.White.copy(alpha = 0.35f), CircleShape)
                        .clickable(onClick = onDismiss),
                    contentAlignment = Alignment.Center,
                ) {
                    Icon(Icons.Rounded.Close, "关闭视频", Modifier.size(20.dp), tint = Color.White)
                }
            }
        }
    }
}

/** 发送前毛玻璃预览确认弹窗：图片/GIF 使用 Coil 3 动图播放，视频使用 ExoPlayer 预览。 */
@Composable
fun MediaSendPreviewDialog(
    uri: Uri,
    isVideo: Boolean,
    urgent: Boolean = false,
    onConfirm: () -> Unit,
    onDismiss: () -> Unit,
) {
    val context = LocalContext.current
    val p = LocalFluentPalette.current
    val animated = remember(uri) { !isVideo && isAnimatedImageUri(context, uri) }
    val title = when {
        isVideo -> "发送视频预览"
        animated -> "发送动图预览"
        else -> "发送图片预览"
    }

    Dialog(
        onDismissRequest = onDismiss,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false),
    ) {
        Box(
            Modifier.fillMaxSize()
                .background(Color.Black.copy(alpha = 0.88f))
                .safeDrawingPadding()
                .padding(16.dp),
        ) {
            Column(
                Modifier.fillMaxSize(),
                verticalArrangement = Arrangement.spacedBy(12.dp),
            ) {
                Row(
                    Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(10.dp),
                ) {
                    Text(
                        title,
                        Modifier.weight(1f),
                        color = Color.White,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.Bold,
                    )
                    if (animated) {
                        Box(
                            Modifier.clip(CircleShape)
                                .background(p.primary.copy(alpha = 0.28f))
                                .border(1.dp, p.primary.copy(alpha = 0.65f), CircleShape)
                                .padding(horizontal = 10.dp, vertical = 4.dp),
                        ) {
                            Text("GIF 动图", color = Color.White, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                        }
                    }
                    Box(
                        Modifier.size(36.dp)
                            .clip(CircleShape)
                            .background(Color.White.copy(alpha = 0.14f))
                            .border(1.dp, Color.White.copy(alpha = 0.30f), CircleShape)
                            .clickable(onClick = onDismiss),
                        contentAlignment = Alignment.Center,
                    ) {
                        Icon(Icons.Rounded.Close, "关闭预览", Modifier.size(18.dp), tint = Color.White)
                    }
                }

                GlassSurface(
                    modifier = Modifier.weight(1f).fillMaxWidth(),
                    shape = RoundedCornerShape(20.dp),
                ) {
                    if (isVideo) {
                        val player = remember(uri) {
                            ExoPlayer.Builder(context).build().apply {
                                setMediaItem(MediaItem.fromUri(uri))
                                playWhenReady = true
                                prepare()
                            }
                        }
                        DisposableEffect(player) { onDispose { player.release() } }
                        LifecycleResumeEffect(player) { onPauseOrDispose { player.pause() } }
                        AndroidView(
                            factory = { ctx -> PlayerView(ctx).apply { this.player = player; useController = true } },
                            update = { view -> if (view.player !== player) view.player = player },
                            modifier = Modifier.fillMaxSize().clip(RoundedCornerShape(20.dp)),
                        )
                    } else {
                        var scale by remember(uri) { mutableStateOf(1f) }
                        var offset by remember(uri) { mutableStateOf(Offset.Zero) }
                        LoomiImage(
                            uri,
                            "发送预览",
                            Modifier.fillMaxSize()
                                .pointerInput(uri) {
                                    detectTransformGestures { _, pan, zoom, _ ->
                                        scale = (scale * zoom).coerceIn(1f, 4f)
                                        offset = if (scale > 1f) offset + pan else Offset.Zero
                                    }
                                }
                                .graphicsLayer(scaleX = scale, scaleY = scale, translationX = offset.x, translationY = offset.y),
                            ContentScale.Fit,
                        )
                    }
                }

                GlassSurface(
                    modifier = Modifier.fillMaxWidth(),
                    shape = RoundedCornerShape(18.dp),
                ) {
                    Row(
                        Modifier.fillMaxWidth().padding(horizontal = 14.dp, vertical = 12.dp),
                        horizontalArrangement = Arrangement.spacedBy(10.dp),
                    ) {
                        FluentButton("取消", ButtonStyle.Ghost, Modifier.weight(1f), onClick = onDismiss)
                        FluentButton(
                            if (urgent) "紧急发送" else "确认发送",
                            ButtonStyle.Primary,
                            Modifier.weight(1.4f).testTag("media.preview.send"),
                            onClick = onConfirm,
                        )
                    }
                }
            }
        }
    }
}

private fun sourceToUri(source: Any): Uri = when (source) {
    is Uri -> source
    is File -> Uri.fromFile(source)
    else -> Uri.parse(source.toString())
}
