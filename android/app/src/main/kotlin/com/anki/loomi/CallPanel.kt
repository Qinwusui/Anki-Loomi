package com.anki.loomi

import android.Manifest
import android.content.pm.ActivityInfo
import androidx.activity.compose.LocalActivity
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.VolumeDown
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.*
import androidx.compose.ui.viewinterop.AndroidView
import androidx.compose.ui.window.Dialog
import androidx.compose.ui.window.DialogProperties
import com.anki.loomi.designsystem.FluentSlider
import com.anki.loomi.designsystem.GradientAvatar
import com.anki.loomi.designsystem.LocalPartnerName
import com.anki.loomi.webrtc.*
import kotlinx.coroutines.delay
import kotlin.math.roundToInt
import kotlin.random.Random

/** 在窗口关闭或视频轨道移除时释放渲染器。支持通话/一起听/一起看最小化悬浮小窗与横屏观看。 */
@Composable
internal fun CallPanel(call: Call, calls: Calls, minimized: Boolean = false, onMinimize: (Boolean) -> Unit = {}) {
    val partnerName = LocalPartnerName.current
    val activity = LocalActivity.current
    var elapsedSec by remember(call.phase) { mutableStateOf(0L) }
    var landscape by remember(call.phase) { mutableStateOf(false) }

    LaunchedEffect(call.phase) {
        if (call.phase == Phase.Connected) {
            elapsedSec = 0L
            while (true) {
                delay(1000)
                elapsedSec++
            }
        } else {
            elapsedSec = 0L
            landscape = false
            if (minimized) onMinimize(false)
        }
    }

    DisposableEffect(landscape, minimized, call.phase) {
        if (call.phase == Phase.Connected && !minimized && landscape && call.mode == SessionMode.Watch && !call.isHost) {
            activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_SENSOR_LANDSCAPE
        } else {
            activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
        onDispose {
            activity?.requestedOrientation = ActivityInfo.SCREEN_ORIENTATION_UNSPECIFIED
        }
    }

    val duration = "%02d:%02d".format(elapsedSec / 60, elapsedSec % 60)

    if (minimized && call.phase == Phase.Connected) {
        if (call.mode == SessionMode.Watch && !call.isHost) {
            // 接收方一起看悬浮小窗（可拖拽、不阻塞打字）
            var offsetX by remember { mutableStateOf(0f) }
            var offsetY by remember { mutableStateOf(0f) }
            Box(Modifier.fillMaxSize().safeDrawingPadding().padding(14.dp), Alignment.TopEnd) {
                Box(
                    Modifier
                        .offset { IntOffset(offsetX.roundToInt(), offsetY.roundToInt()) }
                        .pointerInput(Unit) {
                            detectDragGestures { change, dragAmount ->
                                change.consume()
                                offsetX += dragAmount.x
                                offsetY += dragAmount.y
                            }
                        }
                        .size(134.dp, 224.dp)
                        .clip(RoundedCornerShape(18.dp))
                        .background(Color(0xFF151926))
                        .border(1.dp, Color.White.copy(.42f), RoundedCornerShape(18.dp))
                        .clickable { onMinimize(false) },
                ) {
                    AndroidView(factory = { calls.render(it, false) }, modifier = Modifier.fillMaxSize(), onRelease = calls::detach)
                    Row(
                        Modifier.align(Alignment.BottomCenter).fillMaxWidth()
                            .background(Color.Black.copy(.55f)).padding(horizontal = 8.dp, vertical = 6.dp),
                        Arrangement.SpaceBetween, Alignment.CenterVertically,
                    ) {
                        Icon(
                            if (call.muted) Icons.Rounded.MicOff else Icons.Rounded.Mic,
                            if (call.muted) "开麦" else "闭麦",
                            Modifier.size(18.dp).clickable { calls.toggleMute() },
                            if (call.muted) Color.White.copy(.75f) else Color(0xFF54B054),
                        )
                        Text(duration, color = Color.White, fontSize = 11.sp, fontWeight = FontWeight.SemiBold)
                        Icon(Icons.Rounded.CallEnd, "退出", Modifier.size(18.dp).clickable { calls.hangUp() }, Color(0xFFFF6B78))
                    }
                }
            }
        } else {
            // 语音通话 / 一起听 / 一起看发起方：顶部悬浮胶囊条
            val label = when (call.mode) {
                SessionMode.Listen -> "🎧 一起听 · $duration"
                SessionMode.Watch -> "📺 投屏中 · $duration"
                SessionMode.Sleep -> "睡眠陪伴 · $duration"
                else -> "$partnerName · $duration"
            }
            Box(Modifier.fillMaxSize().safeDrawingPadding().padding(top = 10.dp, end = 14.dp), Alignment.TopEnd) {
                Row(
                    Modifier.clip(CircleShape)
                        .background(Brush.linearGradient(listOf(Color(0xFF1B2845).copy(.92f), Color(0xFF3A2342).copy(.92f))))
                        .border(1.dp, Color.White.copy(.45f), CircleShape)
                        .clickable { onMinimize(false) }
                        .padding(horizontal = 12.dp, vertical = 7.dp),
                    Arrangement.spacedBy(8.dp), Alignment.CenterVertically,
                ) {
                    Icon(
                        if (call.muted) Icons.Rounded.MicOff else Icons.Rounded.Mic,
                        if (call.muted) "开麦" else "闭麦",
                        Modifier.size(17.dp).clickable { calls.toggleMute() },
                        if (call.muted) Color.White.copy(.7f) else Color(0xFF54B054),
                    )
                    Text(label, color = Color.White, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                    Icon(Icons.Rounded.CallEnd, "结束", Modifier.size(18.dp).clickable { calls.hangUp() }, Color(0xFFFF6B78))
                }
            }
        }
        return
    }

    val permission = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        if (it.isNotEmpty() && it.values.all { granted -> granted }) calls.accept() else calls.hangUp()
    }
    Dialog(
        onDismissRequest = calls::hangUp,
        properties = DialogProperties(usePlatformDefaultWidth = false, decorFitsSystemWindows = false, dismissOnClickOutside = false),
    ) {
        CallStage(
            call = call,
            partnerName = partnerName,
            duration = duration,
            landscape = landscape,
            onToggleLandscape = { landscape = !landscape },
            minimize = { onMinimize(true) },
            end = calls::hangUp,
            mute = calls::toggleMute,
            speaker = calls::toggleSpeaker,
            switch = calls::switchCamera,
            onSysVolume = calls::setSysAudioVolume,
            accept = {
                val perms = if (call.mode == SessionMode.Video) {
                    arrayOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.CAMERA)
                } else {
                    arrayOf(Manifest.permission.RECORD_AUDIO)
                }
                permission.launch(perms)
            },
        ) { self ->
            AndroidView(factory = { calls.render(it, self) }, modifier = Modifier.fillMaxSize(), onRelease = calls::detach)
        }
    }
}

/** 独立深色舞台，支持普通音视频通话、🎧 一起听、📺 一起看。 */
@Composable
internal fun CallStage(
    call: Call,
    partnerName: String = "伴侣",
    duration: String = "00:00",
    landscape: Boolean = false,
    onToggleLandscape: () -> Unit = {},
    minimize: () -> Unit = {},
    end: () -> Unit,
    mute: () -> Unit,
    speaker: () -> Unit,
    switch: () -> Unit,
    onSysVolume: (Float) -> Unit = {},
    accept: () -> Unit,
    video: @Composable (Boolean) -> Unit,
) {
    val connected = call.phase == Phase.Connected
    val isCamera = (call.mode == SessionMode.Video || (call.mode == SessionMode.Voice && call.video)) &&
        (connected || call.phase == Phase.Connecting)
    val isWatchViewer = call.mode == SessionMode.Watch && !call.isHost && connected
    var showHud by remember(call.phase) { mutableStateOf(true) }

    val status = when (call.phase) {
        Phase.Ringing -> when (call.mode) {
            SessionMode.Listen -> "邀请你 🎧 一起听"
            SessionMode.Watch -> "邀请你 📺 一起看"
            SessionMode.Video -> "视频来电"
            SessionMode.Voice -> "语音来电"
            SessionMode.Sleep -> "睡眠陪伴邀请"
        }
        Phase.Connected -> when (call.mode) {
            SessionMode.Listen -> "🎧 一起听中 · $duration"
            SessionMode.Watch -> (if (call.isHost) "📺 正在共享你的屏幕 · " else "📺 观看投屏中 · ") + duration
            SessionMode.Video -> "视频通话中 · $duration"
            SessionMode.Voice -> "语音通话中 · $duration"
            SessionMode.Sleep -> "睡眠陪伴中 · $duration"
        }
        Phase.Connecting -> when (call.mode) {
            SessionMode.Listen -> "正在连接 🎧 一起听…"
            SessionMode.Watch -> "正在连接 📺 一起看…"
            else -> "正在连接…"
        }
        Phase.Idle -> call.error
    }

    val white = Color.White
    Box(Modifier.fillMaxSize().testTag("call.stage")) {
        Canvas(Modifier.matchParentSize()) {
            drawRect(Brush.linearGradient(listOf(Color(0xFF1B2845), Color(0xFF274060), Color(0xFF3A2342)),
                end = Offset(size.width * .55f, size.height)))
            val random = Random(23)
            repeat(115) {
                drawCircle(white.copy(.15f + random.nextFloat() * .55f), (.35f + random.nextFloat()).dp.toPx(),
                    Offset(size.width * random.nextFloat(), size.height * random.nextFloat()))
            }
        }

        if ((isCamera && connected) || isWatchViewer) {
            video(false)
        }
        if (isWatchViewer) {
            Box(Modifier.fillMaxSize().clickable { showHud = !showHud })
        }

        if (!isWatchViewer || showHud) {
            BoxWithConstraints(Modifier.fillMaxSize().safeDrawingPadding().padding(18.dp)) {
                val compact = maxHeight < 450.dp
                Row(Modifier.align(Alignment.TopStart), horizontalArrangement = Arrangement.spacedBy(8.dp), verticalAlignment = Alignment.CenterVertically) {
                    Row(
                        Modifier.clip(CircleShape).background(white.copy(.16f))
                            .border(1.dp, white.copy(.36f), CircleShape).padding(10.dp, 6.dp),
                        Arrangement.spacedBy(5.dp), Alignment.CenterVertically,
                    ) {
                        Icon(Icons.Rounded.Lock, null, Modifier.size(14.dp), white)
                        Text(
                            when (call.mode) {
                                SessionMode.Listen -> "一起听 · DTLS"
                                SessionMode.Watch -> "一起看 · DTLS"
                                else -> "DTLS-SRTP · TURN"
                            },
                            color = white, fontSize = 11.sp,
                        )
                    }
                    if (connected) {
                        Control(Icons.Rounded.PictureInPictureAlt, "小窗收起", "call.minimize", white.copy(.2f), minimize)
                    }
                    if (isWatchViewer) {
                        Control(
                            if (landscape) Icons.Rounded.StayCurrentPortrait else Icons.Rounded.StayCurrentLandscape,
                            if (landscape) "竖屏" else "横屏",
                            "call.landscape",
                            white.copy(if (landscape) .42f else .2f),
                            onToggleLandscape,
                        )
                    }
                }

                if (isCamera) {
                    Box(
                        Modifier.align(Alignment.TopEnd).size(94.dp, 132.dp)
                            .clip(RoundedCornerShape(16.dp))
                            .background(Brush.linearGradient(listOf(white.copy(.22f), white.copy(.08f))))
                            .border(1.dp, white.copy(.4f), RoundedCornerShape(16.dp)).testTag("call.pip"),
                    ) { video(true) }
                }

                if (!isWatchViewer && (!connected || !isCamera)) {
                    Column(
                        Modifier.align(Alignment.Center).padding(horizontal = 20.dp),
                        Arrangement.spacedBy(10.dp), Alignment.CenterHorizontally,
                    ) {
                        GradientAvatar(partnerName, if (compact) 64.dp else 104.dp)
                        Text(partnerName, color = white, fontWeight = FontWeight.Bold, fontSize = 22.sp)
                        Text(status, color = white.copy(.88f), fontWeight = FontWeight.Medium)
                        if (call.mode == SessionMode.Listen && connected) {
                            Text(
                                if (call.isHost) "正在共享手机系统音频（部分版权受限应用可能静音）"
                                else if (call.sysAudioActive) "已收到伴侣手机声音 · 点击 🎤 可随时开麦聊天"
                                else "等待伴侣音频流 · 点击 🎤 可随时开麦聊天",
                                color = white.copy(.7f), fontSize = 12.sp,
                            )
                        } else if (call.mode == SessionMode.Watch && call.isHost && connected) {
                            Text("点击左上角「小窗收起」可切回桌面或视频软件继续投屏", color = white.copy(.75f), fontSize = 12.sp)
                        }
                        if (call.notice.isNotBlank()) {
                            Text(call.notice, color = Color(0xFFFAA06B), fontSize = 12.sp)
                        }
                    }
                }

                Column(
                    Modifier.align(Alignment.BottomCenter).padding(bottom = if (compact) 0.dp else 20.dp),
                    Arrangement.spacedBy(10.dp), Alignment.CenterHorizontally,
                ) {
                    if ((isCamera || isWatchViewer) && connected) {
                        Text(
                            status, color = white,
                            modifier = Modifier.background(Color.Black.copy(.42f), CircleShape).padding(horizontal = 12.dp, vertical = 5.dp),
                            fontSize = 12.sp,
                        )
                    }
                    if (connected && (call.mode == SessionMode.Listen || call.mode == SessionMode.Watch) && !call.isHost) {
                        Row(
                            Modifier.fillMaxWidth(.78f).clip(CircleShape)
                                .background(Color.Black.copy(.35f)).padding(horizontal = 14.dp, vertical = 4.dp),
                            verticalAlignment = Alignment.CenterVertically,
                            horizontalArrangement = Arrangement.spacedBy(8.dp),
                        ) {
                            Icon(Icons.AutoMirrored.Rounded.VolumeUp, "系统音量", Modifier.size(16.dp), white)
                            FluentSlider(call.sysAudioVolume, 0f..1f, Modifier.weight(1f), onSysVolume)
                        }
                    }
                    Row(horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                        if (call.phase == Phase.Ringing) {
                            Control(Icons.Rounded.Call, "接听", "call.accept", Color(0xFF107C10), accept)
                        }
                        if (connected) {
                            Control(
                                if (call.muted) Icons.Rounded.MicOff else Icons.Rounded.Mic,
                                if (call.muted) "开麦" else "闭麦",
                                "call.mute",
                                white.copy(if (call.muted) .2f else .44f),
                                mute,
                            )
                            if (call.mode == SessionMode.Voice || call.mode == SessionMode.Video) {
                                Control(
                                    if (call.speaker) Icons.AutoMirrored.Rounded.VolumeUp else Icons.AutoMirrored.Rounded.VolumeDown,
                                    if (call.speaker) "关闭扬声器" else "扬声器",
                                    "call.speaker",
                                    white.copy(if (call.speaker) .42f else .2f),
                                    speaker,
                                )
                            }
                            if (isCamera) {
                                Control(Icons.Rounded.Cameraswitch, "切换镜头", "call.switch", white.copy(.2f), switch)
                            }
                        }
                        Control(
                            if (call.phase == Phase.Idle) Icons.Rounded.Close else Icons.Rounded.CallEnd,
                            if (call.phase == Phase.Idle) "关闭" else "结束",
                            "call.end",
                            Color(0xFFD92D20),
                            end,
                        )
                    }
                }
            }
        }
    }
}

@Composable
private fun Control(icon: ImageVector, label: String, tag: String, tint: Color, click: () -> Unit) {
    Box(Modifier.size(48.dp).clip(CircleShape).background(tint).border(1.dp, Color.White.copy(.25f), CircleShape)
        .testTag(tag).clickable(role = Role.Button, onClick = click), contentAlignment = Alignment.Center) {
        Icon(icon, label, tint = Color.White)
    }
}

@Preview @Composable
private fun CallPreview() {
    CallStage(Call(Phase.Connected), "林晚", "04:19", end = {}, mute = {}, speaker = {}, switch = {}, accept = {}) {}
}
