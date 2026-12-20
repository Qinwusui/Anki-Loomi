package com.anki.loomi.chat

import android.content.Context
import android.media.MediaMetadataRetriever
import android.media.MediaPlayer
import android.media.MediaRecorder
import android.net.Uri
import android.os.Build
import android.widget.Toast
import androidx.compose.animation.core.RepeatMode
import androidx.compose.animation.core.animateFloat
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.infiniteRepeatable
import androidx.compose.animation.core.rememberInfiniteTransition
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.hapticfeedback.HapticFeedback
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.boundsInRoot
import androidx.compose.ui.layout.onGloballyPositioned
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LifecycleResumeEffect
import com.anki.loomi.designsystem.ButtonStyle
import com.anki.loomi.designsystem.HoldMedia
import com.anki.loomi.designsystem.FluentButton
import com.anki.loomi.designsystem.GlassSurface
import com.anki.loomi.designsystem.LocalFluentPalette
import com.anki.loomi.designsystem.PillBadge
import com.anki.loomi.designsystem.Tone
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.withContext
import java.io.File
import java.io.IOException
import kotlin.random.Random

/** 只报告主线程实际打开的录音器数量，不持有文件或页面。 */
private var recordingCount by mutableIntStateOf(0)
val chatRecording: Boolean get() = recordingCount > 0

/** 独立录音会话，支持实时振幅采样与最短时长校验。 */
internal class VoiceRecorderSession(
    val file: File,
    private val recorder: MediaRecorder,
    private val startedMs: Long = System.currentTimeMillis(),
) {
    private var closed = false
    init { recordingCount++ }

    fun amplitude(): Float = try {
        (recorder.maxAmplitude / 22000f).coerceIn(0.10f, 1f)
    } catch (_: RuntimeException) {
        0.10f
    }

    fun elapsedMs(): Long = (System.currentTimeMillis() - startedMs).coerceAtLeast(0L)

    fun finish(keep: Boolean): File? {
        if (closed) return null
        closed = true
        recordingCount--
        val elapsed = elapsedMs()
        var ok = false
        try {
            recorder.stop()
            ok = keep && elapsed >= 600L
        } catch (_: RuntimeException) {
            ok = false
        } finally {
            try { recorder.release() } catch (_: RuntimeException) {}
            if (!ok) file.delete()
        }
        return if (ok) file else null
    }
}

@Suppress("DEPRECATION") // API 26–30 仅提供无参构造器。
internal fun startVoiceSession(context: Context): VoiceRecorderSession {
    val file = File.createTempFile("voice-", ".mp4", context.cacheDir)
    val recorder = if (Build.VERSION.SDK_INT >= 31) MediaRecorder(context) else MediaRecorder()
    try {
        recorder.setAudioSource(MediaRecorder.AudioSource.MIC)
        recorder.setOutputFormat(MediaRecorder.OutputFormat.MPEG_4)
        recorder.setAudioEncoder(MediaRecorder.AudioEncoder.AAC)
        recorder.setAudioSamplingRate(44100)
        recorder.setAudioEncodingBitRate(96000)
        recorder.setOutputFile(file)
        recorder.prepare()
        recorder.start()
        return VoiceRecorderSession(file, recorder)
    } catch (e: Exception) {
        try { recorder.release() } catch (_: RuntimeException) {}
        file.delete()
        throw e
    }
}

internal fun formatDuration(ms: Long): String {
    val sec = (ms / 1000L).coerceAtLeast(0L)
    return "%02d:%02d".format(sec / 60L, sec % 60L)
}

internal fun formatShortDuration(ms: Long): String {
    val sec = (ms / 1000L).coerceAtLeast(0L)
    return "%d:%02d".format(sec / 60L, sec % 60L)
}

internal enum class VoiceDialogPhase { Closed, Holding, Locked, Preview }
internal enum class VoiceDragTarget { None, Cancel, Lock }

@Stable
internal class BottomVoiceController {
    var phase by mutableStateOf(VoiceDialogPhase.Closed)
    var hover by mutableStateOf(VoiceDragTarget.None)
    var elapsedMs by mutableStateOf(0L)
    val amplitudes = mutableStateListOf<Float>().apply { repeat(26) { add(0.14f) } }
    var session by mutableStateOf<VoiceRecorderSession?>(null)
    var previewFile by mutableStateOf<File?>(null)

    var dialogBounds by mutableStateOf(Rect.Zero)
    var cancelBounds by mutableStateOf(Rect.Zero)
    var lockBounds by mutableStateOf(Rect.Zero)

    fun start(context: Context, haptic: HapticFeedback): Boolean {
        return try {
            previewFile?.delete()
            previewFile = null
            session = startVoiceSession(context)
            elapsedMs = 0L
            hover = VoiceDragTarget.None
            phase = VoiceDialogPhase.Holding
            haptic.performHapticFeedback(HapticFeedbackType.LongPress)
            true
        } catch (_: IOException) {
            Toast.makeText(context, "麦克风不可用", Toast.LENGTH_SHORT).show()
            false
        } catch (_: RuntimeException) {
            Toast.makeText(context, "麦克风被占用", Toast.LENGTH_SHORT).show()
            false
        }
    }

    fun updatePointer(pointerRoot: Offset, haptic: HapticFeedback) {
        if (phase != VoiceDialogPhase.Holding) return
        val next = when {
            cancelBounds != Rect.Zero && cancelBounds.inflate(24f).contains(pointerRoot) -> VoiceDragTarget.Cancel
            lockBounds != Rect.Zero && lockBounds.inflate(24f).contains(pointerRoot) -> VoiceDragTarget.Lock
            dialogBounds != Rect.Zero && !dialogBounds.contains(pointerRoot) -> VoiceDragTarget.Cancel
            else -> VoiceDragTarget.None
        }
        if (next != hover) {
            hover = next
            if (next != VoiceDragTarget.None) haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
        }
    }

    fun finishDrag(context: Context, haptic: HapticFeedback, onSend: (Uri) -> Unit) {
        if (phase != VoiceDialogPhase.Holding) return
        when (hover) {
            VoiceDragTarget.Lock -> {
                hover = VoiceDragTarget.None
                phase = VoiceDialogPhase.Locked
                haptic.performHapticFeedback(HapticFeedbackType.LongPress)
            }
            VoiceDragTarget.Cancel -> discard()
            VoiceDragTarget.None -> {
                val saved = session?.finish(true)
                session = null
                phase = VoiceDialogPhase.Closed
                if (saved != null) onSend(Uri.fromFile(saved))
                else Toast.makeText(context, "按住时间太短", Toast.LENGTH_SHORT).show()
            }
        }
    }

    fun discard() {
        session?.finish(false)
        session = null
        previewFile?.delete()
        previewFile = null
        hover = VoiceDragTarget.None
        phase = VoiceDialogPhase.Closed
    }
}

/**
 * 失焦长按输入框时在聊天页面底部弹出的同窗口毛玻璃录音对话框：
 * - 手指移到「🔒 锁定」松手进入免提锁定态；
 * - 手指移到「✕ 取消」或移出对话框边界松手取消；
 * - 留在对话框内松手直接发送。
 */
@Composable
internal fun BottomVoiceRecordOverlay(
    controller: BottomVoiceController,
    onSend: (Uri) -> Unit,
) {
    if (controller.phase == VoiceDialogPhase.Closed) return
    val p = LocalFluentPalette.current
    val context = LocalContext.current

    LaunchedEffect(controller.phase, controller.session) {
        val active = controller.session ?: return@LaunchedEffect
        while (isActive && (controller.phase == VoiceDialogPhase.Holding || controller.phase == VoiceDialogPhase.Locked)) {
            controller.elapsedMs = active.elapsedMs()
            if (controller.amplitudes.size >= 26) controller.amplitudes.removeAt(0)
            controller.amplitudes.add(active.amplitude())
            delay(65)
        }
    }

    LifecycleResumeEffect(Unit) {
        onPauseOrDispose { controller.discard() }
    }

    val blink by rememberInfiniteTransition(label = "voiceBlink").animateFloat(
        initialValue = 1f, targetValue = 0.25f,
        animationSpec = infiniteRepeatable(tween(550), RepeatMode.Reverse), label = "dot",
    )
    val latestAmp = controller.amplitudes.lastOrNull() ?: 0.14f
    val ringScale by animateFloatAsState(
        targetValue = if (controller.phase == VoiceDialogPhase.Holding) 1.14f + latestAmp * 0.36f else 1f,
        animationSpec = tween(90), label = "ring",
    )

    Box(
        Modifier.fillMaxSize().background(Color.Black.copy(.32f))
            .clickable(enabled = controller.phase != VoiceDialogPhase.Holding) {
                if (controller.phase == VoiceDialogPhase.Preview) controller.discard()
            }
            .padding(horizontal = 14.dp, vertical = 18.dp),
        contentAlignment = Alignment.BottomCenter,
    ) {
        GlassSurface(
            modifier = Modifier.fillMaxWidth().testTag("voice.dialog")
                .onGloballyPositioned { controller.dialogBounds = it.boundsInRoot() },
            shape = RoundedCornerShape(23.dp),
        ) {
            Column(
                Modifier.fillMaxWidth().padding(horizontal = 18.dp, vertical = 18.dp),
                horizontalAlignment = Alignment.CenterHorizontally,
                verticalArrangement = Arrangement.spacedBy(14.dp),
            ) {
                when (controller.phase) {
                    VoiceDialogPhase.Holding -> when (controller.hover) {
                        VoiceDragTarget.Cancel -> PillBadge("松手取消录制", Tone.Danger)
                        VoiceDragTarget.Lock -> PillBadge("松手锁定免提录音", Tone.Primary)
                        VoiceDragTarget.None -> PillBadge("正在录音 · 移至两侧取消或锁定", Tone.Love)
                    }
                    VoiceDialogPhase.Locked -> PillBadge("🔒 已锁定免提录音", Tone.Primary)
                    VoiceDialogPhase.Preview -> PillBadge("🎧 试听语音消息", Tone.Success)
                    VoiceDialogPhase.Closed -> Unit
                }

                Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                    if (controller.phase == VoiceDialogPhase.Holding || controller.phase == VoiceDialogPhase.Locked) {
                        Box(Modifier.size(9.dp).alpha(blink).clip(CircleShape).background(p.loveAccent))
                    }
                    Text(
                        formatDuration(controller.elapsedMs),
                        color = p.textPrimary,
                        fontSize = 30.sp,
                        fontWeight = FontWeight.Bold,
                        fontFamily = FontFamily.Monospace,
                    )
                }

                if (controller.phase == VoiceDialogPhase.Preview) {
                    val file = controller.previewFile
                    if (file != null) {
                        Box(
                            Modifier.fillMaxWidth().clip(RoundedCornerShape(16.dp))
                                .background(p.cardSurface.copy(.78f))
                                .border(1.dp, p.borderHighlight.copy(.35f), RoundedCornerShape(16.dp))
                                .padding(12.dp),
                        ) {
                            VoiceWaveformPlayer(file = file, ink = p.textPrimary, accent = p.primary)
                        }
                    }
                } else {
                    WaveformBars(
                        bars = controller.amplitudes,
                        progress = 1f,
                        activeColor = if (controller.hover == VoiceDragTarget.Cancel) p.danger else p.primary,
                        inactiveColor = p.textSecondary.copy(.25f),
                        centered = true,
                        modifier = Modifier.fillMaxWidth().height(42.dp),
                    )
                }

                when (controller.phase) {
                    VoiceDialogPhase.Holding -> {
                        Row(
                            Modifier.fillMaxWidth().padding(top = 4.dp),
                            horizontalArrangement = Arrangement.SpaceBetween,
                            verticalAlignment = Alignment.CenterVertically,
                        ) {
                            val cancelActive = controller.hover == VoiceDragTarget.Cancel
                            Column(
                                Modifier.onGloballyPositioned { controller.cancelBounds = it.boundsInRoot() },
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(5.dp),
                            ) {
                                Box(
                                    Modifier.size(if (cancelActive) 52.dp else 46.dp).clip(CircleShape)
                                        .background(if (cancelActive) p.danger else p.cardSurface.copy(.82f))
                                        .border(1.dp, p.borderHighlight.copy(.35f), CircleShape),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Icon(Icons.Rounded.Close, "取消", tint = if (cancelActive) Color.White else p.danger)
                                }
                                Text("移至此取消", fontSize = 11.sp, color = if (cancelActive) p.danger else p.textSecondary)
                            }

                            Box(Modifier.size(72.dp), contentAlignment = Alignment.Center) {
                                Box(Modifier.size(64.dp).scale(ringScale).clip(CircleShape).background(p.loveAccent.copy(.20f)))
                                Box(
                                    Modifier.size(56.dp).clip(CircleShape)
                                        .background(Brush.linearGradient(listOf(p.primary, p.loveAccent))),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Icon(Icons.Rounded.Mic, "录音中", tint = Color.White, modifier = Modifier.size(26.dp))
                                }
                            }

                            val lockActive = controller.hover == VoiceDragTarget.Lock
                            Column(
                                Modifier.onGloballyPositioned { controller.lockBounds = it.boundsInRoot() },
                                horizontalAlignment = Alignment.CenterHorizontally,
                                verticalArrangement = Arrangement.spacedBy(5.dp),
                            ) {
                                Box(
                                    Modifier.size(if (lockActive) 52.dp else 46.dp).clip(CircleShape)
                                        .background(if (lockActive) p.primary else p.cardSurface.copy(.82f))
                                        .border(1.dp, p.borderHighlight.copy(.35f), CircleShape),
                                    contentAlignment = Alignment.Center,
                                ) {
                                    Icon(Icons.Rounded.Lock, "锁定", tint = if (lockActive) Color.White else p.primary)
                                }
                                Text("移至此锁定", fontSize = 11.sp, color = if (lockActive) p.primary else p.textSecondary)
                            }
                        }
                        Text("移出对话框松手也会取消录制", fontSize = 11.sp, color = p.textSecondary)
                    }

                    VoiceDialogPhase.Locked -> {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            FluentButton("取消", ButtonStyle.Ghost, Modifier.weight(1f).testTag("voice.discard")) {
                                controller.discard()
                            }
                            FluentButton("停止试听", ButtonStyle.Tonal, Modifier.weight(1f).testTag("voice.stop")) {
                                val saved = controller.session?.finish(true)
                                controller.session = null
                                if (saved != null) {
                                    controller.previewFile = saved
                                    controller.phase = VoiceDialogPhase.Preview
                                } else {
                                    Toast.makeText(context, "录音时间太短", Toast.LENGTH_SHORT).show()
                                    controller.phase = VoiceDialogPhase.Closed
                                }
                            }
                            FluentButton("发送", ButtonStyle.Primary, Modifier.weight(1f).testTag("voice.send"), Icons.Rounded.ArrowUpward) {
                                val saved = controller.session?.finish(true)
                                controller.session = null
                                controller.phase = VoiceDialogPhase.Closed
                                if (saved != null) onSend(Uri.fromFile(saved))
                                else Toast.makeText(context, "录音时间太短", Toast.LENGTH_SHORT).show()
                            }
                        }
                    }

                    VoiceDialogPhase.Preview -> {
                        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                            FluentButton("删除", ButtonStyle.Ghost, Modifier.weight(1f).testTag("voice.discard")) {
                                controller.discard()
                            }
                            FluentButton("发送语音", ButtonStyle.Primary, Modifier.weight(1.4f).testTag("voice.send"), Icons.Rounded.ArrowUpward) {
                                val f = controller.previewFile
                                controller.previewFile = null
                                controller.phase = VoiceDialogPhase.Closed
                                if (f != null) onSend(Uri.fromFile(f))
                            }
                        }
                    }

                    VoiceDialogPhase.Closed -> Unit
                }
            }
        }
    }
}

/**
 * Telegram 风格语音气泡播放器：左侧圆形播放键 + 26 根交互式动态进度声波 + 真实时长。
 */
@Composable
internal fun VoiceWaveformPlayer(
    file: File,
    ink: Color,
    accent: Color,
    compact: Boolean = false,
) {
    HoldMedia(file)
    var playing by remember(file) { mutableStateOf(false) }
    var durationMs by remember(file) { mutableStateOf(0L) }
    var positionMs by remember(file) { mutableStateOf(0L) }
    val player = remember(file) { MediaPlayer() }
    val peaks = remember(file) {
        val rng = Random(file.name.hashCode())
        List(if (compact) 20 else 26) { 0.22f + rng.nextFloat() * 0.78f }
    }

    LaunchedEffect(file) {
        durationMs = withContext(Dispatchers.IO) {
            val retriever = MediaMetadataRetriever()
            try {
                retriever.setDataSource(file.absolutePath)
                retriever.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
            } catch (_: Exception) {
                0L
            } finally {
                try { retriever.release() } catch (_: Exception) {}
            }
        }
    }

    LaunchedEffect(playing, file) {
        while (isActive && playing) {
            positionMs = try { player.currentPosition.toLong() } catch (_: Exception) { 0L }
            delay(55)
        }
    }

    DisposableEffect(file) {
        onDispose { try { player.release() } catch (_: Exception) {} }
    }

    val progress = if (durationMs > 0L) (positionMs.toFloat() / durationMs.toFloat()).coerceIn(0f, 1f) else 0f

    fun togglePlay() {
        if (playing) {
            try { player.pause() } catch (_: Exception) {}
            playing = false
        } else {
            try {
                if (positionMs <= 0L || positionMs >= durationMs - 80L) {
                    player.reset()
                    player.setDataSource(file.absolutePath)
                    player.prepare()
                    if (durationMs <= 0L) durationMs = player.duration.toLong().coerceAtLeast(0L)
                    player.setOnCompletionListener {
                        playing = false
                        positionMs = 0L
                    }
                }
                player.start()
                playing = true
            } catch (_: Exception) {
                playing = false
            }
        }
    }

    Row(
        Modifier.widthIn(min = if (compact) 150.dp else 198.dp),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(10.dp),
    ) {
        Box(
            Modifier.size(if (compact) 34.dp else 38.dp).clip(CircleShape)
                .background(ink.copy(.18f))
                .clickable { togglePlay() },
            contentAlignment = Alignment.Center,
        ) {
            Icon(
                if (playing) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                if (playing) "暂停" else "播放",
                tint = ink,
                modifier = Modifier.size(if (compact) 20.dp else 22.dp),
            )
        }

        Column(Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(3.dp)) {
            var waveWidth by remember { mutableStateOf(1f) }
            WaveformBars(
                bars = peaks,
                progress = progress,
                activeColor = if (ink == Color.White) Color.White else accent,
                inactiveColor = ink.copy(.34f),
                modifier = Modifier.fillMaxWidth().height(if (compact) 22.dp else 26.dp)
                    .onSizeChanged { waveWidth = it.width.toFloat().coerceAtLeast(1f) }
                    .pointerInput(durationMs) {
                        detectTapGestures { offset ->
                            if (durationMs > 0L) {
                                val target = ((offset.x / waveWidth).coerceIn(0f, 1f) * durationMs).toInt()
                                try {
                                    if (!playing) {
                                        player.reset()
                                        player.setDataSource(file.absolutePath)
                                        player.prepare()
                                    }
                                    player.seekTo(target)
                                    positionMs = target.toLong()
                                } catch (_: Exception) {}
                            }
                        }
                    }
                    .pointerInput(durationMs) {
                        detectHorizontalDragGestures { change, _ ->
                            if (durationMs > 0L) {
                                change.consume()
                                val target = ((change.position.x / waveWidth).coerceIn(0f, 1f) * durationMs).toInt()
                                try {
                                    player.seekTo(target)
                                    positionMs = target.toLong()
                                } catch (_: Exception) {}
                            }
                        }
                    },
            )
            Text(
                if (playing) formatShortDuration(positionMs)
                else if (durationMs > 0L) formatShortDuration(durationMs)
                else "语音",
                color = ink.copy(.78f),
                fontSize = 10.5.sp,
                fontFamily = FontFamily.Monospace,
            )
        }
    }
}

@Composable
private fun WaveformBars(
    bars: List<Float>,
    progress: Float,
    activeColor: Color,
    inactiveColor: Color,
    modifier: Modifier = Modifier,
    centered: Boolean = false,
) {
    Canvas(modifier) {
        if (bars.isEmpty()) return@Canvas
        val count = bars.size
        val slot = size.width / count
        val barWidth = (slot * 0.56f).coerceIn(2.dp.toPx(), 5.dp.toPx())
        val radius = barWidth / 2f
        bars.forEachIndexed { idx, amp ->
            val h = (size.height * amp.coerceIn(0.12f, 1f)).coerceAtLeast(barWidth)
            val x = idx * slot + (slot - barWidth) / 2f
            val y = if (centered) (size.height - h) / 2f else (size.height - h)
            val ratio = (idx + 0.5f) / count
            val color = if (ratio <= progress) activeColor else inactiveColor
            drawRoundRect(
                color = color,
                topLeft = Offset(x, y),
                size = Size(barWidth, h),
                cornerRadius = CornerRadius(radius, radius),
            )
        }
    }
}
