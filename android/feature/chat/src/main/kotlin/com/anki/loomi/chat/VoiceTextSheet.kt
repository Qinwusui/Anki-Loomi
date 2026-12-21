package com.anki.loomi.chat

import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.tooling.preview.Preview
import com.anki.loomi.designsystem.*
import com.anki.loomi.sync.ChatSource

/** 转写内容不交给消息正文、草稿或剪贴板。关闭后仍可从原气泡播放。 */
@Composable
internal fun VoiceTextSheet(view: VoiceTextView, send: (Intent) -> Unit): Unit {
    fun close(): Unit = send(Intent.Voice(VoiceAction.Close))
    val result = view.result
    FluentSheet("语音转文字 · 仅本机", ::close, Modifier.testTag("voiceText.sheet")) {
        Muted("普通话转写仅本人可见，仅供参考。关闭后可播放原语音。")
        when (result) {
            VoiceText.Checking -> Muted("正在检查本机模型…")
            VoiceText.NeedsModel, VoiceText.DownloadFailed -> {
                if (result == VoiceText.DownloadFailed) Text("下载或校验失败，请检查网络及可用空间。")
                Text("需从 Vosk 下载中文模型，约 41.9 MiB。解压时需约 110 MiB 空间，不上传录音。")
                val label = if (result == VoiceText.NeedsModel) "下载并转写" else "重试下载"
                FluentButton(label, ButtonStyle.Primary, Modifier.testTag("voiceText.download")) {
                    send(Intent.Voice(VoiceAction.Download(view.target)))
                }
            }
            VoiceText.Downloading -> Muted("正在下载并校验模型…")
            VoiceText.Recognizing -> Muted("正在读取语音并在本机转写…")
            VoiceText.Decode -> Text("无法解码这段语音，可重试获取原件。")
            VoiceText.Unavailable -> Text("无法读取语音，请检查网络后重试。")
            VoiceText.Engine -> Text("本机语音识别引擎暂不可用。")
            VoiceText.Empty -> Text("没有听清普通话。")
            is VoiceText.Found -> {
                Text(result.text, Modifier.testTag("voiceText.result"))
                TranslateButton(TranslateDirection.ToEnglish, "voiceText.translate") {
                    val voice = view.target
                    val target = TranslationTarget(voice.owner, voice.source, voice.id)
                    send(Intent.Translate(TranslationAction.Start(target)))
                }
            }
        }
        if (result is VoiceText.Failure) {
            Action("重试", "voiceText.retry") { send(Intent.Voice(VoiceAction.Read(view.target))) }
        }
        val busy = result == VoiceText.Checking || result == VoiceText.Downloading || result == VoiceText.Recognizing
        Action(if (busy) "取消" else "关闭", "voiceText.cancel", onClick = ::close)
    }
}

@Preview
@Composable
private fun VoiceTextPreview(): Unit {
    FluentGlassTheme {
        VoiceTextSheet(VoiceTextView(ChatVoice("u/p", ChatSource("m", 1), "a"), VoiceText.NeedsModel)) {}
    }
}
