package com.anki.loomi.designsystem

import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.Reply
import androidx.compose.runtime.Composable
import androidx.compose.runtime.ProvidableCompositionLocal
import androidx.compose.runtime.compositionLocalOf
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

/** 统一的跨业务引用入口。 */
@Composable
fun LinkToChat(source: String, id: String): Unit {
    val links = LocalChatLinks.current ?: return
    IconPill(Icons.AutoMirrored.Rounded.Reply, "引用到聊天", "reference.$source.$id") { links.quote(source, id) }
}

@Preview
@Composable
private fun LinkToChatPreview() {
    FluentGlassTheme { IconPill(Icons.AutoMirrored.Rounded.Reply, "引用到聊天", "reference.preview") {} }
}
