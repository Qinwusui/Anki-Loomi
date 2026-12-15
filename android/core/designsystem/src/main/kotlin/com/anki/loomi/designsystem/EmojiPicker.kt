package com.anki.loomi.designsystem

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.imePadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

private data class EmojiCategory(val label: String, val emojis: List<String>)

private val EMOJI_CATEGORIES = listOf(
    EmojiCategory(
        "心动",
        listOf("❤️", "🥰", "😍", "😘", "💕", "💖", "💗", "💓", "💘", "💝", "🫶", "🫂", "🥹", "😚", "🌹", "💐", "💍", "✨", "🔥", "💯", "⭐"),
    ),
    EmojiCategory(
        "情绪",
        listOf("😂", "🤣", "😊", "😌", "😉", "😏", "🥺", "😢", "😭", "😮", "😲", "😳", "🤯", "🥳", "😎", "🤔", "😴", "🫠", "😤", "😡", "🙏"),
    ),
    EmojiCategory(
        "互动",
        listOf("👍", "👎", "👏", "🙌", "🤝", "👌", "✌️", "🤞", "🤟", "💪", "👀", "🎉", "🎊", "🎁", "🏆", "🎵", "🎧", "🎬", "📸", "💬", "🫡"),
    ),
    EmojiCategory(
        "生活",
        listOf("☕", "🧋", "🍰", "🍓", "🍑", "🍉", "🍜", "🍕", "🍺", "🥂", "🌙", "☀️", "🌈", "🌧️", "❄️", "🌸", "🍀", "✈️", "🚗", "🏠", "💤"),
    ),
    EmojiCategory(
        "趣玩",
        listOf("🐱", "🐶", "🐰", "🦊", "🐻", "🐼", "🐨", "🐸", "🦋", "🐣", "🦄", "👻", "🤖", "👾", "🎮", "🎲", "🧩", "⚽", "🏀", "🎸", "🎨"),
    ),
)

/** 通用毛玻璃任意表情表态弹层：分类精选网格 + 系统输入法自定义任意 Emoji。 */
@Composable
fun FluentEmojiPickerSheet(
    title: String = "选择表情表态",
    selectedEmojis: Set<String> = emptySet(),
    onSelect: (String) -> Unit,
    onDismiss: () -> Unit,
) {
    val p = LocalFluentPalette.current
    var categoryIndex by rememberSaveable { mutableStateOf(0) }
    var custom by rememberSaveable { mutableStateOf("") }
    val activeCategory = EMOJI_CATEGORIES[categoryIndex.coerceIn(0, EMOJI_CATEGORIES.lastIndex)]
    val normalized = custom.trim()
    val tooLong = normalized.toByteArray(Charsets.UTF_8).size > 32

    FluentSheet(title, onDismiss, Modifier.testTag("emoji.picker.sheet")) {
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
        ) {
            EMOJI_CATEGORIES.forEachIndexed { idx, cat ->
                val active = idx == categoryIndex
                Text(
                    cat.label,
                    Modifier.clip(CircleShape)
                        .background(if (active) p.primary.copy(alpha = 0.20f) else p.cardSurface.copy(alpha = 0.72f))
                        .border(1.dp, if (active) p.primary.copy(alpha = 0.65f) else p.borderHighlight.copy(alpha = 0.35f), CircleShape)
                        .clickable { categoryIndex = idx }
                        .padding(horizontal = 13.dp, vertical = 6.dp),
                    color = if (active) p.primary else p.textSecondary,
                    fontSize = 12.5.sp,
                    fontWeight = FontWeight.SemiBold,
                )
            }
        }

        Column(verticalArrangement = Arrangement.spacedBy(6.dp)) {
            activeCategory.emojis.chunked(7).forEach { row ->
                Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    row.forEach { emoji ->
                        val selected = emoji in selectedEmojis
                        Box(
                            Modifier.weight(1f)
                                .aspectRatio(1f)
                                .clip(RoundedCornerShape(12.dp))
                                .background(if (selected) p.primary.copy(alpha = 0.20f) else p.cardSurface.copy(alpha = 0.56f))
                                .border(
                                    1.dp,
                                    if (selected) p.primary.copy(alpha = 0.55f) else p.borderHighlight.copy(alpha = 0.24f),
                                    RoundedCornerShape(12.dp),
                                )
                                .clickable { onSelect(emoji) },
                            contentAlignment = Alignment.Center,
                        ) {
                            Text(emoji, fontSize = 22.sp)
                        }
                    }
                    repeat(7 - row.size) { Spacer(Modifier.weight(1f)) }
                }
            }
        }

        Row(
            Modifier.fillMaxWidth().imePadding(),
            horizontalArrangement = Arrangement.spacedBy(8.dp),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            FluentInput("输入或粘贴任意系统 Emoji…", custom, Modifier.weight(1f).testTag("emoji.picker.custom")) {
                custom = it
            }
            FluentButton(
                "表态",
                ButtonStyle.Primary,
                Modifier.testTag("emoji.picker.submit"),
                enabled = normalized.isNotEmpty() && !tooLong,
            ) {
                onSelect(normalized)
            }
        }
        if (tooLong) Muted("单个表情最多 32 字节")
    }
}
