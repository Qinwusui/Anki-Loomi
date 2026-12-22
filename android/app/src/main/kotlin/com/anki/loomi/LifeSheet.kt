package com.anki.loomi

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ReceiptLong
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.Icon
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.LifecycleStartEffect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.anki.loomi.chat.LocalLifeChatDraft
import com.anki.loomi.designsystem.*
import com.anki.loomi.model.*
import java.time.Instant
import java.time.ZoneId
import org.koin.compose.viewmodel.koinViewModel

/** 当前配对共享同一个弹层。切换配对或开始投屏直接释放所有输入。 */
@Composable
internal fun LifeHost(session: String?, onChatDraft: (String) -> Unit, content: @Composable () -> Unit): Unit {
    val member = LocalMember.current
    var opening by remember(session, member.key) { mutableStateOf<LifeIntent.Open?>(null) }
    val launcher = remember(session, member.key) {
        if (session == null) null else LifeAILauncher { feature, text, ids ->
            opening = LifeIntent.Open(session, feature, text, ids)
        }
    }
    CompositionLocalProvider(LocalLifeAI provides launcher) { content() }
    val start = opening ?: return
    if (start.feature == "on_day") {
        ProtectedSheet(LockArea.Album, { opening = null }) {
            DayRoute(member, start.session) { opening = null }
        }
        return
    }
    if (start.feature == "memories") {
        MemoryRoute(member, start.session) { opening = null }
        return
    }
    val vm = koinViewModel<LifeModel>(key = "life:${start.session}:${member.key}")
    val panel by vm.state.collectAsStateWithLifecycle()
    val send = remember(vm) { vm::accept }
    DisposableEffect(vm, start) {
        send(start)
        onDispose { send(LifeIntent.Close) }
    }
    LifecycleStartEffect(vm, start) {
        val observer = vm.watch()
        onStopOrDispose { observer.cancel() }
    }
    Notices(vm.effects)
    if (panel.session == start.session) CompositionLocalProvider(LocalLifeChatDraft provides onChatDraft, LocalLifeAI provides launcher) {
        LifeSheet(panel, send) { opening = null }
    }
}

/** 同一弹层内切换编辑、预览、历史详情，独立滚动确保确认操作不会顶替原按钮。 */
@Composable
internal fun LifeSheet(s: LifePanel, send: (LifeIntent) -> Unit, close: () -> Unit): Unit {
    val draft = s.draft
    val tool = s.tool
    val preview = s.remote.token.isNotBlank() && s.remote.preview.isNotBlank()
    val title = when {
        draft != null -> "草稿详情"
        preview -> "确认发送给 AI 的内容"
        else -> tool?.label ?: "AI 生活助手"
    }
    // 选择工具、打开草稿和标题栏操作使用同一道验证。
    val source = draft?.feature ?: tool?.key ?: s.form.feature
    val area = protectedSource(source) ?: LockArea.Album.takeIf { draft?.photos?.isNotEmpty() == true }
    val unlocked = area == null || LocalLock.current.allowed(area)
    var writing by remember(draft?.id, unlocked) { mutableStateOf(false) }
    var pending by remember(draft?.id, unlocked) { mutableStateOf<LifeIntent?>(null) }
    val available = !s.busy && !writing
    val backTag = when {
        !unlocked -> "life.unlock.close"
        pending != null -> "life.cancel"
        draft != null -> "life.result.back"
        preview -> "life.edit"
        else -> "life.menu"
    }
    val back: (() -> Unit)? = when {
        !unlocked -> close
        pending != null -> ({ pending = null })
        draft != null -> ({ send(LifeIntent.View("")) })
        preview -> ({ send(LifeIntent.Edit) })
        tool != null -> ({ send(LifeIntent.Select("")) })
        else -> null
    }
    FluentSheet(title, close, Modifier.testTag("life.sheet"), sheetGesturesEnabled = false,
        onBack = back, backTag = backTag, backEnabled = !unlocked || pending != null || available,
        headerActions = {
            if (unlocked && draft != null && pending == null) FluentMoreMenu(tag = "life.result.menu", items = buildList {
                if (draft.owner) {
                    add(FluentMenuItem(if (draft.favorite) "取消收藏" else "收藏", "life.favorite", enabled = available) {
                        send(LifeIntent.Favorite)
                    })
                    if (s.canShare) add(FluentMenuItem("共享历史草稿", "life.share", enabled = available) { pending = LifeIntent.Share })
                    add(FluentMenuItem("删除草稿", "life.delete", destructive = true, enabled = available) { pending = LifeIntent.Delete })
                }
                add(FluentMenuItem("刷新", "life.result.refresh", enabled = available) { send(LifeIntent.Refresh) })
            })
        }) {
        if (needsUnlock(area)) return@FluentSheet
        PickerScope(area)
        key(tool, draft?.id, preview) {
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()), Arrangement.spacedBy(12.dp)) {
                // Local memory management also works without a configured AI service.
                val launcher = LocalLifeAI.current
                if (tool == null && !preview && draft == null && launcher != null) {
                    FluentListRow("助手记忆", showChevron = true, tag = "life.memories") { launcher.open("memories") }
                }
                if (s.busy) PillBadge("正在处理，请稍候…", Tone.Primary, Modifier.testTag("life.busy"))
                s.remote.tasks.forEach { task ->
                    val label = LifeTool.entries.find { it.key == task.feature }?.label ?: "生活助手"
                    val target = task.parts.firstOrNull { part -> s.remote.drafts.any { it.id == part.resultId } }?.resultId
                    if (task.succeeded && target != null) {
                        if (!preview && s.selected != target) {
                            FluentListRow(label, subtitle = "查看结果", showChevron = true, tag = "life.result.${task.requestId}", enabled = !s.busy) {
                                send(LifeIntent.View(target))
                            }
                        }
                    } else {
                        FluentListRow(label, subtitle = task.summary, tag = "life.task.${task.requestId}", trailing = {
                            if (task.pending || !preview) FluentMoreMenu(tag = "life.task.${task.requestId}.menu", items = listOf(
                                if (task.pending) FluentMenuItem("取消处理", "life.stop.${task.requestId}",
                                    enabled = !s.busy || s.confirming == task.requestId) { send(LifeIntent.CancelTask(task.requestId)) }
                                else FluentMenuItem("知道了", "life.ack.${task.requestId}", enabled = !s.busy) {
                                    send(LifeIntent.Acknowledge(task.requestId))
                                },
                            ))
                        })
                    }
                }
                if (s.error.isNotEmpty() || s.remote.message.isNotEmpty()) {
                    Muted(s.error.ifEmpty { s.remote.message })
                    FluentListRow("刷新", tag = "life.refresh", enabled = !s.busy) { send(LifeIntent.Refresh) }
                }
                if (!s.busy && s.remote.features.isEmpty() && s.error.isEmpty()) Muted("生活助手暂未开放")
                when {
                    s.unsupported -> Unit
                    draft != null -> {
                        LifeResult(draft, s, send, close) { writing = it }
                        pending?.let { command ->
                            val delete = command == LifeIntent.Delete
                            Muted(if (delete) "删除后无法恢复，已发到聊天的结果仍会保留。"
                                else "分享后，伴侣也能在历史草稿中查看这份内容。")
                            FluentButton(if (delete) "确认删除" else "确认分享",
                                if (delete) ButtonStyle.Danger else ButtonStyle.Primary,
                                Modifier.testTag("life.action.confirm"), enabled = available) {
                                pending = null
                                send(command)
                            }
                        }
                    }
                    preview -> LifePreview(s, send)
                    tool != null -> LifeInput(tool, s, send)
                    else -> LifeMenu(s, send)
                }
            }
        }
    }
}

/** 总览只列出操作，按所选功能加载编辑器，不自动请求预览。 */
@Composable
private fun LifeMenu(s: LifePanel, send: (LifeIntent) -> Unit): Unit {
    HeroGlassCard("life.welcome") {
        PillBadge(if (s.remote.testing) "测试模式" else "结果自动发到聊天", Tone.Love, icon = Icons.Rounded.ChatBubble)
        Heading("一起记录，也一起计划")
        Muted("普通聊天可作为 AI 素材，发送前会过滤敏感信息。正式生成结果会自动发给双方，记账草稿和个人备注除外。")
    }
    if (s.remote.enabled && !s.remote.autoChat) Muted("服务端升级后可生成并自动发送到聊天。")
    if (!s.remote.enabled && !s.busy) Muted("服务暂未开放，仍可查看已有草稿。")
    for (tool in LifeTool.entries) {
        val rule = s.remote.features.find { it.feature == tool.key }
        FluentListRow(tool.label, subtitle = "暂未开放".takeIf { !s.remote.enabled || rule?.enabled != true },
            leadingIcon = tool.icon, showChevron = true, tag = "life.tool.${tool.key}", enabled = !s.busy) {
            send(LifeIntent.Select(tool.key))
        }
    }
    LifeHistory(s.remote.drafts, send)
}

/** 工具图标遵循全局主题。 */
private val LifeTool.icon: ImageVector get() = when (this) {
    LifeTool.Review -> Icons.Rounded.Favorite
    LifeTool.Receipt -> Icons.AutoMirrored.Rounded.ReceiptLong
    LifeTool.Date -> Icons.Rounded.Place
    LifeTool.Daily -> Icons.Rounded.QuestionAnswer
    LifeTool.Reflect -> Icons.Rounded.Forum
    LifeTool.Memoir -> Icons.Rounded.AutoStories
    LifeTool.Chat -> Icons.Rounded.ChatBubble
    LifeTool.Surprise -> Icons.Rounded.CardGiftcard
    LifeTool.Wish -> Icons.Rounded.Star
}

/** 使用预定义选项和自由文本组合输入，消息及照片只按显式选择附带。 */
@Composable
private fun LifeInput(tool: LifeTool, s: LifePanel, send: (LifeIntent) -> Unit): Unit {
    val input = s.form
    Actions {
        if (!s.remote.enabled || s.option?.enabled != true) PillBadge("暂未开放", Tone.Warning)
        else if (s.remote.testing) PillBadge("隔离测试", Tone.Warning)
        else if (!s.remote.autoChat) Muted("当前服务端版本较低，升级后可生成。")
        else if (tool != LifeTool.Receipt) PillBadge("生成结果双方可见", Tone.Love)
    }
    HeroGlassCard("life.editor") {
        when (tool) {
            LifeTool.Review -> {
                val periods = remember { listOf("month" to "上月", "year" to "去年") }
                FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    for ((period, label) in periods) FluentChip(label, period == input.period,
                        { send(LifeIntent.Period(period)) }, tag = "life.period.$period")
                }
                Muted("小记会在每周日早上 10 点自动发送周报。这里可以回顾上月或去年。")
            }
            LifeTool.Date -> Muted("生成三套方案，将参考已共享的天气和见面日。")
            LifeTool.Receipt -> Muted("请先遮挡卡号、电话、地址等隐私信息。核对明细后才能入账。")
            LifeTool.Daily -> Muted("一次准备 30 天的问题，每天解锁一道。")
            LifeTool.Surprise -> Muted("生成的惊喜方案会自动发给伴侣。私人备注和筹备进度仅自己可见。")
            LifeTool.Chat -> Muted("生成的文案将以机器人身份发到两人聊天。")
            LifeTool.Reflect -> Muted("仅可解读双方都已回答的问题。")
            LifeTool.Memoir -> Muted("选取照片或文字，整理成分章节的回忆录。")
            LifeTool.Wish -> Muted("把共同心愿拆成储蓄目标和行动清单。")
        }
        if (tool.styles.isNotEmpty()) {
            FlowRow(horizontalArrangement = Arrangement.spacedBy(6.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                tool.styles.forEachIndexed { index, style ->
                    FluentChip(style, style == input.style, { send(LifeIntent.Style(style)) }, tag = "life.style.$index")
                }
            }
        }
        FluentInput(tool.hint, input.text, Modifier.testTag("life.text"), lines = 5) { send(LifeIntent.Text(it)) }
        if (input.text.length > 1800) Muted("${input.text.codePointCount(0, input.text.length)} / 2000 字")
        if (tool == LifeTool.Receipt || tool == LifeTool.Memoir) LifePicker(s.imageCount, send, tool == LifeTool.Receipt, s.busy)
        if (tool == LifeTool.Receipt) {
            val count = remember(s.scans) { s.scans.sumOf { it.payments.size } }
            Muted("可继续拍小票或选择账单截图 · 已识别 $count / 20 笔", Modifier.testTag("life.scan.count"))
        }
        LifePhotos(s.photoIds, input.images) { send(LifeIntent.Remove(it)) }
    }
    if ("message" in tool.sources) Muted("仅可选择最近 100 条有效文字消息。")
    LifeSources(tool, s, send)
    FluentButton("预览发送内容", ButtonStyle.Primary, Modifier.fillMaxWidth().testTag("life.preview"),
        icon = Icons.Rounded.Visibility, enabled = s.canPreview) { send(LifeIntent.Preview) }
    LifeHistory(s.remote.drafts.filter { it.feature == tool.key }, send)
}

/** 按来源类型筛选，限制长列表高度，失效的快捷入口必须由用户明确移除。 */
@Composable
private fun LifeSources(tool: LifeTool, s: LifePanel, send: (LifeIntent) -> Unit): Unit {
    val groups = remember(s.remote.sources, tool) {
        s.remote.sources.filter { it.kind in tool.sources }.groupBy { it.kind }
    }
    s.form.ids.filterNot(s::allowed).forEach { id ->
        Muted("素材已不可用。聊天选择器展示最近 100 条有效文字消息，请刷新或移除此项。")
        FluentListRow("移除不可用项", tag = "life.invalid.$id") { send(LifeIntent.Source(id)) }
    }
    if (tool == LifeTool.Reflect && groups.isEmpty()) Muted("还没有双方都已回答的问题")
    if (groups.isEmpty()) return
    var kind by remember(groups) { mutableStateOf(groups.keys.first()) }
    val names = remember { mapOf("post" to "动态", "wish" to "心愿", "footprint" to "足迹", "anniversary" to "纪念日",
        "photo" to "照片", "question" to "问题", "message" to "消息") }
    GlassCard("选择素材 · 已选 ${s.form.ids.size}", "life.sources") {
        Actions {
            groups.keys.forEach { key ->
                FluentChip(names[key].orEmpty(), kind == key, { kind = key }, tag = "life.kind.$key")
            }
        }
        key(kind) {
            LazyColumn(Modifier.heightIn(max = 196.dp), verticalArrangement = Arrangement.spacedBy(4.dp)) {
                items(groups[kind].orEmpty(), key = { it.id }) { source ->
                    val chosen = source.id in s.form.ids
                    Row(Modifier.fillMaxWidth().testTag("life.source.${source.id}").clickable(role = Role.Checkbox) {
                        send(LifeIntent.Source(source.id))
                    }.padding(vertical = 8.dp), Arrangement.spacedBy(8.dp), Alignment.CenterVertically) {
                        Icon(if (chosen) Icons.Rounded.CheckCircle else Icons.Rounded.RadioButtonUnchecked, null,
                            Modifier.size(20.dp), tint = LocalFluentPalette.current.primary)
                        Text(source.label, maxLines = 2, overflow = TextOverflow.Ellipsis, fontSize = 13.sp)
                    }
                }
            }
        }
    }
}

/** 仅显示预览摘要与已选图片，确认后才允许生成。 */
@Composable
private fun LifePreview(s: LifePanel, send: (LifeIntent) -> Unit): Unit {
    PillBadge("预览 · 尚未生成", Tone.Primary)
    Text(s.remote.preview, Modifier.testTag("life.summary"), fontSize = 14.sp, lineHeight = 22.sp)
    key(s.remote.token) {
        LifePhotos(emptyList(), s.form.albumImages + s.form.images, onStatus = { index, ready ->
            send(LifeIntent.ImageStatus(s.remote.token, index, ready))
        }, remove = { index ->
            if (index < s.photoIds.size) send(LifeIntent.Source(s.photoIds[index]))
            else send(LifeIntent.Remove(index - s.photoIds.size))
        })
    }
    Muted(when {
        s.remote.testing -> "隔离测试只对自己可见，不发到聊天。"
        s.tool == LifeTool.Receipt -> "确认后生成仅本人可见的记账草稿，核对并确认后才会入账。"
        s.tool == LifeTool.Daily -> "确认后生成 30 道题，每天只将当天解锁的问题发到两人聊天。"
        else -> "确认后将上述素材交给 AI 处理，结果会自动发到两人聊天，删除草稿不会撤回已发卡片。"
    })
    FluentButton("确认并生成", ButtonStyle.Primary, Modifier.fillMaxWidth().testTag("life.confirm"),
        enabled = s.canConfirm) { send(LifeIntent.Confirm) }
}

/** 个人和伴侣已分享的记录在同一时间线上区分归属。 */
@Composable
private fun LifeHistory(drafts: List<LifeDraft>, send: (LifeIntent) -> Unit): Unit {
    if (drafts.isEmpty()) return
    GlassCard("历史草稿", "life.history") {
        val lock = LocalLock.current
        val gated = remember(drafts, lock) {
            drafts.mapNotNull { protectedSource(it.feature) }.filterNot(lock::allowed).toSet()
        }
        gated.forEach { needsUnlock(it) }
        drafts.forEach { draft ->
            if (protectedSource(draft.feature) in gated) return@forEach
            val date = remember(draft.createdAt) {
                Instant.ofEpochSecond(draft.createdAt).atZone(ZoneId.systemDefault()).toLocalDate().toString()
            }
            FluentListRow(draft.title, subtitle = "${LifeTool.entries.find { it.key == draft.feature }?.label.orEmpty()} · $date",
                badgeText = draft.visibility(), badgeTone = if (draft.shared) Tone.Love else Tone.Primary,
                showChevron = true, tag = "life.history.${draft.id}", trailing = {
                    if (draft.owner && draft.favorite) Icon(Icons.Rounded.Star, "已收藏", Modifier.size(18.dp),
                        tint = LocalFluentPalette.current.warning)
                }) { send(LifeIntent.View(draft.id)) }
        }
    }
}

/** 服务端只允许查看本人和已共享的草稿。 */
private fun LifeDraft.visibility(): String = when {
    !owner -> "对方分享"
    shared -> "已分享"
    else -> "本人草稿"
}

/** 分享和删除需要逐次确认，功能专属的后续动作仍按原有业务授权处理。 */
@Composable
private fun LifeResult(draft: LifeDraft, s: LifePanel, send: (LifeIntent) -> Unit, close: () -> Unit,
    writing: (Boolean) -> Unit,
): Unit {
    PillBadge(draft.visibility(), Tone.Primary)
    HeroGlassCard("life.result") {
        Heading(draft.title)
        if (draft.body.isNotBlank()) Text(draft.body, fontSize = 14.sp, lineHeight = 23.sp)
        LifePhotos(draft.photos, emptyList())
    }
    if (draft.feature == "memoir") draft.items.forEachIndexed { index, item ->
        GlassCard(item.title, "life.chapter.$index") { Text(item.body, fontSize = 14.sp, lineHeight = 23.sp) }
    }
    if (s.remote.testing) Muted("隔离测试中，确认入账、发布等操作仍会生效。")
    LifeDraftActions(draft, s.session, close, s.busy, writing, s.reviewScans[draft.id].orEmpty()) { send(LifeIntent.Refresh) }
    if (draft.feature == "review" || draft.feature == "memoir") LifeExports(draft)

}

/** 无网络预览覆盖整个工具目录。 */
@Preview(showBackground = true)
@Composable
private fun LifeMenuPreview(): Unit {
    FluentGlassTheme {
        Column(Modifier.padding(16.dp), Arrangement.spacedBy(10.dp)) {
            LifeMenu(LifePanel(remote = LifeState(enabled = true, features = LifeTool.entries.map {
                LifeFeature(it.key, enabled = true)
            }))) {}
        }
    }
}
