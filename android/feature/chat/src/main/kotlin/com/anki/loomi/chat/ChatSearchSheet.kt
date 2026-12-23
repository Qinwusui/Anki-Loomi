package com.anki.loomi.chat

import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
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
    FluentSheet("搜索聊天记录", { send(Intent.Search(false)) }, Modifier.testTag("chat.search.sheet"),
        onBack = if (expanded) { { expanded = false } } else null,
        headerActions = {
            FluentMoreMenu(tag = "chat.search.menu", items = listOf(
                FluentMenuItem("重置", "chat.search.reset") { edit(SearchFilters()) },
            ))
        },
    ) {
        FluentInput("关键词、附件名或卡片内容", filters.keyword, Modifier.testTag("chat.searchInput")) {
            send(Intent.Search(true, it))
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            SearchSender.entries.forEach { sender ->
                FluentChip(sender.label, filters.sender == sender, onClick = { edit(filters.copy(sender = sender)) },
                    tag = "chat.search.sender.$sender")
            }
        }
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
            SearchType.entries.forEach { type ->
                FluentChip(type.label, filters.type == type, onClick = { edit(filters.copy(type = type)) },
                    tag = "chat.search.type.$type")
            }
        }
        if (!expanded) FluentListRow("日期和金额", tag = "chat.search.more", showChevron = true) { expanded = true }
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
                FluentListRow("重试", tag = "chat.search.retry") { edit(filters) }
            }
            view.loading -> Muted("正在搜索本机记录…")
            view.page.hits.isEmpty() -> Muted("本机没有符合条件的消息")
            else -> Muted("本机记录 · 点按结果定位原消息")
        }
        view.page.hits.forEach { hit ->
            key(hit.id) {
                if (!needsUnlock(hit.area)) FluentListRow(hit.label, subtitle = hit.preview,
                    tag = "chat.search.hit.${hit.id}", showChevron = true) { send(Intent.SearchResult(hit.id)) }
            }
        }
        if (!view.loading && (view.cursors.isNotEmpty() || view.page.next != null)) {
            Row {
                FluentButton("上一页", ButtonStyle.Ghost, Modifier.weight(1f).testTag("chat.search.newer"),
                    enabled = view.cursors.isNotEmpty()) { send(Intent.SearchPageChange(older = false)) }
                FluentButton("下一页", ButtonStyle.Ghost, Modifier.weight(1f).testTag("chat.search.older"),
                    enabled = view.page.next != null) { send(Intent.SearchPageChange(older = true)) }
            }
        }
    }
}

@Preview @Composable
private fun ChatSearchPreview(): Unit {
    FluentGlassTheme { ChatSearchSheet(SearchView()) {} }
}
