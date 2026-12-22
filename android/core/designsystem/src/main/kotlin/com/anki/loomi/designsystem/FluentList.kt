package com.anki.loomi.designsystem

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.combinedClickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.NavigateNext
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Edit
import androidx.compose.material.icons.rounded.Favorite
import androidx.compose.material.icons.rounded.MoreHoriz
import androidx.compose.material3.DropdownMenu
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MenuDefaults
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * 统一的列表、导航及菜单行。主内容使用剩余空间，整行至少 48dp 高。
 *
 * @param title 主标题。
 * @param modifier 外部布局修饰符。
 * @param subtitle 可选说明，最多两行。
 * @param leadingIcon 可选的装饰图标。
 * @param iconTint 可选的图标语义色。
 * @param trailingText 行末的辅助文字。
 * @param badgeText 可选的行末徽标文字。
 * @param badgeTone 徽标语义色。
 * @param showChevron 是否显示指向阅读方向末端的导航箭头。
 * @param destructive 是否使用危险操作语义色。
 * @param enabled 是否允许触发整行操作。
 * @param tag 测试索引，动态或重名条目应传入独立业务索引。
 * @param trailing 行末自定义操作，位于导航箭头左侧，由调用方提供操作语义和索引。
 * @param onLongClick 可选的长按操作。
 * @param onClick 可选的点击操作。两个回调均为空时，该行仅用于展示。
 */
@Composable
fun FluentListRow(
    title: String,
    modifier: Modifier = Modifier,
    subtitle: String? = null,
    leadingIcon: ImageVector? = null,
    iconTint: Color? = null,
    trailingText: String? = null,
    badgeText: String? = null,
    badgeTone: Tone = Tone.Primary,
    showChevron: Boolean = false,
    destructive: Boolean = false,
    enabled: Boolean = true,
    tag: String? = null,
    trailing: (@Composable RowScope.() -> Unit)? = null,
    onLongClick: (() -> Unit)? = null,
    onClick: (() -> Unit)? = null,
): Unit {
    val p = LocalFluentPalette.current
    val emphasis = if (destructive) p.danger else p.textPrimary
    val titleColor = if (enabled) emphasis else emphasis.copy(alpha = .38f)
    val secondary = if (enabled) p.textSecondary else p.textSecondary.copy(alpha = .38f)
    val leading = iconTint ?: if (destructive) p.danger else p.primary
    val shape = RoundedCornerShape(12.dp)
    val interaction = when {
        onLongClick != null -> Modifier.clip(shape).combinedClickable(
            enabled = enabled, role = Role.Button, onLongClick = onLongClick, onClick = onClick ?: {},
        )
        onClick != null -> Modifier.clip(shape).clickable(enabled = enabled, role = Role.Button, onClick = onClick)
        else -> Modifier.semantics(mergeDescendants = true) {}
    }
    Row(
        modifier.fillMaxWidth().heightIn(min = 48.dp).testTag(tag ?: "list.row.$title")
            .then(interaction).padding(horizontal = 12.dp, vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (leadingIcon != null) {
            Icon(leadingIcon, null, Modifier.size(20.dp), tint = if (enabled) leading else leading.copy(alpha = leading.alpha * .38f))
        }
        Column(Modifier.weight(1f)) {
            Text(title, color = titleColor, style = MaterialTheme.typography.bodyLarge,
                maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (subtitle != null) {
                Text(subtitle, color = secondary, style = MaterialTheme.typography.bodyMedium,
                    maxLines = 2, overflow = TextOverflow.Ellipsis)
            }
        }
        if (trailingText != null) {
            Text(trailingText, Modifier.widthIn(max = 104.dp), color = secondary,
                style = MaterialTheme.typography.bodyMedium, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        if (badgeText != null) {
            PillBadge(badgeText, badgeTone, Modifier.widthIn(max = 88.dp))
        }
        trailing?.invoke(this)
        if (showChevron) {
            Icon(Icons.AutoMirrored.Rounded.NavigateNext, null, Modifier.size(18.dp), tint = secondary)
        }
    }
}

/**
 * 更多操作菜单中的不可变项目。
 *
 * @property label 可见文字与无障碍名称。
 * @property tag 稳定且在菜单内唯一的测试索引。
 * @property icon 可选的装饰图标。
 * @property destructive 是否使用危险操作语义色。
 * @property enabled 是否可点击。
 * @property showDividerAbove 是否在该项前绘制分隔线。
 * @property onClick 当菜单关闭后执行的操作。
 */
@Immutable
data class FluentMenuItem(
    val label: String,
    val tag: String,
    val icon: ImageVector? = null,
    val destructive: Boolean = false,
    val enabled: Boolean = true,
    val showDividerAbove: Boolean = false,
    val onClick: () -> Unit,
)

/**
 * 以轻量图标触发主题亚克力菜单，点击启用项时先收起菜单再执行操作。
 *
 * @param items 按展示顺序排列的项目，项目增删时由调用方传入新的列表快照。
 * @param modifier 锚点容器的布局修饰符。
 * @param tag 触发按钮的测试索引。
 * @param label 供无障碍服务朗读的按钮名称。
 * @param icon 触发按钮的图标。
 * @param tint 触发图标的语义色，空值使用主题色。
 * @param enabled 是否允许打开菜单。菜单为空时按钮自动禁用。
 */
@Composable
fun FluentMoreMenu(
    items: List<FluentMenuItem>,
    modifier: Modifier = Modifier,
    tag: String = "menu.more",
    label: String = "更多操作",
    icon: ImageVector = Icons.Rounded.MoreHoriz,
    tint: Color? = null,
    enabled: Boolean = true,
): Unit {
    var expanded by remember(enabled && items.isNotEmpty()) { mutableStateOf(false) }
    FluentMoreMenu(items, expanded, { expanded = it }, modifier, tag, label, icon, tint, enabled)
}

/**
 * 使用调用方控制的展开状态，供行尾点击和整行长按共用同一菜单。
 *
 * @param expanded 调用方请求展示菜单的状态。
 * @param onExpandedChange 点击触发器、选择菜单项或收起菜单时更新状态。
 */
@Composable
fun FluentMoreMenu(
    items: List<FluentMenuItem>,
    expanded: Boolean,
    onExpandedChange: (Boolean) -> Unit,
    modifier: Modifier = Modifier,
    tag: String = "menu.more",
    label: String = "更多操作",
    icon: ImageVector = Icons.Rounded.MoreHoriz,
    tint: Color? = null,
    enabled: Boolean = true,
): Unit {
    val p = LocalFluentPalette.current
    val canOpen = enabled && items.isNotEmpty()
    val visible = expanded && canOpen
    Box(modifier) {
        FluentIconButton(icon, label, tag, active = visible, tint = tint, enabled = canOpen) {
            onExpandedChange(true)
        }
        DropdownMenu(
            expanded = visible,
            onDismissRequest = { onExpandedChange(false) },
            shape = RoundedCornerShape(14.dp),
            containerColor = p.acrylicSurface.copy(alpha = .96f),
            tonalElevation = 0.dp,
            shadowElevation = 3.dp,
            border = BorderStroke(.5.dp, p.borderHighlight.copy(alpha = .62f)),
        ) {
            items.forEach { item ->
                if (item.showDividerAbove) {
                    HorizontalDivider(Modifier.padding(horizontal = 8.dp), color = p.textPrimary.copy(alpha = .10f))
                }
                val ink = if (item.destructive) p.danger else p.textPrimary
                val itemIcon = item.icon
                DropdownMenuItem(
                    modifier = Modifier.testTag(item.tag),
                    text = { Text(item.label, maxLines = 2, overflow = TextOverflow.Ellipsis) },
                    onClick = {
                        onExpandedChange(false)
                        item.onClick()
                    },
                    leadingIcon = if (itemIcon == null) null else {
                        { Icon(itemIcon, null, Modifier.size(18.dp)) }
                    },
                    enabled = item.enabled,
                    colors = MenuDefaults.itemColors(textColor = ink, leadingIconColor = ink),
                )
            }
        }
    }
}

/**
 * 轻量的筛选、预设或多选标签，使用受控选中状态。
 *
 * @param label 可见文字与无障碍名称。
 * @param selected 当前选中状态。
 * @param onClick 请求改变选中状态的操作。
 * @param modifier 外部布局修饰符。
 * @param icon 可选的装饰图标。
 * @param enabled 是否允许触发选择。
 * @param tag 测试索引，动态或重名标签应传入独立业务索引。
 */
@Composable
fun FluentChip(
    label: String,
    selected: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    icon: ImageVector? = null,
    enabled: Boolean = true,
    tag: String? = null,
): Unit {
    val p = LocalFluentPalette.current
    val accent = if (selected) p.primary else p.textSecondary
    val ink = if (enabled) accent else accent.copy(alpha = .38f)
    val fill = if (selected) p.primary.copy(alpha = if (enabled) .15f else .06f) else p.textPrimary.copy(alpha = .035f)
    val rim = if (selected) p.primary.copy(alpha = if (enabled) .30f else .12f) else p.borderHighlight.copy(alpha = .50f)
    Row(
        modifier.testTag(tag ?: "chip.$label").heightIn(min = 36.dp).clip(CircleShape)
            .background(fill).border(.5.dp, rim, CircleShape)
            .selectable(selected = selected, enabled = enabled, role = Role.Tab, onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 5.dp),
        horizontalArrangement = Arrangement.spacedBy(4.dp),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        if (icon != null) Icon(icon, null, Modifier.size(15.dp), tint = ink)
        Text(label, color = ink, fontSize = 12.sp, lineHeight = 18.sp, fontWeight = FontWeight.SemiBold,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}

@Preview(widthDp = 360, heightDp = 160)
@Composable
private fun FluentListRowPreview(): Unit {
    FluentGlassTheme {
        Column(Modifier.padding(8.dp)) {
            FluentListRow("收藏", subtitle = "查看共用收藏", leadingIcon = Icons.Rounded.Favorite,
                trailingText = "12 项", badgeText = "已同步", badgeTone = Tone.Success, showChevron = true, onClick = {})
            FluentListRow("删除收藏", leadingIcon = Icons.Rounded.DeleteOutline, destructive = true, onClick = {})
        }
    }
}

@Preview(widthDp = 240, heightDp = 100)
@Composable
private fun FluentMoreMenuPreview(): Unit {
    FluentGlassTheme {
        val items = remember {
            listOf(
                FluentMenuItem("编辑", "preview.menu.edit", Icons.Rounded.Edit, onClick = {}),
                FluentMenuItem("删除", "preview.menu.delete", Icons.Rounded.DeleteOutline,
                    destructive = true, showDividerAbove = true, onClick = {}),
            )
        }
        FluentMoreMenu(items)
    }
}

@Preview(widthDp = 280, heightDp = 80)
@Composable
private fun FluentChipPreview(): Unit {
    FluentGlassTheme {
        Row(Modifier.padding(12.dp), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            FluentChip("全部", selected = true, onClick = {})
            FluentChip("收藏", selected = false, onClick = {}, icon = Icons.Rounded.Favorite)
            FluentChip("已归档", selected = false, onClick = {}, enabled = false)
        }
    }
}
