package com.anki.loomi.chat

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.CalendarToday
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.Close
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.key
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.anki.loomi.designsystem.ButtonStyle
import com.anki.loomi.designsystem.CycleGlossary
import com.anki.loomi.designsystem.CycleText
import com.anki.loomi.designsystem.FluentButton
import com.anki.loomi.designsystem.FluentGlassTheme
import com.anki.loomi.designsystem.FluentSheet
import com.anki.loomi.designsystem.Heading
import com.anki.loomi.designsystem.IconPill
import com.anki.loomi.designsystem.LocalFluentPalette
import com.anki.loomi.designsystem.LocalMember
import com.anki.loomi.designsystem.Muted
import com.anki.loomi.model.CycleCard
import com.anki.loomi.model.CycleCardItem
import com.anki.loomi.model.cycleCardLabel

/** 投屏、暂停时立即隐藏，不等待服务端或异步列表刷新。 */
internal val LocalCycleHidden = staticCompositionLocalOf { false }

/** 仅引用当前页面获准展示的历史数据，详情不保存副本。 */
@Immutable
internal data class CycleHistoryUi(
    val hidden: Boolean,
    val online: Boolean,
    val loading: Boolean,
    val cards: Map<String, CycleCard>,
)

/** 未核验、暂停或离线时 [card] 为空。保留占位和移除操作，不传递令牌。 */
@Immutable
internal data class CycleDraftUi(
    val card: CycleCard?,
    val hidden: Boolean,
    val online: Boolean,
    val sending: Boolean,
) {
    /** 仅可发送当前核验成功且完整可见的卡片。 */
    val canSend: Boolean get() = card != null && online && !hidden && !sending
}

/** 卡片与普通消息使用独立点击节点，发送中和待核验阶段不可点击。 */
@Composable
internal fun CycleSendButton(draft: CycleDraftUi, tag: String, onSend: () -> Unit): Unit {
    FluentButton(if (draft.sending) "发送中" else "发送卡片", ButtonStyle.Primary,
        Modifier.testTag(tag), enabled = draft.canSend, onClick = onSend)
}

/** 卡片归属由数据所有人决定，不能从气泡方向推断。 */
@Composable
private fun cardTitle(card: CycleCard): String {
    val owner = if (card.ownerId == LocalMember.current.uid) "我的" else "伴侣的"
    return owner + if (card.date.isBlank()) "周期统计与预测" else "日历 · ${card.date}"
}

/** 复用词条解释，仅标签含链接。服务端值按纯文本显示，避免被当成 Markdown。 */
@Composable
private fun CycleFields(card: CycleCard, tag: String): Unit {
    val p = LocalFluentPalette.current
    CycleGlossary {
        Column(Modifier.fillMaxWidth(), verticalArrangement = Arrangement.spacedBy(5.dp)) {
            card.items.forEach { item ->
                Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(10.dp), Alignment.CenterVertically) {
                    CycleText(cycleCardLabel(item.field), Modifier.weight(.42f).testTag("$tag.${item.field}"))
                    Text(item.value, Modifier.weight(.58f), color = p.textPrimary, fontSize = 13.sp,
                        lineHeight = 21.sp, fontWeight = FontWeight.Medium)
                }
            }
            if (card.items.any { it.field == "expected" || it.field == "ovulation" || it.field == "fertile" }) {
                CycleText("预测仅供参考，不能作为避孕或医学判断的依据。")
            }
            Muted(if (card.snapshot) "发送时的快照，关闭共享后仍可查看，直到撤回消息。"
                else "仅显示当前仍获授权且记录未变的内容。")
        }
    }
}

/** 普通输入框内 [compact] 限定滚动高度，全屏编辑时与附言一起滚动。 */
@Composable
internal fun CycleDraftPreview(
    draft: CycleDraftUi,
    tag: String,
    onClear: () -> Unit,
    compact: Boolean = true,
): Unit {
    val p = LocalFluentPalette.current
    val shape = RoundedCornerShape(14.dp)
    val card = draft.card
    Column(
        Modifier.fillMaxWidth().testTag(tag).clip(shape).background(p.primary.copy(.08f))
            .border(1.dp, p.borderHighlight.copy(.42f), shape).padding(horizontal = 10.dp, vertical = 5.dp),
    ) {
        Row(Modifier.fillMaxWidth(), Arrangement.spacedBy(6.dp), Alignment.CenterVertically) {
            Icon(Icons.Rounded.CalendarToday, null, Modifier.size(17.dp), tint = p.primary)
            Heading(if (card != null) cardTitle(card) else "日历卡片", Modifier.weight(1f))
            if (!draft.sending) IconPill(Icons.Rounded.Close, "移除待发卡片", "$tag.cancel", onClick = onClear)
        }
        if (card != null) {
            val body = if (compact) Modifier.heightIn(max = 116.dp).verticalScroll(rememberScrollState()) else Modifier
            Column(body) {
                CycleFields(card, tag)
            }
        } else {
            Muted(when {
                draft.hidden -> "已隐藏卡片内容，暂停发送"
                !draft.online -> "离线时隐藏内容，联网后请手动发送"
                else -> "正在核对内容与查看权限…"
            })
        }
    }
}

/** 详情从当前气泡直接读取，权限失效、撤回、离屏或断网时整段移出组合。 */
@Composable
internal fun CycleBubble(id: String, history: CycleHistoryUi, ink: Color): Unit {
    val card = if (history.online && !history.hidden) history.cards[id] else null
    val shape = RoundedCornerShape(13.dp)
    val tag = "msg.cycle.$id"
    val panel = Modifier.testTag(tag).clip(shape).background(ink.copy(.09f))
        .border(1.dp, ink.copy(.18f), shape)
    if (card == null) {
        val message = when {
            history.hidden -> "卡片内容已隐藏"
            !history.online -> "联网后可查看日历卡片"
            history.loading -> "正在核对查看权限…"
            else -> "内容已不可查看"
        }
        Text(message, panel.padding(12.dp), color = ink, fontSize = 13.sp)
        return
    }
    var expanded by remember(id) { mutableStateOf(false) }
    val title = cardTitle(card)
    Column(
        panel.clickable(onClickLabel = "查看日历卡片详情", role = Role.Button) { expanded = true }.padding(11.dp),
        verticalArrangement = Arrangement.spacedBy(5.dp),
    ) {
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalAlignment = Alignment.CenterVertically) {
            Icon(Icons.Rounded.CalendarToday, null, Modifier.size(16.dp), tint = ink)
            Text(title, Modifier.weight(1f, fill = false), color = ink, fontSize = 13.sp,
                fontWeight = FontWeight.SemiBold)
            Icon(Icons.Rounded.ChevronRight, null, Modifier.size(18.dp), tint = ink)
        }
        val summary = remember(card) { card.items.take(2) }
        summary.forEach { item ->
            Text("${cycleCardLabel(item.field)}  ${item.value}", color = ink, fontSize = 13.sp,
                maxLines = 2, overflow = TextOverflow.Ellipsis)
        }
        if (summary.any { it.field == "expected" || it.field == "ovulation" || it.field == "fertile" }) {
            Text("预测仅供参考，不能据此避孕", fontSize = 12.sp, color = ink)
        }
        val scope = if (card.snapshot) "发送时快照" else "按当前授权显示"
        Text("$scope · 查看 ${card.items.size} 项", fontSize = 12.sp, color = ink.copy(.88f))
    }
    if (expanded) {
        FluentSheet(title, { expanded = false }, Modifier.testTag("chat.cycle.detail")) {
            // 部分权限收回时重建词条解释，避免弹层保留已被移除的字段名。
            key(card) { CycleFields(card, "chat.cycle.detail") }
        }
    }
}

/** 用示例数据检查卡片、附言上方预览与离线提示。 */
@Preview
@Composable
private fun CycleCardPreview(): Unit {
    val card = remember { CycleCard("example", "", listOf(CycleCardItem("average_cycle", "28 天")), true) }
    FluentGlassTheme {
        Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
            CycleDraftPreview(CycleDraftUi(card, false, true, false), "example", {})
            CycleSendButton(CycleDraftUi(card, false, true, false), "example.send") {}
            CycleDraftPreview(CycleDraftUi(null, false, false, false), "offline", {})
            CycleBubble("preview", CycleHistoryUi(false, true, false, mapOf("preview" to card)),
                LocalFluentPalette.current.textPrimary)
        }
    }
}
