package com.anki.loomi.chat

import androidx.compose.animation.animateContentSize
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.anki.loomi.designsystem.*
import com.anki.loomi.model.BotIdentity
import com.anki.loomi.model.ChatCard

/** 共同结果没有个人发送者。展开只读已发快照，避免跳到另一个决定或重新请求 AI。 */
@Composable
internal fun SharedBotCard(card: ChatCard, id: String, time: String, highlighted: Boolean, modifier: Modifier = Modifier): Unit {
    val decision = card.kind == "decision"
    val reference = card.kind == "reference"
    val palette = LocalFluentPalette.current
    var expanded by rememberSaveable(id) { mutableStateOf(false) }
    val expandable = !reference && (card.unselected.size > 2 || card.body.isNotBlank())
    val toggle = if (expandable) Modifier.clickable(onClickLabel = if (expanded) "收起" else "查看完整内容") {
        expanded = !expanded
    } else Modifier
    Box(Modifier.fillMaxWidth().padding(horizontal = 12.dp, vertical = 7.dp), contentAlignment = Alignment.Center) {
        GlassCard("", "chat.card.$id", modifier.widthIn(max = 460.dp).then(toggle).animateContentSize(),
            accentColor = if (highlighted) palette.loveAccent else palette.primary) {
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(7.dp)) {
                if (!decision) GradientAvatar(card.bot.display.takeLast(1), 28.dp)
                Text(if (decision) "一起决定 · 双方已确认" else card.bot.display,
                    modifier = Modifier.weight(1f), fontWeight = FontWeight.SemiBold,
                    color = palette.primary, fontSize = 13.sp)
                Muted(time)
            }
            if (reference) {
                ReferenceCard(card.source, card.sourceId, card.title, card.body)
                return@GlassCard
            }
            Heading(card.title)
            if (decision) {
                Text("已选　" + card.selected, color = palette.primary, fontWeight = FontWeight.Bold)
                if (card.unselected.isNotEmpty()) {
                    val shown = if (expanded) card.unselected else card.unselected.take(2)
                    Muted("未选　" + shown.joinToString("、") +
                        if (shown.size < card.unselected.size) " 等 ${card.unselected.size} 项" else "")
                }
                if (card.pending) Muted("AI 评价生成中…")
                if (card.body.isNotBlank()) Muted("AI 评价")
            }
            if (card.body.isNotBlank()) {
                Text(card.body, color = palette.textPrimary, lineHeight = 22.sp,
                    maxLines = if (expanded) Int.MAX_VALUE else 4, overflow = TextOverflow.Ellipsis)
            }
            if (expandable && (card.body.length > 34 || card.body.count { it == '\n' } > 2 || card.unselected.size > 2)) {
                Text(if (expanded) "收起" else "查看完整内容", Modifier.testTag("chat.card.expand.$id"),
                    color = palette.primary, fontSize = 13.sp, fontWeight = FontWeight.Medium)
            }
        }
    }
}

@Preview
@Composable
private fun ResultCardPreview(): Unit = FluentGlassTheme {
    SharedBotCard(ChatCard(BotIdentity.Xuan, "decision", "周末去哪儿？", "傍晚沿湖走走，带上喜欢的饮料。",
        "湖边野餐", listOf("看展", "骑行", "看电影")), "sample", "10:00", false)
}
