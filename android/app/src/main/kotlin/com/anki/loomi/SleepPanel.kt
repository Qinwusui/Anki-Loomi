package com.anki.loomi

import android.Manifest
import android.os.Build
import android.os.SystemClock
import android.widget.Toast
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.layout.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Mic
import androidx.compose.material.icons.rounded.MicOff
import androidx.compose.material.icons.rounded.PictureInPictureAlt
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.anki.loomi.chat.chatRecording
import com.anki.loomi.designsystem.*
import com.anki.loomi.webrtc.Call
import com.anki.loomi.webrtc.Phase
import com.anki.loomi.webrtc.SessionMode
import kotlinx.coroutines.delay

/** 权限随本次邀请注册，拒绝时仍可独立编辑留言。 */
@Composable
internal fun SleepPanel(
    call: Call?, grant: () -> Unit, end: () -> Unit, mute: () -> Unit, minimize: () -> Unit,
    timer: (Int) -> Unit, wake: () -> Unit,
): Unit {
    val context = LocalContext.current
    val permissions = rememberLauncherForActivityResult(ActivityResultContracts.RequestMultiplePermissions()) {
        if (chatRecording) {
            Toast.makeText(context, "请先完成当前聊天录音", Toast.LENGTH_LONG).show()
        } else if (context.canUseSleepVoice()) grant() else {
            if (call != null) end()
            Toast.makeText(context, "需要麦克风及通知权限才能提供常驻挂断入口。也可以只留起床消息。", Toast.LENGTH_LONG).show()
        }
    }
    SleepSheet(call, {
        val request = if (Build.VERSION.SDK_INT >= 33) {
            arrayOf(Manifest.permission.RECORD_AUDIO, Manifest.permission.POST_NOTIFICATIONS)
        } else arrayOf(Manifest.permission.RECORD_AUDIO)
        permissions.launch(request)
    }, end, mute, minimize, timer, wake)
}

/** 仅显示本次会话的操作，发起与受邀双方都需主动确认。 */
@Composable
internal fun SleepSheet(
    call: Call?, consent: () -> Unit, end: () -> Unit, mute: () -> Unit, minimize: () -> Unit,
    timer: (Int) -> Unit, wake: () -> Unit,
): Unit {
    val partner = LocalPartnerName.current
    val connected = call?.phase == Phase.Connected
    val incoming = call?.phase == Phase.Ringing
    FluentSheet("睡眠陪伴", if (connected) minimize else end, Modifier.testTag("sleep.sheet"),
        onBack = end.takeIf { call == null }, backTag = "sleep.end", headerActions = {
            if (call != null && connected) {
                FluentIconButton(if (call.muted) Icons.Rounded.MicOff else Icons.Rounded.Mic,
                    if (call.muted) "取消静音" else "静音", "sleep.mute", active = call.muted, onClick = mute)
                FluentIconButton(Icons.Rounded.PictureInPictureAlt, "最小化", "sleep.minimize", onClick = minimize)
            }
        }) {
        when {
            call == null || incoming -> {
                Heading(if (incoming) "$partner 邀请你一起入睡" else "邀请 $partner 一起入睡")
                Text("双方同意后开始语音。锁屏或切到后台会继续使用麦克风，通话不录音。")
                Text("连接前请保持应用在前台。需要开启通知，双方均可静音或通过常驻通知随时挂断。")
                if (chatRecording) Text("聊天录音中，请先返回完成录音，再发起睡眠陪伴。")
                FluentButton(if (incoming) "同意并接听" else "同意并发出邀请", ButtonStyle.Primary,
                    Modifier.fillMaxWidth().testTag("sleep.consent"), enabled = !chatRecording, onClick = consent)
            }
            connected -> {
                Heading("与 $partner 语音中")
                Text("锁屏或切到后台继续语音 · 不录音")
                var now by remember { mutableLongStateOf(SystemClock.elapsedRealtime()) }
                LaunchedEffect(call.endAt) {
                    while (call.endAt > 0) {
                        now = SystemClock.elapsedRealtime()
                        delay(1000)
                    }
                }
                val left = (call.endAt - now).coerceAtLeast(0)
                Text(if (call.endAt == 0L) "定时挂断 · 未设置" else "约 ${(left + 59999) / 60000} 分钟后双方挂断")
                FlowRow(horizontalArrangement = Arrangement.spacedBy(4.dp)) {
                    for (minutes in listOf(15, 30, 60, 120, 0)) {
                        FluentChip(if (minutes == 0) "取消定时" else "$minutes 分钟", minutes == 0 && call.endAt == 0L,
                            { timer(minutes) }, tag = "sleep.timer.$minutes")
                    }
                }
            }
            else -> Text(call.notice)
        }
        if (connected || call == null) {
            FluentListRow("留起床消息", showChevron = true, tag = "sleep.wake", onClick = wake)
        }
        if (call != null) FluentButton(if (incoming) "拒绝" else "挂断", ButtonStyle.Danger,
            Modifier.fillMaxWidth().testTag("sleep.end"), onClick = end)
    }
}

@Preview @Composable
private fun SleepPreview(): Unit {
    FluentGlassTheme { SleepSheet(Call(Phase.Connected, SessionMode.Sleep), {}, {}, {}, {}, {}, {}) }
}
