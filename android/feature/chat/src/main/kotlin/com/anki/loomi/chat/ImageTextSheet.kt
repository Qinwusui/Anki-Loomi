package com.anki.loomi.chat

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.ContentCopy
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.tooling.preview.Preview
import com.anki.loomi.designsystem.*
import com.anki.loomi.model.formatMoneyCents
import com.anki.loomi.sync.ChatSource
import com.anki.loomi.sync.ImageText

/** 本人查看原文，主动复制或选择单笔进入已有的可编辑核对界面。 */
@Composable
internal fun ImageTextSheet(view: ImageTextView, send: (Intent) -> Unit): Unit {
    fun act(action: ImageAction): Unit = send(Intent.Image(action))
    val target = view.target
    val result = view.result
    FluentSheet("图片文字 · 仅本机", { act(ImageAction.Close) }, Modifier.testTag("imageText.sheet"),
        headerActions = {
            if (result is ImageText.Found) FluentIconButton(Icons.Rounded.ContentCopy, "复制文字", "imageText.copy") {
                act(ImageAction.Copy(target))
            }
        },
    ) {
        if (view.note.isNotBlank()) Muted(view.note)
        when (result) {
            null -> if (view.note.isBlank()) {
                Muted("正在读取原图并在本机识别…")
                return@FluentSheet
            }
            ImageText.Empty -> Text("未识别到文字，请换一张清晰的图片")
            ImageText.Decode -> Text("图片解码失败，请检查原图是否完整")
            ImageText.Model -> Text("本机文字识别模型暂不可用，可以重试或手填账单")
            is ImageText.Found -> {
                if (result.payments.size > 1) Muted("请选择一笔核对。每条消息可关联一笔账单。")
                for ((index, row) in result.payments.withIndex()) {
                    val direction = if (row.kind(null) == "income") "收入" else "支出"
                    val prefix = if (result.payments.size > 1) "第${index + 1}笔 · " else ""
                    FluentListRow("${prefix}转入账单草稿", subtitle = "$direction ¥${formatMoneyCents(row.cents)}",
                        tag = "imageText.bill.$index", showChevron = true) {
                        act(ImageAction.Bill(target, index))
                    }
                }
            }
        }
        if (result !is ImageText.Found) {
            FluentListRow("重试", tag = "imageText.retry") { act(ImageAction.Read(target)) }
        }
        if (result !is ImageText.Found || result.payments.isEmpty()) {
            FluentListRow("手填账单草稿", tag = "imageText.manual", showChevron = true) { act(ImageAction.Bill(target, null)) }
        }
        if (result is ImageText.Found) Text(result.text, Modifier.testTag("imageText.result"))
    }
}

@Preview
@Composable
private fun ImageTextPreview(): Unit {
    FluentGlassTheme {
        ImageTextSheet(ImageTextView(ChatImage("u/p", ChatSource("m", 1), "a"), ImageText.Empty)) {}
    }
}
