package com.anki.loomi.chat

import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.testTag
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.compose.currentStateAsState
import com.anki.loomi.designsystem.*
import com.anki.loomi.model.*
import com.anki.loomi.network.Api
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.withContext
import kotlinx.coroutines.flow.filter
import kotlinx.coroutines.launch
import org.koin.compose.koinInject
import java.io.File
import java.time.Instant
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.util.UUID

private val categories = linkedMapOf(
    "transaction" to "账本流水", "post" to "广场说说", "album" to "双人相册",
    "photo" to "相册照片", "guestbook" to "广场留言", "place" to "共同足迹",
    "wish" to "共同心愿", "anniversary" to "纪念日", "question" to "每日一问",
)
private val stampFormat = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")

/** 业务详情和聊天共用一个预览。仅在旧服路由不存在时兼容原始三类引用。 */
private data class Selection(
    val source: String = "", val id: String = "", val readOnly: Boolean = false,
    val offset: Int = 0, val legacy: (() -> Unit)? = null,
)

/** 每次打开都重新取材，弹窗不写入聊天草稿，切换配对后丢弃未发选择。 */
@Composable
fun ReferenceHost(
    session: String?, inChat: Boolean,
    openChat: () -> Unit, openCalendar: () -> Unit,
    openPost: (String) -> Unit, openQuestion: (String) -> Unit, openTransaction: (String) -> Unit,
    content: @Composable () -> Unit,
): Unit {
    val member = LocalMember.current
    var page by remember(session, member.key, member.writable) { mutableStateOf<Selection?>(null) }
    val launcher = remember(session, member.key, member.writable) {
        if (session == null || !member.writable) null else ChatLinkLauncher(
            browse = { page = Selection() },
            quote = { source, id -> page = Selection(source, id) },
            view = { source, id -> page = Selection(source, id, readOnly = true) },
            quoteOrLegacy = { source, id, legacy -> page = Selection(source, id, legacy = legacy) },
        )
    }
    // 一个页面共用一次系统网络监听，不给每个历史气泡注册 ConnectivityManager 回调。
    val online = if (launcher == null || (!inChat && page == null)) false
        else koinInject<Api>().cardOnline.collectAsStateWithLifecycle(initialValue = false).value
    CompositionLocalProvider(
        LocalChatLinks provides launcher,
        LocalReferenceSession provides session,
        LocalReferenceOnline provides online,
        LocalChatCovered provides (page != null || LocalChatCovered.current),
    ) {
        content()
        val current = page
        if (current != null && session != null) key(current) {
            val detail = when (current.source) {
                "post" -> openPost
                "question" -> openQuestion
                "transaction" -> openTransaction
                else -> null
            }
            ProtectedSheet(protectedSource(current.source), { page = null }) {
                ReferenceSheet(current, session, { page = it }, openChat, openCalendar, detail)
            }
        }
    }
}

private val LocalReferenceOnline = compositionLocalOf { false }
private val LocalReferenceSession = compositionLocalOf<String?> { null }

/** 请求结果只在当前前台会话内有效，断网或权限变化后不得回退到历史明文。 */
@Composable
private fun LoadLinks(page: Selection, session: String, loaded: @Composable (List<ChatLink>) -> Unit) {
    val api = koinInject<Api>()
    val member = LocalMember.current
    val resumed = LocalLifecycleOwner.current.lifecycle.currentStateAsState().value == Lifecycle.State.RESUMED
    if (!member.writable || !resumed || !LocalReferenceOnline.current) {
        Muted("联网后可查看引用")
        return
    }
    var reload by remember { mutableIntStateOf(0) }
    var rows by remember(page, session, reload) { mutableStateOf<List<ChatLink>?>(null) }
    var failure by remember(page, session, reload) { mutableStateOf("") }
    LaunchedEffect(api, member.key, page, session, reload) {
        try {
            rows = api.chatLinks(session, member.pair.id, page.source, page.id, page.offset)
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (e: Exception) {
            if (e is RequestFailure && e.status == 404 && page.legacy != null) page.legacy.invoke()
            else failure = when ((e as? RequestFailure)?.status) {
                403 -> "内容已不可查看"
                404 -> "当前服务暂不支持此引用"
                else -> "引用加载失败"
            }
        }
    }
    LaunchedEffect(api, page) {
        val invalidations = when (page.source) {
            "transaction", "transaction_batch" -> setOf("finance.event")
            "guestbook", "album", "photo", "post" -> setOf("plaza.event")
            "anniversary" -> setOf("couple.meta", "link.changed")
            else -> setOf("link.changed")
        }
        api.events.filter { it.type in invalidations }.collect { reload++ }
    }
    val result = rows
    when {
        failure.isNotEmpty() -> Action("$failure · 重试", "reference.retry") { reload++ }
        result == null -> Muted("正在核对引用…")
        else -> loaded(result)
    }
}

/** 聊天内只展现在线核验过的摘要，展开时再次核验。 */
@Composable
internal fun ReferenceCard(refType: String, refId: String, title: String, body: String): Unit {
    val session = LocalReferenceSession.current
    val links = LocalChatLinks.current
    GlassCard(title, "reference.card.$refType.$refId", Modifier.clickable(enabled = links != null) {
        links?.view?.invoke(refType, refId)
    }) {
        if (body.isNotBlank()) Text(body)
        if (session == null || links == null || refId.isEmpty() || (refType !in categories && refType != "transaction_batch")) {
            Muted("内容已不可查看")
        } else LoadLinks(Selection(refType, refId, readOnly = true), session) { rows ->
            val row = rows.singleOrNull()
            if (row == null) Muted("内容已不可查看") else LinkText(row, compact = true)
        }
    }
}

@Composable
private fun LinkText(row: ChatLink, compact: Boolean) {
    val limit = if (compact) 2 else Int.MAX_VALUE
    Text(row.label, maxLines = limit, overflow = TextOverflow.Ellipsis)
    if (row.detail.isNotBlank()) {
        Text(row.detail, color = LocalFluentPalette.current.textSecondary, maxLines = limit, overflow = TextOverflow.Ellipsis)
    }
    if (row.stamp > 0) Muted(Instant.ofEpochSecond(row.stamp).atZone(ZoneId.systemDefault()).format(stampFormat))
}

/** 从聊天选择或从来源直达，独立附言不冲掉输入框原有文字、图片和其他引用。 */
@Composable
private fun ReferenceSheet(
    page: Selection, session: String, select: (Selection?) -> Unit,
    openChat: () -> Unit, openCalendar: () -> Unit, openDetail: ((String) -> Unit)?,
) {
    var sending by remember { mutableStateOf(false) }
    var caption by remember { mutableStateOf("") }
    var error by remember { mutableStateOf("") }
    val request = remember(caption) { UUID.randomUUID().toString() }
    val scope = rememberCoroutineScope()
    val member = LocalMember.current
    val api = koinInject<Api>()
    val category = if (page.source == "transaction_batch") "共同记账" else categories[page.source] ?: "引用到聊天"
    val fallback = page.legacy
    val source = remember(page) {
        if (fallback == null) page else page.copy(legacy = { select(null); fallback() })
    }
    FluentSheet(category, { if (!sending) select(null) }, Modifier.testTag("reference.sheet"),
        sheetGesturesEnabled = !sending) {
        if (page.source.isBlank()) {
            categories.forEach { (sourceId, label) ->
                FluentButton(label, ButtonStyle.Tonal, Modifier.fillMaxWidth().testTag("reference.pick.$sourceId")) {
                    select(Selection(sourceId))
                }
            }
            Action("经期日历 · 挑选内容", "reference.pick.cycle") { select(null); openCalendar() }
        } else {
            if (!page.readOnly && !sending) Actions {
                Action("全部分类", "reference.categories") { select(Selection()) }
                if (page.id.isNotEmpty()) Action("重新选择", "reference.back") {
                    select(Selection(page.source))
                }
            }
            LoadLinks(source, session) { rows ->
                if (page.id.isEmpty()) {
                    if (rows.isEmpty()) Muted(if (page.source == "question") "暂无双方都已作答的问题" else "没有更多内容")
                    rows.forEach { row ->
                        GlassCard("", "reference.row." + row.id, Modifier.clickable {
                            select(Selection(page.source, row.id))
                        }) { LinkText(row, compact = true) }
                    }
                    Actions {
                        if (page.offset > 0) Action("上一页", "reference.prev") { select(page.copy(offset = page.offset - 30)) }
                        if (rows.size == 30) Action("下一页", "reference.next") { select(page.copy(offset = page.offset + 30)) }
                    }
                } else {
                    val row = rows.singleOrNull()
                    if (row == null) Muted("内容已不可查看") else {
                        LinkText(row, compact = false)
                        if (row.media.isNotBlank()) LinkImage(row.media, member.pair.id)
                        if (page.readOnly && openDetail != null) {
                            Action("查看原记录", "reference.open") {
                                select(null)
                                openDetail(page.id)
                            }
                        }
                        if (!page.readOnly && !sending) {
                            FluentInput("附一句话（选填）", caption, Modifier.testTag("reference.caption"), lines = 4) {
                                if (it.length <= 500) caption = it
                            }
                            Muted("双方可查看源记录。删除源记录后，附言仍保留。")
                            if (error.isNotBlank()) Muted(error)
                            FluentButton("发送到聊天", ButtonStyle.Primary, Modifier.fillMaxWidth().testTag("reference.send")) {
                                if (!sending) {
                                    sending = true
                                    error = ""
                                    val value = SendLink(member.pair.id, page.source, page.id, request, caption)
                                    scope.launch {
                                        try {
                                            api.sendLink(session, value)
                                            select(null)
                                            openChat()
                                        } catch (cancel: CancellationException) {
                                            throw cancel
                                        } catch (e: Exception) {
                                            error = if ((e as? RequestFailure)?.status in listOf(403, 404))
                                                "来源已不可查看，请重新选择" else "未能确认发送结果，请联网重试"
                                        } finally {
                                            sending = false
                                        }
                                    }
                                }
                            }
                        }
                    }
                }
            }
            if (sending) Muted("正在核对并发送…")
        }
    }
}

/** 仅在点开引用后加载照片，缓存按配对分隔，不能以缓存替代在线核验。 */
@Composable
private fun LinkImage(media: String, couple: String) {
    try {
        if (UUID.fromString(media).toString() != media) return
    } catch (_: IllegalArgumentException) {
        return
    }
    val api = koinInject<Api>()
    val io = koinInject<CoroutineDispatcher>()
    val dir = LocalContext.current.cacheDir
    var preview by remember(media) { mutableStateOf(false) }
    var failed by remember(media) { mutableStateOf(false) }
    val file by produceState<File?>(null, media, couple) {
        try {
            value = withContext(io) { api.cachedMedia(media, File(dir, "references/$couple")) }
        } catch (cancel: CancellationException) {
            throw cancel
        } catch (_: Exception) {
            failed = true
        }
    }
    file?.let { image ->
        LoomiImage(image, "引用照片", Modifier.fillMaxWidth().height(200.dp).clickable { preview = true })
        if (preview) FullscreenImageDialog(image) { preview = false }
    } ?: Muted(if (failed) "照片暂时不可用" else "正在加载照片…")
}

@Preview
@Composable
private fun ReferencePreview() {
    FluentGlassTheme { GlassCard("共同心愿", "reference.preview") {
        LinkText(ChatLink("1", "一起看日出", "待实现", "", 0L), compact = true)
    } }
}
