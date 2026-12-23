package com.anki.loomi.designsystem

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Reply
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.ProvidableCompositionLocal
import androidx.compose.runtime.compositionLocalOf
import androidx.compose.runtime.remember
import androidx.compose.ui.tooling.preview.Preview

/** 各业务入口只传入来源，选择、预览和发送均由聊天宿主处理。 */
class ChatLinkLauncher(
    val browse: () -> Unit,
    val quote: (source: String, id: String) -> Unit,
    val view: (source: String, id: String) -> Unit,
    val quoteOrLegacy: (source: String, id: String, legacy: () -> Unit) -> Unit,
)

/** 投屏、未配对和冷静期不注入操作。 */
val LocalChatLinks: ProvidableCompositionLocal<ChatLinkLauncher?> = compositionLocalOf { null }

/**
 * 当聊天宿主可用时，生成收进更多操作菜单的「引用到聊天」菜单项。
 *
 * @param source 被引用条目的业务来源。
 * @param id 被引用条目的标识，也用于生成稳定的测试索引 `reference.$source.$id`。
 * @param label 菜单项显示文字，默认「引用到聊天」。
 * @param showDividerAbove 是否在该项前显示分隔线。
 * @return 可用的菜单项；聊天宿主不可用时返回 `null`。
 */
@Composable
fun rememberChatLinkMenuItem(
    source: String,
    id: String,
    label: String = "引用到聊天",
    showDividerAbove: Boolean = false,
): FluentMenuItem? {
    val links = LocalChatLinks.current ?: return null
    return remember(links, source, id, label, showDividerAbove) {
        FluentMenuItem(
            label = label,
            tag = "reference.$source.$id",
            icon = Icons.AutoMirrored.Rounded.Reply,
            showDividerAbove = showDividerAbove,
        ) { links.quote(source, id) }
    }
}

/**
 * 使用轻量图标打开聊天引用，聊天宿主可用时才显示入口。
 *
 * @param source 被引用条目的业务来源。
 * @param id 被引用条目的标识，也是测试索引的一部分。
 */
@Composable
fun LinkToChat(source: String, id: String): Unit {
    val links = LocalChatLinks.current ?: return
    FluentIconButton(Icons.AutoMirrored.Rounded.Reply, "引用到聊天", "reference.$source.$id") {
        links.quote(source, id)
    }
}

@Preview(widthDp = 72, heightDp = 72)
@Composable
private fun LinkToChatPreview(): Unit {
    FluentGlassTheme {
        CompositionLocalProvider(LocalChatLinks provides ChatLinkLauncher({}, { _, _ -> }, { _, _ -> }, { _, _, _ -> })) {
            LinkToChat("preview", "item")
        }
    }
}
