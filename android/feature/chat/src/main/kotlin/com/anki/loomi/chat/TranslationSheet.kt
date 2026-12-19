package com.anki.loomi.chat

import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.anki.loomi.designsystem.*
import com.anki.loomi.sync.ChatSource

/** 官方原图仅按主题切换，不重新着色、裁剪或拼接文字。 */
@Composable
private fun GoogleAttribution(): Unit {
    val image = if (LocalFluentPalette.current.dark) R.drawable.google_translate_white else R.drawable.google_translate
    LoomiImage(image, "Google Translate", Modifier.width(176.dp).height(16.dp))
}

/** 点击前可见目标语言和翻译提供方。 */
@Composable
internal fun TranslateButton(direction: TranslateDirection, tag: String, onClick: () -> Unit): Unit {
    Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
        FluentButton("用 Google 译成${direction.destination}", ButtonStyle.Tonal,
            Modifier.fillMaxWidth().heightIn(min = 48.dp).testTag(tag), onClick = onClick)
        GoogleAttribution()
    }
}

/** 机器译文只按纯文本显示，不解析为可执行链接或 Markdown 附件。 */
@Composable
internal fun TranslationSheet(view: TranslationView, send: (Intent) -> Unit): Unit {
    fun dispatch(action: TranslationAction): Unit = send(Intent.Translate(action))
    fun close(): Unit = dispatch(TranslationAction.Close)
    val target = view.target
    val direction = view.direction
    val result = view.result
    val busy = result == TranslationResult.Checking || result == TranslationResult.Downloading ||
        result == TranslationResult.Translating
    FluentSheet("中英互译 · 仅本机", ::close, Modifier.testTag("translation.sheet")) {
        Muted("${direction.source} → ${direction.destination} · 仅本人可见，机器翻译仅供参考。")
        GoogleAttribution()
        when (result) {
            TranslationResult.Checking -> Muted("正在检查本机语言模型…")
            TranslationResult.NeedsModel, TranslationResult.DownloadFailed -> {
                if (result == TranslationResult.DownloadFailed) Text("模型下载失败，请检查网络和可用空间。")
                Text("需从 Google 下载约 30 MB 的中英互译模型，之后可离线使用。原文不会上传。")
                val label = if (result == TranslationResult.NeedsModel) "下载并翻译" else "重试下载"
                FluentButton(label, ButtonStyle.Primary, Modifier.testTag("translation.download")) {
                    dispatch(TranslationAction.Download(target))
                }
            }
            TranslationResult.Downloading -> Muted("正在下载语言模型。取消翻译后，系统可能继续下载模型。")
            TranslationResult.Translating -> Muted("正在本机翻译…")
            TranslationResult.Failed -> {
                Text("本机翻译暂不可用。")
                Action("重试翻译", "translation.retry") { dispatch(TranslationAction.Retry(target)) }
            }
            is TranslationResult.Found -> {
                if (!view.showOriginal) Text(result.text, Modifier.testTag("translation.result"))
                Action(if (view.showOriginal) "查看译文" else "切回原文", "translation.toggle") {
                    dispatch(TranslationAction.Toggle(target))
                }
            }
        }
        if (result !is TranslationResult.Found || view.showOriginal) {
            Muted(if (target.voiceId == null) "原文" else "转写原文")
            Text(view.original, Modifier.testTag("translation.original"))
        }
        if (!busy) {
            Action("换方向 · 用 Google 译成${direction.source}", "translation.reverse") {
                dispatch(TranslationAction.Reverse(target))
            }
        }
        Action(if (busy) "取消翻译" else "关闭翻译", "translation.close", onClick = ::close)
    }
}

@Preview
@Composable
private fun TranslationPreview(): Unit {
    FluentGlassTheme {
        TranslationSheet(TranslationView(TranslationTarget("u/p", ChatSource("m", 1)),
            "晚安", TranslateDirection.ToEnglish, TranslationResult.Found("Good night"))) {}
    }
}
