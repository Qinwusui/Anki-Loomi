package com.anki.loomi.chat

import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import com.anki.loomi.designsystem.*
import com.anki.loomi.model.ChatStar

/** 首次输入时固定来源版本。刷新只能带来候选，不能替换用户核对过的版本。 */
private data class TagEdit(val original: ChatStar?, val tags: String)

/** 切换范围时重置输入。每次只渲染一页，避免长收藏列表撑满弹层。 */
@Composable
internal fun StarSheet(view: StarView, send: (Intent) -> Unit, gifEntry: (@Composable () -> Unit)? = null): Unit {
    fun submit(action: StarAction): Unit = send(Intent.Stars(action))
    val target = view.target
    var folder by remember { mutableStateOf(false) }
    var filter by remember { mutableStateOf("") }
    val gif = view.gif
    var group by remember(folder) { mutableStateOf<String?>(null) }
    var limit by remember(folder, filter, group) { mutableIntStateOf(12) }
    val shared = if (view.selected && target != null) target.shared else folder
    val enabled = !view.busy
    val ready = view.access == StarAccess.Online
    val checking = view.access == StarAccess.Checking
    FluentSheet(if (gif == null) "聊天收藏" else "GIF 制作与收藏", { submit(StarAction.Close) }, Modifier.testTag("chat.stars.sheet"),
        sheetGesturesEnabled = enabled,
        onBack = if (target != null && enabled) { { submit(StarAction.Edit(null)) } } else null,
        headerActions = {
            FluentMoreMenu(tag = "chat.stars.menu", items = listOf(
                FluentMenuItem("刷新收藏", "chat.stars.refresh", enabled = enabled && !checking) { submit(StarAction.Refresh) },
            ))
        },
    ) {
        if (gif != null && target == null) gifEntry?.invoke()
        if (!view.selected) FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            for (scope in listOf(false, true)) {
                FluentChip(if (scope) "共同收藏" else "个人收藏", shared == scope,
                    tag = "chat.stars.scope.$scope", enabled = enabled, onClick = {
                        folder = scope
                        filter = ""
                    })
            }
        }
        Text(if (shared) "共同收藏和标签同步后双方可见、可改" else "个人收藏和标签仅你可见")
        if (checking) Text("正在核对撤回与收藏…")
        if (view.access == StarAccess.Local) Text("暂未连接收藏服务。离线时无法核对撤回，新增仅保存在本机，联网后可逐条确认同步。")
        if (view.error.isNotEmpty()) Text(view.error)
        if (target != null) {
            val existing = view.items.firstOrNull {
                it.star.message == target.message && it.star.shared == shared &&
                    (!view.selected || it.star.local == target.local)
            }
            val old = existing?.star
            val base = old ?: ChatStar(target.message, target.seq, shared, "")
            var draft by remember(target, shared) { mutableStateOf<TagEdit?>(null) }
            val edit = draft
            val tags = edit?.tags ?: base.tags
            val changed = edit != null && edit.original != old
            val conflict = view.items.conflict(base)
            val editable = enabled && !checking && (ready || base.local)
            if (!checking && old != null) Text("${if (old.local) "仅本机" else if (ready) "已同步" else "上次同步"} · ${existing.preview}")
            if (!changed && view.selected && old == null) {
                Text("收藏已变化，请返回列表核对")
            } else {
                val label = if (gif != null || existing?.gif == true) "GIF 分组（空格分隔，可填多组）" else "标签（可选，空格分隔）"
                FluentInput(label, tags, Modifier.testTag("chat.stars.tags")) {
                    if (editable && it.length <= 100 && it.none(Char::isISOControl)) {
                        draft = edit?.copy(tags = it) ?: TagEdit(old, it)
                    }
                }
                val row = base.copy(tags = tags.trim())
                val local = !ready || old?.local == true
                if (changed) {
                    Text("你的输入：${row.tags.ifBlank { "无标签" }}")
                    val latest = old?.tags?.ifBlank { "无标签" } ?: "已移除"
                    Text("最新收藏：$latest", Modifier.testTag("chat.stars.latest"))
                    FluentButton("保留最新收藏", ButtonStyle.Tonal, Modifier.testTag("chat.stars.accept"),
                        enabled = enabled && !checking) {
                        draft = null
                        if (old == null) submit(StarAction.Edit(null))
                    }
                    FluentButton(if (old == null) "确认重新收藏" else "确认用我的输入替换最新标签",
                        ButtonStyle.Primary, Modifier.testTag("chat.stars.replace"), enabled = editable) {
                        submit(StarAction.Change(row, old))
                    }
                } else FluentButton(when {
                    view.busy -> "正在处理…"
                    local -> "保存到本机"
                    shared -> "确认同步到共同收藏"
                    else -> "保存到个人收藏"
                }, ButtonStyle.Primary, Modifier.testTag("chat.stars.save"), enabled = editable) {
                    submit(StarAction.Change(row, old))
                }
                if (!changed && old != null && old.local && ready) {
                    Text("本机标签：${row.tags.ifBlank { "无" }}")
                    Text("线上标签：${conflict?.tags?.ifBlank { "无" } ?: "尚未收藏"}")
                    FluentButton(if (conflict != null) "确认用本机标签替换线上标签" else "确认同步此条",
                        ButtonStyle.Tonal, Modifier.testTag("chat.stars.publish"), enabled = editable) {
                        submit(StarAction.Change(row, old, publish = true, expectedRemote = conflict))
                    }
                }
                if (!changed && old != null) FluentMoreMenu(tag = "chat.stars.detail.menu", items = listOf(
                    FluentMenuItem(when {
                        old.local -> "移除本机副本"
                        old.shared -> "为双方移除此收藏"
                        else -> "取消个人收藏"
                    }, "chat.stars.remove", destructive = true, enabled = editable) {
                        submit(StarAction.Change(old, old, remove = true))
                    },
                ))
            }
        } else {
            if (gif == null) {
                FluentInput("筛选标签", filter, Modifier.testTag("chat.stars.filter")) { filter = it }
            } else if (!checking) {
                GifGroups(view, shared, group) { group = it }
            }
            val rows = remember(view.items, shared, filter, group, gif) {
                if (gif == null) view.items.inFolder(shared, filter) else view.items.gifFolder(shared, group)
            }
            if (rows.isEmpty() && !checking) Text(when {
                gif != null -> "长按聊天里的 GIF 收藏，用空格分隔标签即可分组。撤回后同步移除。"
                filter.isEmpty() -> "长按已发送的消息即可收藏。原消息撤回后，收藏会一并移除。"
                else -> "未找到此标签"
            })
            if (!checking) rows.take(limit).forEach { item ->
                key(item.star.key) {
                    val row = item.star
                    if (gif != null) item.thumbnail?.let { LoomiImage(it, "GIF 缩略图", Modifier.size(80.dp)) }
                    val status = (if (row.local) "仅本机" else if (ready) "已同步" else "上次同步") +
                        row.tags.takeIf { it.isNotBlank() }?.let { " · $it" }.orEmpty()
                    FluentListRow(
                        item.preview.ifBlank { "第 ${row.seq} 条消息" },
                        subtitle = if (gif == null) status else "GIF · 第 ${row.seq} 条消息 · $status",
                        tag = "chat.stars.locate.${row.key}", enabled = !checking,
                        trailing = {
                            FluentMoreMenu(tag = "chat.stars.menu.${row.key}", items = listOf(
                                FluentMenuItem(if (row.local && ready) "核对与同步" else "管理",
                                    "chat.stars.edit.${row.key}", enabled = !checking) { submit(StarAction.Edit(row)) },
                            ))
                        },
                    ) {
                        submit(StarAction.Close)
                        send(Intent.JumpToQuote(row.message))
                    }
                }
            }
            if (limit < rows.size) FluentButton("查看更多", ButtonStyle.Ghost, Modifier.testTag("chat.stars.more")) {
                limit += 12
            }
        }
    }
}

@Preview @Composable
private fun StarSheetPreview(): Unit {
    FluentGlassTheme { StarSheet(StarView(open = true, access = StarAccess.Local), {}) }
}
