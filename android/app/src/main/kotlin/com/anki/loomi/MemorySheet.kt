package com.anki.loomi

import android.content.Intent
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.LifecycleStartEffect
import com.anki.loomi.designsystem.*
import com.anki.loomi.model.*
import com.anki.loomi.network.Api
import com.anki.loomi.sync.ChatNotice
import com.anki.loomi.sync.Sync
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.*
import org.koin.compose.koinInject

/** The scope, unconfirmed input and all partner material disappear with this sheet. */
@Composable
internal fun MemoryRoute(member: Membership, session: String, close: () -> Unit): Unit {
    val sync = koinInject<Sync>()
    val api = koinInject<Api>()
    val context = LocalContext.current
    val scope = rememberCoroutineScope()
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val controller = remember(member.key, session, scope) {
        MemoryController(scope, member, session, sync::memories, api::memories, { text ->
            require(lifecycle.currentState.isAtLeast(Lifecycle.State.RESUMED))
            val send = Intent(Intent.ACTION_SEND).setType("text/plain").putExtra(Intent.EXTRA_TEXT, text)
            context.startActivity(Intent.createChooser(send, "选择接收应用"))
        }, recalls = { sync.timeline().recalledIDs(member.key).toSet() })
    }
    // Reset the lifecycle collector as well as the controller. A stopped collector may
    // otherwise replay a frame of the previous preview before its next emission.
    var generation by remember(controller) { mutableIntStateOf(0) }
    val view by key(controller, generation) { controller.state.collectAsStateWithLifecycle() }
    LifecycleStartEffect(controller) {
        val observer = scope.launch {
            launch { api.events.collect { if (it.type == "memories.changed") controller.invalidate() } }
            launch {
                sync.chatNotices.collect {
                    if (it is ChatNotice.Recall && it.pair == member.pair.id) controller.recalled(it.id)
                }
            }
            launch { api.cardOnline.collect(controller::connection) }
            while (isActive) {
                controller.tick()
                delay(30_000)
            }
        }
        onStopOrDispose {
            observer.cancel()
            controller.stop()
            generation++
        }
    }
    MemorySheet(view, controller::accept, close)
}

/** 编辑、确认和列表互斥，标题栏返回只退出当前详情。 */
@Composable
internal fun MemorySheet(s: MemoryView, send: (MemoryIntent) -> Unit, close: () -> Unit): Unit {
    val detail = s.preview != null || s.editor != null
    val back = { if (detail && !s.busy) send(MemoryIntent.Back) else close() }
    FluentSheet("助手记忆", back, Modifier.testTag("memory.sheet"), sheetGesturesEnabled = false,
        onBack = back.takeIf { detail }, backTag = "memory.cancel", backEnabled = !s.busy,
        headerActions = {
            if (!detail && s.ready) FluentMoreMenu(tag = "memory.menu", items = buildList {
                add(FluentMenuItem("刷新", "memory.refresh", enabled = !s.busy) { send(MemoryIntent.Refresh) })
                if (!s.book.introduced) add(FluentMenuItem("跳过示例", "memory.skip", enabled = !s.busy) {
                    send(MemoryIntent.Skip)
                })
            })
        }) {
        if (s.status.isNotBlank()) Muted(s.status, Modifier.testTag("memory.status"))
        if (s.busy) Muted("正在处理…")
        when {
            !s.ready -> FluentListRow("重新加载", tag = "memory.retry") { send(MemoryIntent.Refresh) }
            s.editor != null -> MemoryForm(s.editor, !s.busy, send)
            s.preview != null -> MemoryConfirmation(s.preview, !s.busy, send)
            else -> MemoryList(s, send)
        }
    }
}

private val memoryDate = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")

/** No message identifier or partner data is included in the shareable value. */
private fun origin(source: String, at: Long): String {
    val date = Instant.ofEpochSecond(at).atZone(ZoneId.systemDefault()).format(memoryDate)
    return if (source.isEmpty()) "本人手填 · $date" else "本人聊天 · $date"
}

private fun MemoryValue.summary(): String = kind.label + " · " +
    if (until == 0L) "长期有效" else "有效至 ${expiry()}"

/** 共同记忆邀请先于个人建议展示，每条邀请仍需明确同意。 */
@Composable
private fun MemoryList(s: MemoryView, send: (MemoryIntent) -> Unit): Unit {
    val available = !s.busy
    LazyColumn(Modifier.fillMaxWidth().testTag("memory.list"), verticalArrangement = Arrangement.spacedBy(12.dp)) {
        item("intro") {
            FluentButton("手动添加", ButtonStyle.Primary, Modifier.testTag("memory.add"), enabled = available) {
                send(MemoryIntent.Add)
            }
            Muted("个人记忆仅本机加密保存。健康信息请手填。建议来自我的最近 200 条合规文字，不调用外部模型。")
            if (!s.book.introduced) {
                GlassCard("示例 · 我不吃香菜", "memory.example") {
                    Muted("确认后才记为忌口。撤回原消息也会删除关联的本机记忆。")
                }
            }
        }
        item("shared") { Heading(if (s.online) "共同记忆 · 已同步" else "共同记忆 · 未同步") }
        items(s.shared, key = { "shared.${it.id}" }) { row ->
            val state = if (row.accepted) "双方已确认" else if (row.mine) "待对方同意" else "待我确认"
            Column {
                FluentListRow(row.value.summary(), subtitle = (if (row.mine) "我提议" else "伴侣提议") + " · $state",
                    tag = "memory.shared.${row.id}", trailing = {
                        FluentMoreMenu(tag = "memory.shared.${row.id}.menu", items = buildList {
                            if (!row.accepted && !row.mine) add(FluentMenuItem("同意", "memory.accept.${row.id}", enabled = available) {
                                send(MemoryIntent.Accept(row))
                            })
                            add(FluentMenuItem(if (row.accepted || row.mine) "撤回" else "拒绝", "memory.revoke.${row.id}",
                                destructive = true, enabled = available) { send(MemoryIntent.Revoke(row)) })
                        })
                    })
                Text(row.value.text, Modifier.padding(horizontal = 12.dp))
            }
        }
        item("mine") { Heading("个人记忆 · 仅本机") }
        items(s.book.rows, key = { "local.${it.id}" }) { row ->
            val status = buildString {
                append(origin(row.source, row.at))
                if (row.corrected) append(" · 已更正")
                if (!row.enabled) append(" · 已禁用")
                if (!row.value.validAt(s.time)) append(" · 已过期")
            }
            Column {
                FluentListRow(row.value.summary(), subtitle = status, tag = "memory.local.${row.id}", trailing = {
                    FluentMoreMenu(tag = "memory.local.${row.id}.menu", items = buildList {
                        add(FluentMenuItem("更正", "memory.edit.${row.id}", enabled = available) { send(MemoryIntent.Edit(row)) })
                        add(FluentMenuItem(if (row.enabled) "禁用" else "启用", "memory.toggle.${row.id}", enabled = available) {
                            send(MemoryIntent.Toggle(row))
                        })
                        if (row.usable(s.time)) {
                            add(FluentMenuItem("提议共同记忆", "memory.propose.${row.id}", enabled = available && s.online) {
                                send(MemoryIntent.Preview(row, MemoryDestination.Couple))
                            })
                            add(FluentMenuItem("发到其他应用", "memory.external.${row.id}", enabled = available) {
                                send(MemoryIntent.Preview(row, MemoryDestination.External))
                            })
                        }
                        add(FluentMenuItem("删除", "memory.delete.${row.id}", destructive = true, enabled = available) {
                            send(MemoryIntent.Preview(row, MemoryDestination.Delete))
                        })
                    })
                })
                Text(row.value.text, Modifier.padding(horizontal = 12.dp))
            }
        }
        if (s.suggestions.isNotEmpty()) item("suggestions") { Heading("待确认建议") }
        items(s.suggestions, key = { "suggestion.${it.id}" }) { row ->
            Column(Modifier.testTag("memory.suggestion.${row.id}")) {
                FluentListRow(row.value.summary(), subtitle = origin(row.id, row.at), showChevron = true,
                    enabled = available, tag = "memory.review.${row.id}", trailing = {
                        FluentMoreMenu(tag = "memory.suggestion.${row.id}.menu", items = listOf(
                            FluentMenuItem("忽略", "memory.dismiss.${row.id}", enabled = available) {
                                send(MemoryIntent.Dismiss(row))
                            },
                        ))
                    }) { send(MemoryIntent.Review(row)) }
                Text(row.value.text, Modifier.padding(horizontal = 12.dp))
            }
        }
    }
}

/** 保存失败时保留输入，草稿仅在内存中。 */
@Composable
private fun MemoryForm(e: MemoryEditor, available: Boolean, send: (MemoryIntent) -> Unit): Unit {
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), Arrangement.spacedBy(12.dp)) {
        Muted(when {
            e.item != null -> origin(e.source, e.item.at)
            e.before != null -> origin(e.source, e.before.at)
            else -> "本人手填"
        })
        if (e.source.isNotBlank()) Muted("撤回原消息会删除这条本机记忆，保存及分享前需联网复核。")
        Muted("类别 · ${e.kind.label}")
        FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
            for (kind in MemoryKind.entries) if (kind != MemoryKind.Health || e.source.isEmpty()) {
                FluentChip(kind.label, kind == e.kind, { send(MemoryIntent.Kind(kind)) },
                    enabled = available && kind != e.kind, tag = "memory.kind.$kind")
            }
        }
        FluentInput("记忆内容（最多 200 字）", e.text, Modifier.testTag("memory.text"), lines = 3) {
            send(MemoryIntent.Text(it))
        }
        FluentInput("有效至 YYYY-MM-DD（留空长期有效）", e.expiry, Modifier.testTag("memory.until")) {
            send(MemoryIntent.Expiry(it))
        }
        Muted("仅本机加密保存。更正不会修改已分享的副本。")
        FluentButton("确认存到本机", ButtonStyle.Primary, Modifier.testTag("memory.save"), enabled = available) {
            send(MemoryIntent.Save)
        }
    }
}

/** 确认前展示完整正文和实际接收范围。 */
@Composable
private fun MemoryConfirmation(p: MemoryPreview, available: Boolean, send: (MemoryIntent) -> Unit): Unit {
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), Arrangement.spacedBy(12.dp)) {
        val label = when (p.destination) {
            MemoryDestination.Couple -> {
                Heading("向伴侣提议共同记忆")
                Muted("对方会看到以下类别、正文和有效期，同意后才生效。共同副本与原消息、个人记忆独立，双方均可在共同记忆中撤回。")
                Muted(p.row.value.summary())
                "确认发给伴侣"
            }
            MemoryDestination.External -> {
                Heading("发到其他应用")
                Muted("只把以下正文交给系统分享菜单，选择接收应用后可能无法撤回。")
                "确认并选择应用"
            }
            MemoryDestination.Delete -> {
                Heading("删除本机记忆")
                Muted("删除后不可恢复，已分享的副本需在共同记忆中另行撤回。")
                "确认删除"
            }
        }
        Text(p.row.value.text)
        FluentButton(label, if (p.destination == MemoryDestination.Delete) ButtonStyle.Danger else ButtonStyle.Primary,
            Modifier.testTag("memory.confirm"), enabled = available) { send(MemoryIntent.Confirm) }
    }
}

@Composable @Preview(showBackground = true)
private fun MemoryPreviewSheet(): Unit {
    FluentGlassTheme { MemorySheet(MemoryView(ready = true), {}, {}) }
}
