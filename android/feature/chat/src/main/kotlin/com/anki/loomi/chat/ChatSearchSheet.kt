package com.anki.loomi.chat

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.anki.loomi.designsystem.*
import com.anki.loomi.model.LockArea

/** 展示单页本机摘要。打开期间暂停时间线已读，点击后才返回原消息。 */
@Composable
internal fun ChatSearchSheet(view: SearchView, send: (Intent) -> Unit): Unit {
    val filters = view.filters
    var expanded by remember { mutableStateOf(false) }
    fun edit(value: SearchFilters): Unit = send(Intent.FilterSearch(value))
    FluentSheet("搜索聊天记录", { send(Intent.Search(false)) }, Modifier.testTag("chat.search.sheet")) {
        FluentInput("关键词、附件名或卡片内容", filters.keyword, Modifier.testTag("chat.searchInput")) {
            send(Intent.Search(true, it))
        }
        Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            SearchSender.entries.forEach { sender ->
                val active = filters.sender == sender
                FluentButton(sender.label, if (active) ButtonStyle.Primary else ButtonStyle.Ghost,
                    Modifier.weight(1f).heightIn(min = 48.dp).testTag("chat.search.sender.$sender")
                        .semantics { selected = active }) {
                    edit(filters.copy(sender = sender))
                }
            }
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            SearchType.entries.forEach { type ->
                val active = filters.type == type
                FluentButton(type.label, if (active) ButtonStyle.Primary else ButtonStyle.Ghost,
                    Modifier.heightIn(min = 48.dp).testTag("chat.search.type.$type").semantics { selected = active }) {
                    edit(filters.copy(type = type))
                }
            }
        }
        Row {
            FluentButton(if (expanded) "收起日期和金额" else "日期和金额", ButtonStyle.Tonal,
                Modifier.weight(1f).heightIn(min = 48.dp).testTag("chat.search.more")) { expanded = !expanded }
            FluentButton("重置", ButtonStyle.Ghost, Modifier.heightIn(min = 48.dp).testTag("chat.search.reset")) {
                edit(SearchFilters())
            }
        }
        if (expanded) {
            Muted("按本地发送日期筛选，含首尾两天。留空不限，格式为 YYYY-MM-DD。")
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FluentInput("开始日期", filters.from, Modifier.weight(1f).testTag("chat.search.from")) {
                    edit(filters.copy(from = it))
                }
                FluentInput("结束日期", filters.until, Modifier.weight(1f).testTag("chat.search.until")) {
                    edit(filters.copy(until = it))
                }
            }
            Muted("仅匹配引用的流水卡片。金额精确到分，币种留空时匹配所有币种。")
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                FluentInput("金额，如 12.50", filters.amount, Modifier.weight(1f).testTag("chat.search.amount")) {
                    edit(filters.copy(amount = it))
                }
                FluentInput("币种，如 CNY", filters.currency, Modifier.weight(1f).testTag("chat.search.currency")) {
                    edit(filters.copy(currency = it))
                }
            }
        } else {
            val summary = remember(filters) {
                listOfNotNull(filters.from.takeIf { it.isNotBlank() }?.let { "从 $it" },
                    filters.until.takeIf { it.isNotBlank() }?.let { "至 $it" },
                    filters.currency.takeIf { it.isNotBlank() }, filters.amount.takeIf { it.isNotBlank() })
                    .joinToString(" ")
            }
            if (summary.isNotEmpty()) Muted(summary)
        }
        // 常驻验证入口与命中数无关。权限切换的同一帧即隐藏先前的整页和翻页操作。
        needsUnlock(LockArea.Ledger)
        needsUnlock(LockArea.Album)
        if (view.access != LocalLock.current.searchAccess()) return@FluentSheet
        when {
            view.error.isNotEmpty() -> {
                Text(view.error, Modifier.testTag("chat.search.error"))
                FluentButton("重试", ButtonStyle.Tonal, Modifier.testTag("chat.search.retry")) { edit(filters) }
            }
            view.loading -> Muted("正在搜索本机记录…")
            view.page.hits.isEmpty() -> Muted("本机没有符合条件的消息")
            else -> Muted("本机记录 · 点按结果定位原消息")
        }
        view.page.hits.forEach { hit ->
            key(hit.id) {
                if (!needsUnlock(hit.area)) GlassCard(hit.label, "chat.search.hit.${hit.id}",
                    Modifier.clickable(onClickLabel = "定位原消息", role = Role.Button) {
                        send(Intent.SearchResult(hit.id))
                    }) {
                    Text(hit.preview, maxLines = 2, overflow = TextOverflow.Ellipsis)
                }
            }
        }
        if (!view.loading && (view.cursors.isNotEmpty() || view.page.next != null)) {
            Row {
                FluentButton("上一页", ButtonStyle.Ghost, Modifier.weight(1f).testTag("chat.search.newer"),
                    enabled = view.cursors.isNotEmpty()) { send(Intent.SearchPageChange(older = false)) }
                FluentButton("下一页", ButtonStyle.Tonal, Modifier.weight(1f).testTag("chat.search.older"),
                    enabled = view.page.next != null) { send(Intent.SearchPageChange(older = true)) }
            }
        }
    }
}

@Preview @Composable
private fun ChatSearchPreview(): Unit {
    FluentGlassTheme { ChatSearchSheet(SearchView()) {} }
}
