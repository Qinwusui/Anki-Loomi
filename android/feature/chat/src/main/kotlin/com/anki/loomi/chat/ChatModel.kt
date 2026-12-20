package com.anki.loomi.chat

import android.app.Application
import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.os.PersistableBundle
import android.net.Uri
import androidx.compose.runtime.Immutable
import androidx.core.content.edit
import androidx.core.net.toUri
import com.anki.loomi.model.*
import com.anki.loomi.database.Snapshot
import com.anki.loomi.network.Api
import com.anki.loomi.sync.*
import com.anki.loomi.webrtc.Calls
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Semaphore
import kotlinx.coroutines.sync.withPermit
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.decodeFromJsonElement
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter

/** 合并所有待发气泡，毫秒时间保留同秒内多选与文字的顺序。 */
data class Pending(
    val value: Outgoing,
    val failed: Boolean,
    val queuedAtSec: Long = now(),
    val transfer: MediaTransfer? = null,
    val queuedAtMs: Long = queuedAtSec * 1000L,
)

enum class MsgStatus { Sending, Failed, Sent, Read }

@Immutable
sealed interface ChatListItem {
    val stableKey: String
    val contentType: String
}

@Immutable
data class BubbleItem(
    override val stableKey: String,
    val messageId: String,
    val seq: Long,
    val mine: Boolean,
    val status: MsgStatus,
    val msgType: String,
    val contentMd: String,
    val mediaId: String?,
    val quoteMsgId: String?,
    val quotePreview: String?,
    val quoteMediaId: String? = null,
    val quoteQuestion: QuotedQuestion? = null,
    val quotePost: QuotedPost? = null,
    val quoteTx: QuotedTransaction? = null,
    val recalled: Boolean,
    val timeText: String,
    val dateLabel: String,
    val compactWithPrev: Boolean,
    val stickerOnly: Boolean,
    val createdAt: Long,
    /** 只由服务端信封标志确定，不从文字推断。 */
    val isCycleCard: Boolean = false,
    val chatCard: ChatCard? = null,
    /** 未识别的服务端卡片仍可展示兼容摘要，但不能作为普通文字翻译。 */
    val unknownCard: Boolean = false,
    /** 服务端确认的原件与缩略图配对，撤回后为空。 */
    val attachments: List<ChatAttachment> = emptyList(),
    /** 本地待发任务，收到相同 clientMsgId 后移除。 */
    val transfer: MediaTransfer? = null,
) : ChatListItem {
    override val contentType: String
        get() = when {
            recalled -> "recalled"
            isCycleCard -> "cycle"
            chatCard != null -> "bot-card"
            stickerOnly -> "sticker"
            msgType == "image" -> "image"
            msgType == "voice" -> "voice"
            msgType == "video" -> "video"
            msgType == "file" -> "file"
            else -> "text"
        }
}

@Immutable
data class NudgeBannerItem(
    override val stableKey: String,
    val mine: Boolean,
    val count: Int,
    val latestTimeText: String,
    val timestamps: List<String>,
    val dateLabel: String,
    val createdAt: Long,
    val newestSeq: Long = 0,
    val oldestSeq: Long = newestSeq,
) : ChatListItem {
    override val contentType: String get() = "nudge"
}

@Immutable
data class DateDividerItem(
    override val stableKey: String,
    val label: String,
) : ChatListItem {
    override val contentType: String get() = "date"
}

@Immutable
data class DraftInlineImage(
    val token: String,
    val localFile: File,
    val mediaId: String? = null,
    val uploading: Boolean = false,
    val failed: Boolean = false,
    /** 仅记录私有副本与原图选项，不持久化系统选择器的临时授权。 */
    val pick: MediaPick? = null,
)

@Immutable
data class State(
    val stars: StarView = StarView(),
    val markers: MarkerView = MarkerView(),
    val recallTick: Int = 0,
    val schedules: ScheduleView = ScheduleView(),
    val scheduleBusy: Boolean = false,
    val schedulePreview: Pair<String, File>? = null,
    val scheduleSaved: Int = 0,
    val items: List<ChatListItem> = emptyList(),
    val quote: BubbleItem? = null,
    val quoteQuestion: QuotedQuestion? = null,
    val quotePost: QuotedPost? = null,
    val quoteTx: QuotedTransaction? = null,
    val focusComposerTick: Int = 0,
    val myPresence: Presence? = null,
    val partnerPresence: Presence? = null,
    val duo: DuoPanel = DuoPanel(),
    val partnerFocus: String? = null,
    val partnerFocusEndsAt: Long = 0L,
    val mine: Boolean = false,
    val mineFocusTitle: String = "",
    val mineFocusEndsAt: Long = 0L,
    val online: Boolean = false,
    val partnerOnline: Boolean = false,
    val partnerTyping: Boolean = false,
    val partnerStatusText: String = "",
    val partnerAvatarFile: File? = null,
    val defaultSpeaker: Boolean = false,
    val audioOnlyAnswer: Boolean = false,
    val urgent: Boolean = false,
    val noise: Boolean = false,
    val watch: Watch? = null,
    val url: String = "",
    val media: Map<String, File> = emptyMap(),
    val tools: Boolean = false,
    val searching: Boolean = false,
    val search: SearchView = SearchView(),
    val query: String = "",
    val hasMore: Boolean = false,
    val unreadCount: Int = 0,
    val firstUnread: Long = 0,
    val initialUnread: Long = 0,
    val pageReady: Boolean = false,
    val displayedQuery: String = "",
    val targetSeq: Long = 0,
    val receipt: ReceiptDetail? = null,
    val isAtBottom: Boolean = true,
    val scrollToBottomTick: Int = 0,
    val pendingScrollToKey: String? = null,
    val jumpToMsgKey: String? = null,
    val draftImages: List<DraftInlineImage> = emptyList(),
    val reactions: Map<String, List<MessageReaction>> = emptyMap(),
    /** 只在当前聊天页内存持有，重新核验期间隐藏预览。 */
    val pendingCycle: PendingCycleCard? = null,
    /** 原始预览已通过当前会话的在线核验。 */
    val cycleReady: Boolean = false,
    /** 已显式点击发送，等待服务端确认。 */
    val cycleSending: Boolean = false,
    /** 仅保留前台可见且仍获授权的消息投影。 */
    val cycleCards: Map<String, CycleCard> = emptyMap(),
    /** 正在按可见消息 ID 请求投影。 */
    val cycleLoading: Boolean = false,
    /** 原件下载进度按媒体 ID 去重。 */
    val downloads: Map<String, Int> = emptyMap(),
    /** 消费后立即清空，避免重组时重复打开。 */
    val openedMedia: OpenedMedia? = null,
    /** 插入的图片尚未全部复制到当前会话的草稿目录。 */
    val preparingImages: Boolean = false,
    val bot: BotUi = BotUi(),
    val creation: CreationView = CreationView(),
    val imageText: ImageTextView? = null,
    /** 普通话转写只停留于当前会话，关闭面板即清除。 */
    val voiceText: VoiceTextView? = null,
    /** 只在当前页面展示，不进入可恢复状态或聊天记录。 */
    val translation: TranslationView? = null,
    /** 仅提示有待用户取回的本机副本，正文留在加密存储。 */
    val recoveredDraft: Boolean = false,
    val draftUnavailable: Boolean = false,
)

sealed interface Intent {
    data class Image(val action: ImageAction) : Intent
    data class Voice(val action: VoiceAction) : Intent
    data class Translate(val action: TranslationAction) : Intent
    data class Create(val action: CreationAction) : Intent
    data class Stars(val action: StarAction) : Intent
    data class Markers(val action: MarkerAction) : Intent
    data class Schedule(val action: ScheduleAction) : Intent
    data class SchedulePreview(val row: ScheduledChat?) : Intent
    /** 接收日历选择，不触发实际发送。 */
    data class AttachCycle(val pending: PendingCycleCard) : Intent
    /** 只允许发送用户刚刚确认过的那张卡。 */
    data class SendCycle(val token: String) : Intent
    /** 移除卡片，保留普通文字。 */
    data object ClearCycle : Intent
    /** 聊天时间线中可见的日历卡片 ID。 */
    data class VisibleCycles(val ids: List<String>) : Intent
    /** 窗口暂停时立即隐藏健康资料。 */
    data class CycleActive(val active: Boolean) : Intent
    data class Type(val text: String) : Intent
    data class Send(val sticker: String = "", val fullEditor: Boolean = false) : Intent
    data class Bot(val event: BotEvent) : Intent
    data class Quote(val row: BubbleItem?) : Intent
    data class QuoteQuestion(val question: QuotedQuestion?) : Intent
    data class QuotePost(val post: QuotedPost?) : Intent
    data class QuoteTransaction(val transaction: QuotedTransaction?) : Intent
    data object Nudge : Intent
    data class Retry(val clientMsgId: String) : Intent
    data class Recall(val messageId: String) : Intent
    data class Attach(val uri: Uri, val voice: Boolean = false, val forcedKind: String? = null) : Intent
    data class InsertImageMd(val uri: Uri) : Intent
    /** 每个选取项都是独立的待发消息。 */
    data class SendAttachments(val picks: List<MediaPick>) : Intent
    /** 成品只随显式发送事件交接，不进入持久化草稿或日志。 */
    class SendGif(val ticket: GifTicket, val bytes: ByteArray) : Intent
    /** 图片只进入本地草稿，点击发送后才上传。 */
    data class InsertImages(val picks: List<MediaPick>) : Intent
    /** 取消整个气泡中的上传。 */
    data class CancelUpload(val id: String) : Intent
    /** 仅显式重试失败任务。 */
    data class RetryUpload(val id: String) : Intent
    /** 请求原件并在完成时自动打开。 */
    data class OpenAttachment(val id: String, val kind: String, val name: String = "", val mime: String = "") : Intent
    /** 界面已接收本次打开请求。 */
    data object MediaConsumed : Intent
    /** 可见区域的预览 ID，旧消息的原件 ID 只允许查缓存。 */
    data class VisibleThumbnails(val ids: List<String>) : Intent
    /** 完整本地预览已进入聊天列表的绘制流程。 */
    data class PreviewPresented(val id: String) : Intent
    data class RemoveInlineImage(val token: String) : Intent
    data class RetryInlineImage(val token: String) : Intent
    data class Open(val id: String) : Intent
    data class Dial(val video: Boolean) : Intent
    data class Link(val text: String) : Intent
    data class Control(val watch: Watch) : Intent
    data class Duo(val action: FocusAction) : Intent
    data class StartFocus(val title: String, val minutes: Int) : Intent
    data class Search(val open: Boolean, val query: String = "") : Intent
    /** 修改组合条件从第一页重查，翻页只用序号，不保存上一页原文。 */
    data class FilterSearch(val filters: SearchFilters) : Intent
    data class SearchPageChange(val older: Boolean) : Intent
    data class SearchResult(val id: String) : Intent
    data class ViewportBottom(val atBottom: Boolean) : Intent
    data class JumpToQuote(val messageId: String) : Intent
    data object ToggleDefaultSpeaker : Intent
    data object ToggleAudioOnlyAnswer : Intent
    data class ReactMessage(val messageId: String, val emoji: String) : Intent
    data object ClearHighlight : Intent
    data object ClearPendingScroll : Intent
    data object ClearDraft : Intent
    data class ReloadDraft(val discard: Boolean) : Intent
    data object ScrollToBottom : Intent
    data object LoadMore : Intent
    data object Focus : Intent
    data object Noise : Intent
    data object Tools : Intent
    data object Pierce : Intent
    data object Join : Intent
    data class Viewed(val seq: Long) : Intent
    data class Scrolling(val active: Boolean) : Intent
    data class Locate(val seq: Long) : Intent
    data class Receipt(val item: BubbleItem?) : Intent
}

private val timeFmt = DateTimeFormatter.ofPattern("HH:mm")
private val mdDateFmt = DateTimeFormatter.ofPattern("M月d日")
private val fullDateFmt = DateTimeFormatter.ofPattern("yyyy年M月d日")

const val NUDGE_SENTINEL: String = "[[loomi:nudge]]"

internal val QUOTE_MD_IMG_REGEX = Regex("!\\[[^\\]]*]\\(loomi://media/([a-zA-Z0-9_-]+)\\)")
private val QUOTE_RAW_URI_REGEX = Regex("loomi://media/[a-zA-Z0-9_-]+")
/** 历史内嵌链接中可能出现的媒体 ID，由列表和下载入口统一解析。 */
internal val mdMediaRegex = Regex("loomi://media/([a-zA-Z0-9_-]+)")

/** 净化引用预览文本（绝不暴露 loomi:// 链接），并提取首张缩略图 mediaId。 */
fun summarizeQuote(msg: Message?): Pair<String, String?> {
    if (msg == null || msg.recalledAt != null) return "引用消息" to null
    if (msg.cycleCard == 1) return CYCLE_PLACEHOLDER to null
    val firstInlineId = QUOTE_MD_IMG_REGEX.find(msg.contentMd)?.groupValues?.getOrNull(1)
    val attachments = msg.chatAttachments()
    val file = attachments.singleOrNull { it.kind == "file" }
    if (file != null) return "[文件] ${file.name}".take(45) to file.thumbId.ifBlank { null }
    val thumbId = attachments.previewId(msg.mediaId?.takeIf { msg.msgType in listOf("image", "sticker", "video") } ?: firstInlineId)
    val cleaned = msg.contentMd
        .replace(QUOTE_MD_IMG_REGEX, "[图片]")
        .replace(QUOTE_RAW_URI_REGEX, "")
        .replace(Regex("\\s+"), " ")
        .trim()
    val summary = if (cleaned.isNotBlank()) cleaned.take(45) else when (msg.msgType) {
        "image" -> "[图片]"
        "voice" -> "[语音]"
        "video" -> "[视频]"
        "sticker" -> "[表情]"
        else -> "引用消息"
    }
    return summary to thumbId
}

/** 为输入框上方的引用栏生成净化摘要与可选缩略图。 */
fun summarizeBubbleQuote(item: BubbleItem): Pair<String, String?> {
    if (item.recalled) return "引用消息" to null
    if (item.isCycleCard) return CYCLE_PLACEHOLDER to null
    val firstInlineId = QUOTE_MD_IMG_REGEX.find(item.contentMd)?.groupValues?.getOrNull(1)
    val file = item.attachments.singleOrNull { it.kind == "file" }
    if (file != null) return "[文件] ${file.name}".take(28) to file.thumbId.ifBlank { null }
    val thumbId = item.attachments.previewId(item.mediaId?.takeIf { item.msgType in listOf("image", "sticker", "video") } ?: firstInlineId)
    val cleaned = item.contentMd
        .replace(QUOTE_MD_IMG_REGEX, "[图片]")
        .replace(QUOTE_RAW_URI_REGEX, "")
        .replace(Regex("\\s+"), " ")
        .trim()
    val summary = if (cleaned.isNotBlank()) cleaned.take(28) else when (item.msgType) {
        "image" -> "[图片]"
        "voice" -> "[语音]"
        "video" -> "[视频]"
        "sticker" -> "[表情]"
        else -> "引用消息"
    }
    return summary to thumbId
}

/** 当用户删除或修改 `[图片N]` 占位符任意字符时，连同对应图片块整块移除。 */
internal fun reconcileDraftBlocks(
    oldText: String,
    newText: String,
    blocks: List<DraftInlineImage>,
): Pair<String, List<DraftInlineImage>> {
    if (blocks.isEmpty() || oldText == newText) return newText to blocks
    val minLen = minOf(oldText.length, newText.length)
    var prefix = 0
    while (prefix < minLen && oldText[prefix] == newText[prefix]) prefix++
    var suffix = 0
    while (suffix < minLen - prefix &&
        oldText[oldText.length - 1 - suffix] == newText[newText.length - 1 - suffix]
    ) suffix++

    val editStart = prefix
    val editEnd = oldText.length - suffix
    val touched = mutableSetOf<String>()
    for (b in blocks) {
        if (!newText.contains(b.token)) {
            touched.add(b.token)
            continue
        }
        val idx = oldText.indexOf(b.token)
        if (idx >= 0) {
            val bEnd = idx + b.token.length
            if (editStart < bEnd && editEnd > idx) {
                touched.add(b.token)
            }
        }
    }
    if (touched.isEmpty()) return newText to blocks

    // 从 oldText 整块切除被触碰的 [图片N] 占位符（及紧邻多余空格/换行）
    val sb = StringBuilder()
    var cursor = 0
    val spans = blocks.filter { it.token in touched }
        .mapNotNull { b -> oldText.indexOf(b.token).takeIf { it >= 0 }?.let { it to (it + b.token.length) } }
        .sortedBy { it.first }
    for ((start, end) in spans) {
        if (start > cursor) sb.append(oldText, cursor, start)
        cursor = maxOf(cursor, end)
    }
    if (cursor < oldText.length) sb.append(oldText, cursor, oldText.length)
    val cleaned = sb.toString().replace(Regex("\n{3,}"), "\n\n")
    return cleaned to blocks.filterNot { it.token in touched }
}

/** 将输入框中的 `[图片N]` 还原为标准 Markdown 图文混排文本。 */
internal fun expandDraftBlocks(text: String, blocks: List<DraftInlineImage>): String {
    var out = text
    for (b in blocks) {
        val mid = b.mediaId ?: continue
        out = out.replace(b.token, "\n![照片](loomi://media/$mid)\n")
    }
    return out.replace(Regex("\n{3,}"), "\n\n").trim()
}

/** 全屏输入抽屉实时预览：未上传完的本地图片也用 `local:<token>` 占位即时渲染。 */
internal fun previewDraftMarkdown(text: String, blocks: List<DraftInlineImage>): String {
    var out = text
    for (b in blocks) {
        val key = b.mediaId ?: "local:${b.token}"
        out = out.replace(b.token, "\n![照片](loomi://media/$key)\n")
    }
    return out.replace(Regex("\n{3,}"), "\n\n").trim()
}

@Serializable
internal data class PersistedImg(val token: String, val path: String, val mediaId: String? = null,
    val pick: MediaPick? = null, val parts: Int = 0)

@Serializable
internal data class PersistedDraft(val text: String = "", val images: List<PersistedImg> = emptyList())

private fun formatDateLabel(date: LocalDate, today: LocalDate): String = when (date) {
    today -> "今天"
    today.minusDays(1) -> "昨天"
    else -> if (date.year == today.year) date.format(mdDateFmt) else date.format(fullDateFmt)
}

/**
 * 将已送达消息与本地待发送消息合并为稳定 Key 的 UI 项列表（按时间倒序，第 0 项为最新）。
 * 使用 clientMsgId 作为唯一 stableKey，确保发送中 -> 已送达 -> 已读不换 Key 零闪烁。
 */
fun buildChatItems(
    rows: List<Message>,
    pending: List<Pending>,
    myUid: String,
    query: String = "",
    zone: ZoneId = ZoneId.systemDefault(),
    today: LocalDate = LocalDate.now(),
    unreadBoundary: Long = 0,
): List<ChatListItem> {
    val persistedClientIds = HashSet<String>(rows.size * 2)
    val byId = HashMap<String, Message>(rows.size * 2)
    rows.forEach { m ->
        persistedClientIds.add(m.clientMsgId)
        if (m.id.isNotBlank()) byId[m.id] = m
    }

    val rawNodes = ArrayList<ChatListItem>(pending.size + rows.size)

    // 待发送队列（倒序展示在最底部，即列表最前方）
    pending.asReversed().forEach { p ->
        val o = p.value
        if (o.clientMsgId in persistedClientIds) return@forEach
        if (query.isNotBlank() && !o.contentMd.contains(query, ignoreCase = true)) return@forEach
        val zdt = Instant.ofEpochSecond(p.queuedAtSec).atZone(zone)
        val qMsg = o.quoteMsgId.takeIf { it.isNotBlank() }?.let { byId[it] }
        val (qPreview, qMediaId) = if (o.quoteMsgId.isNotBlank()) summarizeQuote(qMsg) else (null to null)
        val qQuestion = if (o.quoteQuestionId.isNotBlank()) quotedQuestion(
            o.quoteQuestionId, o.quoteQuestionTitle, o.quoteQuestionAnswersJson,
        ) else null
        val qPost = if (o.quotePostId.isNotBlank()) quotedPost(
            o.quotePostId, o.quotePostAuthorId, o.quotePostTitle, o.quotePostExcerpt, o.quotePostMediaId,
        ) else null
        val qTx = if (o.quoteTxId.isNotBlank()) quotedTransaction(
            o.quoteTxId, o.quoteTxType, o.quoteTxCategory, o.quoteTxAmountCents, o.quoteTxCurrency,
            o.quoteTxAccountName, o.quoteTxToAccountName, o.quoteTxOperatorId, o.quoteTxNote,
            o.quoteTxOccurredAt, o.quoteTxReceiptMediaId,
        ) else null
        val sticker = o.msgType == "sticker" && o.mediaId.isBlank() && o.quoteMsgId.isBlank() && o.contentMd.length <= 4
        rawNodes.add(
            BubbleItem(
                stableKey = o.clientMsgId,
                messageId = "",
                seq = Long.MAX_VALUE,
                mine = true,
                status = if (p.failed) MsgStatus.Failed else MsgStatus.Sending,
                msgType = o.msgType,
                contentMd = o.contentMd,
                mediaId = o.mediaId.takeIf { it.isNotBlank() },
                quoteMsgId = o.quoteMsgId.takeIf { it.isNotBlank() },
                quotePreview = qPreview,
                quoteMediaId = qMediaId,
                quoteQuestion = qQuestion,
                quotePost = qPost,
                quoteTx = qTx,
                recalled = false,
                timeText = zdt.toLocalTime().format(timeFmt),
                dateLabel = formatDateLabel(zdt.toLocalDate(), today),
                compactWithPrev = false,
                stickerOnly = sticker,
                createdAt = p.queuedAtSec,
                transfer = p.transfer,
            )
        )
    }

    // 已落库消息（rows 已按 seq DESC 排列）：相邻同人「想你了」自动折叠为横幅
    rows.forEach { m ->
        val isNudge = m.recalledAt == null && m.contentMd == NUDGE_SENTINEL
        if (isNudge) {
            if (query.isNotBlank() && !"想你了".contains(query)) return@forEach
            val zdt = Instant.ofEpochSecond(m.createdAt).atZone(zone)
            val tText = zdt.toLocalTime().format(timeFmt)
            val dLabel = formatDateLabel(zdt.toLocalDate(), today)
            val mine = m.senderId == myUid
            val prev = rawNodes.lastOrNull()
            if (prev is NudgeBannerItem && prev.mine == mine && prev.dateLabel == dLabel &&
                prev.oldestSeq != unreadBoundary) {
                rawNodes[rawNodes.lastIndex] = prev.copy(
                    count = prev.count + 1,
                    timestamps = prev.timestamps + tText, oldestSeq = m.seq,
                )
            } else {
                rawNodes.add(
                    NudgeBannerItem(
                        stableKey = "nudge_" + m.clientMsgId.ifBlank { m.id },
                        mine = mine,
                        count = 1,
                        latestTimeText = tText,
                        timestamps = listOf(tText),
                        dateLabel = dLabel,
                        createdAt = m.createdAt, newestSeq = m.seq,
                    )
                )
            }
            return@forEach
        }
        val attachments = if (m.recalledAt == null) m.chatAttachments() else emptyList()
        // 旧客户端收到的是兼容文案，新客户端用真实文件元信息还原气泡。
        val file = attachments.singleOrNull { it.kind == "file" }
        val chatCard = m.chatCard()
        if (query.isNotBlank() && (m.recalledAt != null || !m.searchText(attachments, chatCard).contains(query, ignoreCase = true))) return@forEach
        val zdt = Instant.ofEpochSecond(m.createdAt).atZone(zone)
        val qMsg = m.quoteMsgId?.let { byId[it] }
        val (qPreview, qMediaId) = if (m.quoteMsgId != null) summarizeQuote(qMsg) else (null to null)
        val qQuestion = quotedQuestion(m.quoteQuestionId, m.quoteQuestionTitle, m.quoteQuestionAnswersJson)
        val qPost = quotedPost(m.quotePostId, m.quotePostAuthorId, m.quotePostTitle, m.quotePostExcerpt, m.quotePostMediaId)
        val qTx = quotedTransaction(
            m.quoteTxId, m.quoteTxType, m.quoteTxCategory, m.quoteTxAmountCents, m.quoteTxCurrency,
            m.quoteTxAccountName, m.quoteTxToAccountName, m.quoteTxOperatorId, m.quoteTxNote,
            m.quoteTxOccurredAt, m.quoteTxReceiptMediaId,
        )
        val sticker = m.recalledAt == null && m.mediaId == null && m.quoteMsgId == null &&
            m.msgType == "sticker" && m.contentMd.length <= 4
        val status = if (m.readAt != null) MsgStatus.Read else MsgStatus.Sent
        rawNodes.add(
            BubbleItem(
                stableKey = m.clientMsgId.ifBlank { m.id },
                messageId = m.id,
                seq = m.seq,
                mine = m.senderId == myUid,
                status = status,
                msgType = file?.kind ?: m.msgType,
                contentMd = if (file == null) m.cycleCaption() else "",
                attachments = attachments,
                chatCard = chatCard,
                unknownCard = m.botCard != null && chatCard == null,
                isCycleCard = m.cycleCard == 1 && m.recalledAt == null,
                mediaId = file?.mediaId ?: m.mediaId,
                quoteMsgId = m.quoteMsgId,
                quotePreview = qPreview,
                quoteMediaId = qMediaId,
                quoteQuestion = qQuestion,
                quotePost = qPost,
                quoteTx = qTx,
                recalled = m.recalledAt != null,
                timeText = zdt.toLocalTime().format(timeFmt),
                dateLabel = formatDateLabel(zdt.toLocalDate(), today),
                compactWithPrev = false,
                stickerOnly = sticker,
                createdAt = m.createdAt,
            )
        )
    }

    if (rawNodes.isEmpty()) return emptyList()

    fun dateOf(item: ChatListItem): String = when (item) {
        is BubbleItem -> item.dateLabel
        is NudgeBannerItem -> item.dateLabel
        is DateDividerItem -> item.label
    }

    // 计算同人连续紧凑间距，并在每天最早一条消息后面插入 DateDividerItem（因为 reverseLayout = true）
    val result = ArrayList<ChatListItem>(rawNodes.size + 8)
    for (i in rawNodes.indices) {
        val curr = rawNodes[i]
        val older = rawNodes.getOrNull(i + 1)
        val item = if (curr is BubbleItem && older is BubbleItem &&
            older.chatCard == null && curr.chatCard == null && older.mine == curr.mine &&
            older.dateLabel == curr.dateLabel &&
            kotlin.math.abs(curr.createdAt - older.createdAt) <= 180L
        ) curr.copy(compactWithPrev = true) else curr
        result.add(item)
        if (query.isBlank() && item.covers(unreadBoundary)) {
            result.add(DateDividerItem("unread_$unreadBoundary", "以下是新消息"))
        }
        val currDate = dateOf(curr)
        if (older == null || dateOf(older) != currDate) {
            // 跨日保留的失败任务位于最新消息之前，同一天可能形成两个分组。
            result.add(DateDividerItem(stableKey = "date_${currDate}_${curr.stableKey}", label = currDate))
        }
    }
    return result
}

/** 在 IO 调度器解析消息，保留全部历史缩略图 ID 以支持搜索结果中的引用。 */
private data class ChatPage(
    val messages: List<Message>,
    val items: List<ChatListItem>,
    val hasMore: Boolean,
    val thumbnails: Set<String>,
)

/** Chat 的单向状态入口。输入框草稿与消息流解耦，避免打字时触发全列表重组。 */
@OptIn(ExperimentalCoroutinesApi::class)
class ChatViewModel(
    private val api: Api,
    private val sync: Sync,
    private val calls: Calls,
    private val context: Application,
    private val io: CoroutineDispatcher,
    private val transfers: MediaTransfers,
    bills: ChatBills,
) : ScreenModel<State, Intent>(State()) {
    private val member = sync.member.value
    private val creation = ChatCreation(member, sync, bills, { state.value.creation },
        { next -> reduce { copy(creation = next) } }, ::perform)
    private val imageText = ChatImageText({ state.value.imageText }, { next -> reduce { copy(imageText = next) } },
        ::canReadImage, ::readImage, ::copyImageText, creation::reviewImage, ::perform)
    private val translator = LocalTranslation(io)
    private val translation = ChatTranslation({ state.value }, { next -> reduce { copy(translation = next) } },
        ::canTranslate, translator::prepare, translator::translate, ::perform)
    private val voiceModel by lazy { VoiceModel(File(context.noBackupFilesDir, "speech")) }
    private val voiceText = ChatVoiceText({ state.value.voiceText }, { next -> reduce { copy(voiceText = next) } },
        ::canReadVoice, { consent -> withContext(io) { voiceModel.prepare(consent) } }, ::readVoice, ::perform)
    private val duoFocus = DuoController(member, api, sync, { state.value.duo },
        { change -> reduce { copy(duo = duo.change()) } }, ::perform, ::emit)
    private val markers = ChatMarkersController(member, sync, io, { state.value.markers },
        { change -> reduce { copy(markers = markers.change()) } }, ::perform, ::emit)
    private val cache = File(context.cacheDir, "session-media/" + member.uid + "/" + member.pair.id)
    private val stars = ChatStars(member, api, sync, io, cache, { state.value.stars },
        { change -> reduce { copy(stars = stars.change()) } }, ::perform, ::emit)
    private val expiredMedia = mutableSetOf<String>()
    private var scheduleSession: String? = null
    private var schedulePreviewJob: Job? = null
    private val prefetching = java.util.Collections.synchronizedSet(mutableSetOf<String>())
    private val thumbnailSlots = Semaphore(3)
    private var thumbnailIds: Set<String> = emptySet()
    private var playbackIds: Set<String> = emptySet()
    private var pendingUris: Set<String> = emptySet()
    private val opened = ArrayDeque<Pair<String, OpenedMedia>>()
    private val decodedCache = HashMap<Long, Pair<String, Message>>()
    private val pageLimit = MutableStateFlow(60)
    private var searchJob: Job? = null
    private var access = SearchAccess(ledger = false, album = false)
    private var searchSession: String? = null
    private var locateJob: Job? = null
    private var receiptJob: Job? = null
    private var nextInlineImgNo: Int = 1
    private val draftDirectory = context.previewDirectory(member)
    private val outgoingDirectory = File(context.filesDir, "chat-drafts/${member.key}")
    private var draftReady = false
    private var draftLoad: Job
    private var draftCopy: Job? = null
    private var lastTypingSentAtMs: Long = 0L
    private var typingActiveSent: Boolean = false
    private var typingIdleJob: Job? = null
    private var partnerTypingClearJob: Job? = null
    private var draftSaveJob: Job? = null
    private val draftPrefs by lazy { context.getSharedPreferences("loomi_chat_drafts", Context.MODE_PRIVATE) }

    private val _draft = MutableStateFlow("")
    val draft: StateFlow<String> = _draft.asStateFlow()

    /** 私有票据只由指令通道接收。处理前后都绑定同一账号及配对。 */
    private val bots = ChatBots(
        member = member, state = { state.value }, reduce = ::reduce, launch = ::perform, emit = ::emit,
        submit = { session, request ->
            if (request == null) api.bot(session, member.pair.id) else api.privateBot(session, request)
        },
        memory = { keyword -> search(SearchView(SearchFilters(keyword = keyword))) },
        profiles = { session, edit -> api.botTraits(session, member.pair.id, edit) },
        weekly = { session -> api.botReports(session, member.pair.id) },
        receipt = { uri ->
            withContext(io) {
                SafeImages.readReceipt(context, uri)
            }
        },
        history = { api.transactions() },
        setText = { accept(Intent.Type(it)) },
        clearSent = { text ->
            if (_draft.value == text && state.value.botComposerEnabled()) accept(Intent.Type(""))
        },
    )

    /** 卡片不进入普通草稿、离线队列、加急信令及引用正文。 */
    private val cycles = ChatCycles(
        member = member,
        state = { state.value },
        reduce = ::reduce,
        emit = ::emit,
        launch = ::perform,
        preview = api::previewCycleCard,
        fetch = api::cycleCards,
        send = api::sendCycleCard,
        receive = { sync.receiveSentCard(member, it) },
        clearSentText = { text ->
            if (_draft.value == text && state.value.draftImages.isEmpty()) {
                _draft.value = ""
                scheduleDraftPersist("", emptyList())
                notifyTyping("")
            }
        },
    )

    init {
        draftLoad = restorePersistedDraft()
        perform {
            combine(api.sessions, sync.member) { session, current ->
                session?.takeIf { it.user.id == member.uid }?.sessionId to current
            }.collect { (sessionId, current) ->
                val reader = sessionId?.takeIf { current.paired && current.key == member.key }
                if (searchSession != reader) {
                    if (searchSession != null) {
                        locateJob?.cancel()
                        closeSearch()
                        reduce { copy(targetSeq = 0L, jumpToMsgKey = null) }
                    }
                    searchSession = reader
                }
                bots.bind(sessionId, current)
                val active = sessionId?.takeIf { current.writable && current.key == member.key }
                if (active != scheduleSession) {
                    if (scheduleSession != null && botInput(_draft.value) != null) _draft.value = ""
                    scheduleSession = active
                    imageText.clear()
                    voiceText.clear()
                    translation.clear()
                    creation.clear()
                    stars.clear()
                    markers.bind(active)
                    duoFocus.bind(active)
                    schedulePreviewJob?.cancel()
                    reduce { copy(schedules = ScheduleView(), scheduleBusy = false, schedulePreview = null) }
                }
            }
        }
        perform {
            sync.chatNotices.filterIsInstance<ChatNotice.Recall>().collect { notice ->
                if (notice.pair != member.pair.id) return@collect
                // 先清掉旧页并取消在途读取，撤回事务已经提交，下一次读取只会见到占位。
                if (state.value.searching) search(state.value.search)
                if (state.value.creation.source?.message == notice.id) creation.clear()
                val image = state.value.imageText?.target
                if (image != null && (image.source.message == notice.id || image.id in notice.media)) imageText.clear()
                val voice = state.value.voiceText?.target
                if (voice != null && (voice.source.message == notice.id || voice.id in notice.media)) voiceText.clear()
                val translated = state.value.translation?.target
                if (translated != null && (translated.source.message == notice.id || translated.voiceId in notice.media)) {
                    translation.clear()
                }
                stars.recalled(notice.id)
                markers.recalled(notice.id)
                cycles.forget(notice.id)
                expiredMedia.addAll(notice.media)
                opened.removeAll { it.first in notice.media }
                reduce { copy(quote = quote?.takeUnless { it.messageId == notice.id },
                    openedMedia = opened.firstOrNull()?.second, media = media - notice.media,
                    reactions = reactions - notice.id, receipt = null, recallTick = recallTick + 1) }
            }
        }
        perform { api.cardOnline.collect(cycles::connected) }
        perform {
            api.sessions.map { it?.takeIf { s -> s.user.id == member.uid }?.sessionId }
                .distinctUntilChanged().collect(cycles::session)
        }
        perform { sync.member.collect(cycles::membership) }
        perform {
            api.events.filter { it.couple_id == member.pair.id }.collect { event ->
                if (event.type == "cycle.changed" || event.type == "chat.recall") cycles.invalidate()
            }
        }
        perform {
            sync.member.collect { m ->
                reduce { copy(partnerOnline = m.pair.partnerOnline) }
                if (m.partnerAvatar.isNotBlank() && state.value.partnerAvatarFile == null) {
                    safely {
                        val file = sync.cache.download(m, DownloadFolder.Avatar, m.partnerAvatar)
                        reduce { copy(partnerAvatarFile = file) }
                    }
                }
            }
        }
        perform {
            fun formatPresence(p: Presence?): String {
                if (p == null) return ""
                val parts = buildList {
                    if (p.batteryPct > 0) add("电量 ${p.batteryPct}%")
                    if (p.dndEnabled == 1) add("勿扰已开")
                }
                return parts.joinToString(" · ")
            }
            // 推送中的撤回优先于之前发出的 GET；两侧各自维护序号。
            var mineSequence = 0L
            var partnerSequence = 0L
            launch(start = CoroutineStart.UNDISPATCHED) {
                api.events.filter {
                    it.user_id == member.uid && it.couple_id == member.pair.id &&
                        (it.type == "presence.status" || it.type == "presence.location")
                }.collect { ev ->
                    val mine = runCatching { codec.decodeFromJsonElement<Presence>(ev.data) }.getOrNull()
                    if (mine != null) {
                        mineSequence++
                        reduce { copy(myPresence = mine.visibleLocation()) }
                    }
                }
            }
            launch {
                while (isActive) {
                    safely {
                        val before = partnerSequence
                        val partner = api.partner()
                        if (before == partnerSequence) reduce {
                            copy(partnerPresence = partner?.visibleLocation(), partnerStatusText = formatPresence(partner))
                        }
                    }
                    safely {
                        val before = mineSequence
                        val mine = api.myPresence()
                        if (before == mineSequence) reduce { copy(myPresence = mine?.visibleLocation()) }
                    }
                    delay(60000)
                }
            }
            launch { safely { sync.refresh() } }
            launch(start = CoroutineStart.UNDISPATCHED) {
                api.events.filter { it.user_id != member.uid && it.couple_id == member.pair.id }.collect { ev ->
                    if (ev.type == "location.focus" || ev.type == "cycle.changed" || ev.type == "chat.card") return@collect
                    // 系统卡片以接收方视角同步，不能据此把离线伴侣显示为在线。
                    if (ev.type == "chat.message" && codec.decodeFromJsonElement<Message>(ev.data).chatCard() != null) return@collect
                    reduce { copy(partnerOnline = true) }
                    when (ev.type) {
                        "presence.status", "presence.location" -> {
                            val p = codec.decodeFromJsonElement<Presence>(ev.data)
                            partnerSequence++
                            reduce { copy(partnerPresence = p.visibleLocation(), partnerStatusText = formatPresence(p)) }
                        }
                        "chat.typing" -> {
                            val t = runCatching { codec.decodeFromJsonElement<Typing>(ev.data) }.getOrNull()
                            if (t?.active == true) {
                                reduce { copy(partnerTyping = true) }
                                partnerTypingClearJob?.cancel()
                                partnerTypingClearJob = launch {
                                    delay(5500)
                                    reduce { copy(partnerTyping = false) }
                                }
                            } else {
                                partnerTypingClearJob?.cancel()
                                reduce { copy(partnerTyping = false) }
                            }
                        }
                        "chat.message" -> {
                            partnerTypingClearJob?.cancel()
                            reduce { copy(partnerTyping = false) }
                        }
                        "chat.react" -> {
                            val r = runCatching { codec.decodeFromJsonElement<MessageReaction>(ev.data) }.getOrNull()
                            if (r != null && r.messageId.isNotBlank()) {
                                reduce {
                                    val list = reactions[r.messageId].orEmpty()
                                    val next = if (r.deleted) {
                                        list.filterNot { it.userId == r.userId && it.emoji == r.emoji }
                                    } else if (list.any { it.userId == r.userId && it.emoji == r.emoji }) {
                                        list
                                    } else {
                                        list + r
                                    }
                                    copy(reactions = reactions + (r.messageId to next))
                                }
                            }
                        }
                    }
                }
            }
            while (isActive) {
                delay(15000)
                safely {
                    val refreshed = sync.refresh()
                    reduce { copy(partnerOnline = refreshed.pair.partnerOnline) }
                }
            }
        }

        perform {
            sync.reading.filter { it.owner == member.key }.collect { p ->
                reduce { copy(unreadCount = p.count, firstUnread = p.first) }
            }
        }
        perform {
            val timeline = sync.timeline()
            val initial = sync.reading.first { it.owner == member.key }
            if (initial.first > 0) expandTo(initial.first)
            reduce { copy(initialUnread = initial.first) }
            val messagesFlow = pageLimit.flatMapLatest { limit -> timeline.messagesPaged(member.key, limit) }
            val pendingFlow = timeline.pending(member.key)
            val countFlow = timeline.messageCount(member.key)

            val tasks = transfers.tasks.map { list -> list.filter { it.owner == member.key } }
            val structural = tasks.map { list -> list.map { it.copy(progress = 0) } }.distinctUntilChanged()
            combine(messagesFlow, pendingFlow, countFlow, structural) { rows, outbox, totalCount, jobs ->
                withContext(io) {
                    val zone = ZoneId.systemDefault()
                    val today = LocalDate.now(zone)
                    val decoded = rows.map { row ->
                        val cached = decodedCache[row.seq]
                        if (cached != null && cached.first == row.payload) cached.second
                        else codec.decodeFromString<Message>(row.payload).also { decodedCache[row.seq] = row.payload to it }
                    }
                    // 清除已撤回或离开当前页面的正文缓存。
                    decodedCache.keys.retainAll(rows.mapTo(hashSetOf()) { it.seq })
                    val ordinary = outbox.map { Pending(codec.decodeFromString(it.payload), it.failed, it.queued / 1000L, queuedAtMs = it.queued) }
                    val pend = mergePending(member.key, ordinary, jobs)
                    val items = buildChatItems(decoded, pend, member.uid, "", zone, today, initial.first)
                    val thumbnails = decoded.asSequence().flatMap { it.chatAttachments() }
                        .map { it.thumbId }.filter { it.isNotBlank() }.toSet()
                    ChatPage(decoded, items, totalCount > decoded.size, thumbnails)
                }
            }.onEach { (decoded, items, _, thumbnails) ->
                cycles.reconcile(items)
                thumbnailIds = thumbnails
                // 与页面一次性更新，避免每次滚动为了核对语音而遍历整段历史。
                playbackIds = decoded.mapNotNullTo(hashSetOf()) { row ->
                    row.mediaId?.takeIf { row.recalledAt == null && (row.msgType == "voice" || row.msgType == "sticker") }
                }
                prefetchMedia(decoded)
            }.combine(tasks) { page, jobs -> page.copy(items = page.items.withProgress(jobs)) }
                .combine(sync.reading.filter { it.owner == member.key }.map { it.partnerThrough }.distinctUntilChanged()) { page, through ->
                    page.copy(items = page.items.map { row ->
                        if (row is BubbleItem && row.mine && row.seq in 1..through && row.status == MsgStatus.Sent)
                            row.copy(status = MsgStatus.Read) else row
                    })
                }.collect { page ->
                val items = page.items
                state.value.imageText?.target?.let { target ->
                    if (items.none { it is BubbleItem && it.messageId == target.source.message &&
                            it.seq == target.source.seq && it.imageChoices().any { option -> option.value == target.id } }) imageText.clear()
                }
                if (state.value.voiceText?.target?.visible(items) == false) voiceText.clear()
                state.value.translation?.let { view ->
                    if (view.target.original(items, state.value.voiceText) != view.original) translation.clear()
                }
                val previews = pendingPreviews(items)
                reduce { copy(items = items, hasMore = page.hasMore, media = media - pendingUris + previews,
                    pageReady = true) }
                pendingUris = previews.keys
            }
        }

        perform {
            sync.focus.collect { rows ->
                val partner = rows.firstOrNull { it.userId == member.pair.partnerId }
                val mineRow = rows.firstOrNull { it.userId == member.uid }
                reduce {
                    copy(
                        partnerFocus = partner?.title,
                        partnerFocusEndsAt = partner?.endsAt ?: 0L,
                        mine = mineRow != null,
                        mineFocusTitle = mineRow?.title.orEmpty(),
                        mineFocusEndsAt = mineRow?.endsAt ?: 0L,
                        urgent = false,
                    )
                }
            }
        }

        perform {
            api.events.filter { it.type == "watch.sync" && it.user_id != member.uid }.collect {
                val watch = codec.decodeFromJsonElement<Watch>(it.data)
                if (watch.url.startsWith("https://") && state.value.watch?.url == watch.url)
                    reduce { copy(watch = watch) }
                else if (watch.url.startsWith("https://")) {
                    reduce { copy(url = watch.url) }
                    emit("对方邀请你一起看")
                }
            }
        }

        perform {
            safely {
                val rows = api.messageReactions()
                reduce { copy(reactions = rows.groupBy { it.messageId }) }
            }
        }
        perform {
            val last = api.cowatch().maxByOrNull { it.createdAt }
            reduce { copy(url = last?.url.orEmpty()) }
        }
    }

    /** 撤回与下载完成可能交错，拒绝重新发布失效的文件。 */
    private suspend fun canPublish(id: String, file: File): Boolean {
        if (id !in expiredMedia && sync.member.value.key == member.key) return true
        withContext(io) { file.delete() }
        return false
    }

    /** 复用原件与缩略图的完整下载路径，不能跨会话回填语音、贴纸和引用。 */
    private suspend fun readCachedMedia(id: String): File {
        val session = requireNotNull(currentSession())
        return withContext(io) {
            requireNotNull(cachedAttachment(cache, id) { tmp ->
                api.downloadAttachment(id, tmp, session) {}
                require(currentSession() == session)
            })
        }
    }

    private fun prefetchMedia(list: List<Message>) {
        val ids = buildSet {
            list.take(30).forEach { msg ->
                if (msg.recalledAt == null) {
                    val mid = msg.mediaId
                    if (!mid.isNullOrBlank() && msg.msgType in listOf("sticker", "voice")) add(mid)
                    msg.quotePostMediaId?.takeIf { it.isNotBlank() }?.let(::add)
                    msg.quoteTxReceiptMediaId?.takeIf { it.isNotBlank() }?.let(::add)
                }
            }
        }
        ids.forEach { id ->
            if (state.value.media.containsKey(id) || !prefetching.add(id)) return@forEach
            perform {
                try {
                    val file = readCachedMedia(id)
                    if (!canPublish(id, file)) return@perform
                    reduce { copy(media = media + (id to file)) }
                } finally { prefetching.remove(id) }
            }
        }
    }

    /** 引用广场说说首图或流水凭证时异步预取缩略图；失败不弹出错误提示。 */
    private fun prefetchQuoteMedia(id: String?) {
        if (id.isNullOrBlank() || state.value.media.containsKey(id) || !prefetching.add(id)) return
        perform {
            try {
                val file = readCachedMedia(id)
                if (!canPublish(id, file)) return@perform
                reduce { copy(media = media + (id to file)) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                // 缩略图不可用不应阻断引用与发送。
            } finally {
                prefetching.remove(id)
            }
        }
    }

    /** 下载时绑定当前登录会话，并防止切换配对后继续显示前一对的文件。 */
    private suspend fun currentSession(): String? {
        val session = api.sessions.first() ?: return null
        val active = sync.member.value
        return session.sessionId.takeIf { session.user.id == member.uid && active.key == member.key && active.paired }
    }

    /** 服务端声明过的可见缩略图才联网。无预览的媒体与旧消息仅查询已有缓存。 */
    private fun showThumbnails(ids: List<String>) {
        for (id in ids.distinct()) {
            if (id in playbackIds) {
                perform {
                    val known = state.value.media[id]
                    if (known != null && withContext(io) { known.isFile && known.length() > 0 }) return@perform
                    // 先卸载旧播放器，确保同一路径重新下载后也会重新创建播放器。
                    if (known != null) reduce { copy(media = media - id) }
                    if (id !in expiredMedia && state.value.items.containsAttachment(id)) prefetchQuoteMedia(id)
                }
                continue
            }
            if (!attachmentId.matches(id) || id in state.value.media || !prefetching.add(id)) continue
            perform {
                try {
                    safely {
                        val file = thumbnailSlots.withPermit {
                            val session = if (id in thumbnailIds) currentSession() else null
                            withContext(io) {
                                cachedAttachment(cache, id, if (session == null) null else { tmp ->
                                    api.downloadAttachment(id, tmp, session) {}
                                    require(currentSession() == session)
                                })
                            }
                        }
                        if (file != null && canPublish(id, file)) {
                            reduce { copy(media = media + (id to file)) }
                        }
                    }
                } finally {
                    prefetching.remove(id)
                }
            }
        }
    }

    /** 除了可见气泡，还要核对原配对的持久化撤回标记、原件和登录会话。 */
    private suspend fun canReadOriginal(
        owner: String, source: ChatSource, id: String?, session: String, matches: (Message, Membership) -> Boolean,
    ): Boolean {
        if (member.key != owner || session != scheduleSession || currentSession() != session) return false
        val timeline = sync.timeline()
        val payload = timeline.storedPayload(owner, source.seq) ?: return false
        val row = codec.decodeFromString<Message>(payload)
        if (timeline.metadata(owner, "chat-recall/${source.message}") != null) return false
        return currentSession() == session && session == scheduleSession && id !in expiredMedia &&
            matches(row, sync.member.value)
    }

    /** 文字或原语音必须仍在当前会话可读，翻译器不接触消息附件与账户信息。 */
    private suspend fun canTranslate(target: TranslationTarget, original: String, session: String): Boolean =
        canReadOriginal(target.owner, target.source, target.voiceId, session) { row, active ->
            target.matches(row, active, original)
        }

    /** 限制到页面仍能选中的原图。 */
    private suspend fun canReadImage(target: ChatImage, session: String): Boolean =
        canReadOriginal(target.owner, target.source, target.id, session, target::matches) && state.value.items.any {
            it is BubbleItem && it.messageId == target.source.message && it.seq == target.source.seq &&
                it.imageChoices().any { option -> option.value == target.id }
        }

    /** 下载模型之后及展示转写之前也要检查原语音。 */
    private suspend fun canReadVoice(target: ChatVoice, session: String): Boolean =
        canReadOriginal(target.owner, target.source, target.id, session, target::matches) && target.visible(state.value.items)

    /** 复用聊天原件授权，识别器只接收文件描述符，不能访问聊天网络。 */
    private suspend fun readVoice(target: ChatVoice, session: String, retry: Boolean): VoiceText = withContext(io) {
        readPrivateAttachment(cache, target.id, retry, { open ->
            api.streamAttachment(target.id, session, open)
        }) { handle -> transcribeSpeech(handle.fd, voiceModel.directory) }
    }

    /** 不向普通预览缓存写入识别原件，缓存损坏后允许本人主动重新获取。 */
    private suspend fun readImage(target: ChatImage, session: String, retry: Boolean): ImageText = withContext(io) {
        readImageSource(cache, target.id, retry, { open ->
            api.streamAttachment(target.id, session, open)
        }, SafeImages::readText)
    }

    /** 只有主动复制才进入系统剪贴板，敏感标记隐藏系统浮窗中的内容。 */
    private fun copyImageText(text: String): Unit {
        val clip = ClipData.newPlainText("图片文字", text)
        clip.description.extras = PersistableBundle().apply { putBoolean("android.content.extra.IS_SENSITIVE", true) }
        requireNotNull(context.getSystemService(ClipboardManager::class.java)).setPrimaryClip(clip)
    }

    /** 点击才下载原件。按 ID 去重，同时完成的多次点击按完成顺序逐个交给界面。 */
    private fun openAttachment(request: Intent.OpenAttachment) {
        val id = request.id
        val s = state.value
        if (!attachmentId.matches(id) || id in s.downloads || opened.any { it.first == id }) return
        if (!s.items.containsAttachment(id)) return
        reduce { copy(downloads = downloads + (id to 0)) }
        perform {
            try {
                val session = currentSession() ?: return@perform
                val file = withContext(io) {
                    cachedAttachment(cache, id) { tmp ->
                        api.downloadAttachment(id, tmp, session) { progress ->
                            reduce { copy(downloads = downloads + (id to progress.coerceIn(0, 100))) }
                        }
                        require(currentSession() == session)
                    }
                } ?: return@perform
                if (session != currentSession() || !canPublish(id, file) || !state.value.items.containsAttachment(id)) return@perform
                opened.addLast(id to OpenedMedia(file, request.kind, request.name, request.mime))
                reduce { copy(media = media + (id to file), openedMedia = opened.first().second) }
            } finally {
                reduce { copy(downloads = downloads - id) }
            }
        }
    }

    /** 语音消息保留原有的录音采集和临时文件流程。 */
    private suspend fun copyUriToTemp(uri: Uri): File = withContext(io) {
        val target = File.createTempFile("upload", ".bin", context.cacheDir)
        try {
            context.contentResolver.openInputStream(uri)!!.use { input ->
                target.outputStream().use { out ->
                    val bytes = ByteArray(65536)
                    var size = 0
                    while (true) {
                        ensureActive()
                        val count = input.read(bytes)
                        if (count <= 0) break
                        size += count
                        require(size <= 67108864)
                        out.write(bytes, 0, count)
                    }
                }
            }
            require(target.length() > 0L)
            target
        } catch (e: Exception) { target.delete(); throw e }
    }

    /** 录音沿用语音上传和播放协议。文件选择器中的音频由独立附件队列处理。 */
    private suspend fun attachVoice(uri: Uri) {
        val file = copyUriToTemp(uri)
        try {
            val session = requireNotNull(currentSession())
            val media = api.upload(file)
            val kind = "voice"
            val cached = withContext(io) {
                requireNotNull(cachedAttachment(cache, media.id) { tmp ->
                    MediaUse.copyToStage(file, tmp)
                    require(currentSession() == session)
                })
            }
            val key = messageKey()
            reduce {
                copy(
                    media = this.media + (media.id to cached),
                    pendingScrollToKey = key,
                    scrollToBottomTick = scrollToBottomTick + 1,
                )
            }
            sync.enqueue(Outgoing(key, kind, mediaId = media.id))
        } finally { file.delete() }
    }

    /** 在主线程同步移交给应用级队列，离开聊天页不取消任务。 */
    private fun sendAttachments(picks: List<MediaPick>) {
        val jobs = standaloneTransfers(member.key, picks, System.currentTimeMillis())
        require(sync.member.value.key == member.key && sync.member.value.writable)
        transfers.enqueue(member, jobs.map { it.copy(urgent = state.value.urgent && state.value.partnerFocus != null) })
        reduce {
            copy(
                pendingScrollToKey = jobs.last().message.clientMsgId,
                scrollToBottomTick = scrollToBottomTick + 1,
            )
        }
    }

    /** 仅提交当前预览的 GIF。失败保留编辑页，不修改文字、引用、插图或其他待发任务。 */
    private fun sendGif(intent: Intent.SendGif): Unit {
        val session = scheduleSession ?: return
        val current = state.value
        if (current.stars.gif !== intent.ticket || intent.ticket.owner != member.key || current.stars.busy) return
        reduce { copy(stars = stars.copy(busy = true, error = "")) }
        perform {
            try {
                if (currentSession() != session || state.value.stars.gif !== intent.ticket) return@perform
                val id = transfers.enqueueGif(member, session, intent.bytes, current.urgent && current.partnerFocus != null)
                ensureActive()
                if (state.value.stars.gif !== intent.ticket) return@perform
                stars.clear()
                reduce { copy(pendingScrollToKey = id, scrollToBottomTick = scrollToBottomTick + 1) }
            } finally {
                if (isActive && state.value.stars.gif === intent.ticket) {
                    reduce { copy(stars = stars.copy(busy = false, error = "未能保存 GIF，请确认登录与可用空间后重试")) }
                }
            }
        }
    }

    /** 批量插图只复制到当前配对的私有目录，整批成功后一次写入草稿。 */
    private fun insertImages(picks: List<MediaPick>) {
        val s = state.value
        if (s.preparingImages) return emit("请等待上一批图片处理完成")
        if (picks.isEmpty()) return
        if (picks.size + s.draftImages.size > 9) return emit("一条消息最多插入 9 张图片")
        if (picks.any { it.kind != "image" || it.sizeBytes > 67_108_864L }) return emit("请选择不超过 64 MiB 的图片")
        reduce { copy(preparingImages = true) }
        draftCopy = perform {
            val staged = mutableListOf<Pair<MediaPick, File>>()
            var adopted = false
            try {
                withContext(io) {
                    draftDirectory.mkdirs()
                    for (pick in picks) {
                        ensureActive()
                        val uri = Uri.parse(pick.uri)
                        require(uri.scheme == "content")
                        val file = File(draftDirectory, "${messageKey()}.bin")
                        stageSource(context, uri, file)
                        staged.add(pick.copy(uri = Uri.fromFile(file).toString(), sizeBytes = file.length(), mediaId = "") to file)
                    }
                }
                if (sync.member.value.key != member.key || state.value.pendingCycle != null) return@perform
                var text = _draft.value
                val images = state.value.draftImages.toMutableList()
                for ((pick, file) in staged) {
                    var token: String
                    do { token = "[图片${nextInlineImgNo++}]" } while (token in text)
                    if (text.isNotBlank() && !text.endsWith("\n") && !text.endsWith(" ")) text += " "
                    text += "$token "
                    images.add(DraftInlineImage(token, file, pick = pick.copy(token = token)))
                }
                draftSaveJob?.cancel()
                // 保存成功后再公布草稿，失败时清理的副本不会残留在编辑器中。
                val before = _draft.value
                persistDraft(text, images)
                if (_draft.value != before) {
                    // 复制大图时允许继续输入，保留这一刻的文字及刚生成的插图。
                    val additions = images.takeLast(staged.size)
                    text = (_draft.value.trimEnd() + " " + additions.joinToString(" ") { it.token } + " ").trimStart()
                    scheduleDraftPersist(text, images)
                }
                _draft.value = text
                reduce { copy(draftImages = images.toList()) }
                adopted = true
            } catch (_: MediaPreparationException) {
                emit("图片读取失败，请选择可用且不超过 64 MiB 的图片")
            } finally {
                if (!adopted) withContext(NonCancellable + io) { staged.forEach { it.second.delete() } }
                reduce { copy(preparingImages = false) }
            }
        }
    }

    /** 只删除用户从草稿中移除的图片。发送后的副本由上传队列在成功或取消时释放。 */
    private fun discardImages(images: List<DraftInlineImage>) {
        if (images.isEmpty()) return
        perform {
            withContext(io) {
                images.forEach { block ->
                    if (block.localFile.parentFile == draftDirectory) block.localFile.delete()
                }
            }
        }
    }

    /** 备份草稿是独立的本机收件格，不得覆盖活动输入框或沿用任何引用。 */
    private var takingDraft = false

    internal fun checkRecovered(): Unit {
        if (!member.writable) return
        perform {
            val raw = sync.archive().read(member.key, "chat.restored")
            reduce { copy(recoveredDraft = raw != null && member.key == sync.member.value.key) }
        }
    }

    /** 只在同一会话的事务里接管正文、图片并删除恢复收件格。 */
    internal fun takeRecovered(discard: Boolean): Unit {
        fun available(): Boolean = draftReady && _draft.value.isBlank() && state.value.run {
            draftImages.isEmpty() && !preparingImages && quote == null && quotePost == null &&
                quoteQuestion == null && quoteTx == null && pendingCycle == null && !scheduleBusy
        }
        if (takingDraft || !discard && !available()) return
        takingDraft = true
        perform {
            val staged = mutableListOf<DraftInlineImage>()
            var adopted = false
            try {
                val session = currentSession() ?: return@perform
                if (!discard) draftSaveJob?.join()
                val result = sync.backupTransaction(member, session, { check(discard || available()) }) { dao, timeline ->
                    val saved = dao.read(member.key, "chat.restored") ?: return@backupTransaction null
                    val next = if (discard) null else codec.decodeFromString<ChatDraftBackup>(saved)
                    if (next != null) {
                        check(!draftPrefs.contains(member.key) && dao.read(member.key, EDITOR) == null)
                        next.prepare(draftDirectory, staged)
                        dao.writeEditor(timeline, member.key, draftDirectory, next.text, staged)
                    }
                    timeline.dropIndex(member.key, "chat.restored")
                    next
                }
                if (result != null && currentSession() == session && available()) {
                    _draft.value = result.text
                    reduce { copy(draftImages = staged.toList()) }
                    adopted = true
                }
                reduce { copy(recoveredDraft = false) }
            } finally {
                takingDraft = false
                if (!adopted) staged.forEach { it.localFile.delete() }
            }
        }
    }

    /** 跨页面交接等本机输入恢复后再追加，避免覆盖已有正文。 */
    internal suspend fun awaitDraftReady(): Boolean {
        draftLoad.join()
        return draftReady
    }

    /** 先读加密分区，旧偏好仅在成功迁移后清除。 */
    private fun restorePersistedDraft(discard: Boolean = false): Job = perform {
        if (!member.writable) return@perform
        try {
            val session = requireNotNull(currentSession())
            val legacy = if (discard) null else draftPrefs.getString(member.key, null)
            val stored = sync.backupTransaction(member, session, {}) { dao, _ ->
                if (discard) {
                    dao.clearEditor(member.key)
                    null
                } else dao.openEditor(member.key, draftDirectory)
            }
            val saved = stored ?: legacy?.let { codec.decodeFromString<PersistedDraft>(it) }
            check(currentSession() == session)
            if (discard) {
                draftPrefs.edit { remove(member.key) }
                withContext(io) { draftDirectory.deleteRecursively() }
            }
            if (saved != null) restoreEditor(saved)
            draftReady = true
            reduce { copy(draftUnavailable = false) }
            if (legacy != null) persistDraft(_draft.value, state.value.draftImages)
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            // 损坏内容不交给日志。未读出的原件保留到本人选择清除。
            if (!draftReady) reduce { copy(draftUnavailable = true) }
            emit(if (draftReady) "草稿暂未迁移，请稍后再试" else "读取草稿失败，请检查剩余空间后重试")
        }
    }

    /** 老版本插图复制到当前预览目录。原文件在加密提交前保持可用。 */
    private suspend fun restoreEditor(saved: PersistedDraft): Unit {
        val restoredImgs = withContext(io) {
            saved.images.map { img ->
                val source = File(img.path)
                val file = if (source.parentFile == outgoingDirectory && source.isFile &&
                    source.canonicalFile == source && source.name.matches(Regex("[a-f0-9-]{36}\\.bin"))) {
                    source.copyTo(File(draftDirectory, messageKey() + ".bin"))
                } else source
                if (file.parentFile in setOf(context.cacheDir, draftDirectory) && file.isFile && file.length() > 0L) {
                    val pick = img.pick?.takeIf { file.parentFile == draftDirectory }
                        ?.copy(uri = Uri.fromFile(file).toString(), token = img.token, mediaId = "")
                    DraftInlineImage(img.token, file, img.mediaId, failed = img.mediaId.isNullOrBlank() && pick == null, pick = pick)
                } else DraftInlineImage(img.token, file, img.mediaId, failed = img.mediaId.isNullOrBlank())
            }
        }
        val maxIdx = restoredImgs.mapNotNull { Regex("\\[图片(\\d+)]").matchEntire(it.token)?.groupValues?.getOrNull(1)?.toIntOrNull() }.maxOrNull() ?: 0
        nextInlineImgNo = maxOf(nextInlineImgNo, maxIdx + 1)
        _draft.value = saved.text
        val mediaMap = restoredImgs.mapNotNull { b ->
            b.mediaId?.takeIf { b.localFile.isFile }?.let { it to b.localFile }
        }.toMap()
        if (restoredImgs.isNotEmpty() || mediaMap.isNotEmpty()) {
            reduce { copy(draftImages = restoredImgs, media = media + mediaMap) }
        }
    }

    /** 切页时先保存最后一次输入，避免 250 毫秒防抖被页面销毁取消。 */
    internal fun leaveComposer(memory: ChatQuoteMemory?) {
        creation.clear()
        stars.clear()
        markers.close()
        memory?.capture(member.key, state.value)
        draftSaveJob?.cancel()
        if (draftReady && !takingDraft && !handingOff) {
            val text = _draft.value
            val images = state.value.draftImages
            perform { withContext(NonCancellable) { persistDraft(text, images) } }
        }
    }

    internal fun restoreReferences(memory: ChatQuoteMemory?) {
        memory ?: return
        val seq = memory.sequence(member.key)
        if (seq == null) {
            val restored = memory.restore(member.key, state.value)
            reduce { restored }
            return
        }
        val tick = state.value.recallTick
        perform {
            val payload = sync.timeline().storedPayload(member.key, seq)
            val row = payload?.let { codec.decodeFromString<Message>(it) }
            val live = row?.takeIf { it.coupleId == member.pair.id && it.recalledAt == null }
            val items = buildChatItems(listOfNotNull(live), emptyList(), member.uid)
            val restored = memory.restore(member.key, state.value.copy(items = items))
            if (restored.quote != null && member.key == sync.member.value.key && state.value.recallTick == tick) reduce { copy(quote = restored.quote) }
        }
    }

    /** 编辑防抖。空稿立即落库，避免清空后立即关闭页面复原旧稿。 */
    private fun scheduleDraftPersist(text: String, blocks: List<DraftInlineImage>): Unit {
        draftSaveJob?.cancel()
        draftSaveJob = perform {
            if (text.isNotBlank() || blocks.isNotEmpty()) delay(250)
            persistDraft(text, blocks)
        }
    }

    /** 更新索引与图块共用同一事务。旧版源文件若仍由待发队列引用，交由队列释放。 */
    private suspend fun persistDraft(text: String, blocks: List<DraftInlineImage>): Unit {
        val session = requireNotNull(currentSession())
        val legacy = draftPrefs.getString(member.key, null)
        val pending = sync.backupTransaction(member, session, {}) { dao, timeline ->
            dao.writeEditor(timeline, member.key, draftDirectory, text, blocks)
            if (legacy == null) null else dao.read(member.key, "chat.media.jobs")
        }
        if (legacy != null && legacy == draftPrefs.getString(member.key, null)) withContext(io) {
            draftPrefs.edit { remove(member.key) }
            for (img in codec.decodeFromString<PersistedDraft>(legacy).images) {
                val source = File(img.path)
                if (source.parentFile == outgoingDirectory && source.canonicalFile == source &&
                    source.name.matches(Regex("[a-f0-9-]{36}\\.bin")) && !pending.orEmpty().contains(source.name)) {
                    source.delete()
                }
            }
        }
    }

    /** 仅在明确发送后生成队列独占的文件。入队失败仅回收这次新建的文件。 */
    private suspend fun enqueueEditor(task: MediaTransfer): Unit = withContext(io) {
        val staged = mutableListOf<File>()
        var accepted = false
        try {
            val session = requireNotNull(currentSession())
            val parts = sync.backupTransaction(member, session, {}) { dao, _ ->
                val saved = codec.decodeFromString<PersistedDraft>(requireNotNull(dao.read(member.key, EDITOR)))
                task.parts.map { part ->
                    val source = File(requireNotNull(part.pick.uri.toUri().path))
                    require(source.parentFile == draftDirectory)
                    val image = saved.images.single { it.path == source.name && it.token == part.pick.token }
                    val target = dao.preview(member.key, image, outgoingDirectory, messageKey() + ".bin")
                    staged.add(target)
                    part.copy(pick = part.pick.copy(uri = Uri.fromFile(target).toString()))
                }
            }
            transfers.enqueueDurably(member, listOf(task.copy(parts = parts)))
            accepted = true
        } finally {
            if (!accepted) staged.forEach { it.delete() }
        }
    }

    /** 预览可重新解密，不属于待发送队列。 */
    override fun onCleared(): Unit {
        draftDirectory.deleteRecursively()
    }

    private fun notifyTyping(text: String) {
        if (!member.writable) return
        if (text.isBlank()) {
            typingIdleJob?.cancel()
            if (typingActiveSent) {
                typingActiveSent = false
                launch { safely { api.signal("chat.typing", Typing(false)) } }
            }
            return
        }
        val nowMs = System.currentTimeMillis()
        if (!typingActiveSent || nowMs - lastTypingSentAtMs >= 2500L) {
            typingActiveSent = true
            lastTypingSentAtMs = nowMs
            launch { safely { api.signal("chat.typing", Typing(true)) } }
        }
        typingIdleJob?.cancel()
        typingIdleJob = launch {
            delay(4000)
            if (typingActiveSent) {
                typingActiveSent = false
                safely { api.signal("chat.typing", Typing(false)) }
            }
        }
    }

    private var handingOff = false

    /** 聊天窗口退出后不阻塞已经离屏的预览。 */
    internal fun mediaWindow(active: Boolean) {
        transfers.chatActive(active)
        translation.setVisible(active)
        // 设置页清理后，返回聊天只重新加载预览；原件仍由本人点击打开。
        if (active && state.value.media.isNotEmpty()) perform {
            val known = state.value.media
            val missing = withContext(io) { known.filterValues { !it.isFile }.keys }
            if (missing.isNotEmpty()) {
                reduce { copy(media = media - missing) }
                showThumbnails(missing.filter { it in thumbnailIds })
                val rows = sync.timeline().messagesPaged(member.key, 30).first()
                prefetchMedia(rows.map { codec.decodeFromString<Message>(it.payload) })
            }
        }
        if (!active) {
            imageText.clear()
            voiceText.clear()
            sync.flushReading(member.key)
        }
    }

    /** 直接扩大到包含目标的窗口，避免逐页加载时错误曝光最新消息。 */
    private suspend fun expandTo(seq: Long) {
        val size = sync.timeline().windowSize(member.key, seq)
        pageLimit.update { maxOf(it, size + 12) }
    }

    /** 关闭即丢弃搜索词和摘要，时间线与输入草稿始终独立。 */
    private fun closeSearch(): Unit {
        searchJob?.cancel()
        searchJob = null
        reduce { copy(searching = false, search = SearchView(), query = "", displayedQuery = "") }
    }

    /** 重新上锁和授权都从第一页重查，不能让旧命中或游标透露隐藏来源。 */
    internal fun updateSearchAccess(next: SearchAccess): Unit {
        if (access == next) return
        access = next
        if (state.value.searching) search(SearchView(state.value.search.filters))
    }

    /** Room 的计数流在原行更新时也会失效。新条件、撤回和换号均取消上一代读取。 */
    private fun search(request: SearchView): Unit {
        val session = searchSession ?: return
        locateJob?.cancel()
        searchJob?.cancel()
        val filters = request.filters
        val pending = SearchView(filters, cursors = request.cursors, loading = true, access = access)
        reduce { copy(searching = true, search = pending, query = filters.keyword, displayedQuery = "",
            targetSeq = 0L, jumpToMsgKey = null) }
        val query = try {
            filters.compile(ZoneId.systemDefault(), pending.access)
        } catch (e: IllegalArgumentException) {
            reduce { copy(search = pending.copy(loading = false, error = e.message.orEmpty())) }
            return
        }
        searchJob = perform {
            delay(180)
            try {
                val dao = sync.timeline()
                val cursor = pending.cursors.lastOrNull() ?: Long.MAX_VALUE
                dao.messageCount(member.key).collectLatest {
                    val result = withContext(io) {
                        query.page(member, cursor) { through, limit -> dao.searchBatch(member.key, through, limit) }
                    }
                    if (session != currentSession()) return@collectLatest
                    ensureActive()
                    reduce { copy(search = pending.copy(page = result, loading = false), displayedQuery = filters.keyword) }
                }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                ensureActive()
                reduce { copy(search = pending.copy(loading = false, error = "暂时无法搜索，请重试")) }
            }
        }
    }

    /** 搜索结果重新按 ID 核验，避免在点击与跳转之间撤回后错误定位到其他消息。 */
    private fun locate(seq: Long, id: String? = null, fromSearch: Boolean = false) {
        locateJob?.cancel()
        val session = searchSession
        reduce { copy(targetSeq = seq, jumpToMsgKey = null) }
        if (!fromSearch) closeSearch()
        locateJob = perform {
            try {
                val target = if (id == null) seq else sync.timeline().sequenceOf(member.key, id) ?: 0L
                if (target <= 0 || (fromSearch && target != seq)) {
                    emit("原消息已不可用")
                    return@perform
                }
                expandTo(target)
                val page = withTimeoutOrNull(5_000L) {
                    state.first { s ->
                        s.pageReady && (s.items.any { it.covers(target) } || !s.hasMore)
                    }
                } ?: return@perform emit("暂时无法定位，请稍后重试")
                if (fromSearch) {
                    val payload = sync.timeline().storedPayload(member.key, target)
                    val live = withContext(io) { payload?.let { codec.decodeFromString<Message>(it) } }
                    if (session == null || session != currentSession()) return@perform
                    val original = state.value.items.firstOrNull { it.covers(target) }
                    if (live == null || live.id != id || live.recalledAt != null || original == null ||
                        (original is BubbleItem && (original.recalled || original.messageId != id))) {
                        return@perform emit("原消息已不可用")
                    }
                    ensureActive()
                    closeSearch()
                    reduce { copy(jumpToMsgKey = original.stableKey) }
                    return@perform
                }
                val row = page.items.firstOrNull { it.covers(target) }
                    ?: page.items.firstOrNull { it.covers(page.firstUnread) }
                    ?: page.items.firstOrNull()
                reduce { copy(jumpToMsgKey = row?.stableKey) }
            } finally {
                if (isActive) {
                    locateJob = null
                    reduce { copy(targetSeq = 0L) }
                    // 只有未完成的搜索定位仍保留弹层。失败时按原条件和页码重新核对，取消后不回写。
                    if (fromSearch && state.value.searching && session == searchSession) {
                        search(state.value.search)
                    }
                }
            }
        }
    }

    /** 不把本地收到回执的时刻当作首次已读时间。只缓存按 ID 核验过的服务端值。 */
    private fun showReceipt(item: BubbleItem?) {
        receiptJob?.cancel()
        val detail = item?.takeIf { it.mine && !it.recalled && it.seq > 0 &&
            it.status in setOf(MsgStatus.Sent, MsgStatus.Read) }
            ?.let { ReceiptDetail(it.createdAt, it.status == MsgStatus.Read) }
        reduce { copy(receipt = detail) }
        if (item == null || detail == null) return
        receiptJob = perform {
            val cache = sync.archive()
            val key = "receipt." + item.messageId
            val known = cache.read(member.key, key)?.toLongOrNull()
            val confirmed = known ?: try {
                api.history(item.seq - 1).firstOrNull { row ->
                    row.seq == item.seq && row.id == item.messageId && row.coupleId == member.pair.id &&
                        row.senderId == member.uid && row.recalledAt == null
                }?.readAt
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) { null }
            ensureActive()
            if (confirmed != null && confirmed > 0 && sync.member.value.key == member.key) {
                sync.verifiedPartnerRead(member.key, item.seq)
                reduce { copy(receipt = detail.copy(read = true, time = confirmed)) }
                if (known == null) sync.saveReadingSnapshot(Snapshot(member.key, key, confirmed.toString()))
            }
        }
    }

    /** 保留卡片之外的原草稿，拒绝待发期间混用附件或普通发送。 */
    override fun accept(intent: Intent): Unit {
        val s = state.value
        if ((handingOff || takingDraft || !draftReady) && (intent is Intent.Type || intent is Intent.Send || intent == Intent.ClearDraft ||
                intent is Intent.RemoveInlineImage || intent is Intent.InsertImages || intent is Intent.RetryInlineImage ||
                intent is Intent.Quote || intent is Intent.AttachCycle)) return
        if (s.cycleSending && (intent is Intent.Type || intent == Intent.ClearDraft)) return
        // 必须在进入普通消息队列之前分流，禁止离线自动补发机器人指令。
        val submittedText = _draft.value
        if (intent is Intent.Send && intent.sticker.isEmpty() && bots.intercept(submittedText)) return
        if (s.pendingCycle != null && intent.conflictsWithCycle()) {
            emit("请先移除或发送日历卡片")
            return
        }
        when (intent) {
            is Intent.Translate -> translation.accept(intent.action, scheduleSession ?: return)
            is Intent.Voice -> {
                translation.clear()
                voiceText.accept(intent.action, scheduleSession ?: return)
            }
            is Intent.Image -> imageText.accept(intent.action, scheduleSession ?: return)
            is Intent.Create -> creation.accept(intent.action, scheduleSession ?: return)
            is Intent.Markers -> markers.accept(intent.action, scheduleSession ?: return)
            is Intent.Stars -> stars.accept(intent.action, scheduleSession ?: return)
            is Intent.SchedulePreview -> {
                schedulePreviewJob?.cancel()
                reduce { copy(schedulePreview = null) }
                val row = intent.row ?: return
                val sid = scheduleSession ?: return
                schedulePreviewJob = perform {
                    sync.scheduled.preview(member.key, sid, row) { file ->
                        if (sid == scheduleSession) reduce { copy(schedulePreview = row.id to file) }
                    }
                }
            }
            is Intent.Schedule -> {
                if (s.scheduleBusy) return
                val sid = scheduleSession ?: return
                reduce { copy(scheduleBusy = true) }
                perform {
                    try {
                        val view = sync.scheduled.update(member.key, sid, intent.action)
                        if (sid == scheduleSession) reduce {
                            val done = intent.action is ScheduleAction.Create ||
                                (intent.action is ScheduleAction.Move && view.warning.isBlank())
                            copy(schedules = view, scheduleSaved = scheduleSaved + if (done) 1 else 0)
                        }
                    } catch (cancel: CancellationException) {
                        throw cancel
                    } catch (failure: Exception) {
                        if (sid == scheduleSession) {
                            val reason = if (intent.action is ScheduleAction.Move || intent.action is ScheduleAction.Cancel)
                                "投递状态未知，操作未确认。请联网刷新核对原计划" else "操作未确认，请刷新计划后重试"
                            reduce { copy(schedules = schedules.copy(warning = reason)) }
                            emit(reason)
                        }
                    } finally {
                        if (sid == scheduleSession) reduce { copy(scheduleBusy = false) }
                    }
                }
            }
            is Intent.Bot -> bots.event(intent.event)
            is Intent.AttachCycle -> {
                if (s.preparingImages) emit("图片正在处理，请稍后重新选择卡片")
                else cycles.attach(intent.pending)
            }
            is Intent.SendCycle -> cycles.submit(intent.token, _draft.value)
            Intent.ClearCycle -> cycles.clear()
            is Intent.VisibleCycles -> cycles.visible(intent.ids)
            is Intent.CycleActive -> cycles.active(intent.active)
            is Intent.Type -> {
                val (nextText, nextBlocks) = reconcileDraftBlocks(_draft.value, intent.text, s.draftImages)
                _draft.value = nextText
                bots.inputChanged(nextText)
                if (nextBlocks != s.draftImages) {
                    discardImages(s.draftImages - nextBlocks.toSet())
                    reduce { copy(draftImages = nextBlocks) }
                }
                scheduleDraftPersist(nextText, nextBlocks)
                notifyTyping(nextText)
            }
            is Intent.Quote -> reduce {
                copy(
                    quote = intent.row,
                    quoteQuestion = if (intent.row != null) null else quoteQuestion,
                    quotePost = if (intent.row != null) null else quotePost,
                    quoteTx = if (intent.row != null) null else quoteTx,
                )
            }
            is Intent.QuoteQuestion -> reduce {
                if (intent.question != null) copy(
                    quote = null,
                    quoteQuestion = intent.question,
                    quotePost = null,
                    quoteTx = null,
                    focusComposerTick = focusComposerTick + 1,
                ) else copy(quoteQuestion = null)
            }
            is Intent.QuotePost -> {
                val post = intent.post
                reduce {
                    if (post != null) copy(
                        quote = null,
                        quoteQuestion = null,
                        quotePost = post,
                        quoteTx = null,
                        focusComposerTick = focusComposerTick + 1,
                    ) else copy(quotePost = null)
                }
                prefetchQuoteMedia(post?.mediaId)
            }
            is Intent.QuoteTransaction -> {
                val tx = intent.transaction
                reduce {
                    if (tx != null) copy(
                        quote = null,
                        quoteQuestion = null,
                        quotePost = null,
                        quoteTx = tx,
                        focusComposerTick = focusComposerTick + 1,
                    ) else copy(quoteTx = null)
                }
                prefetchQuoteMedia(tx?.receiptMediaId)
            }
            Intent.Nudge -> perform { api.nudge(); emit("想念已送出") }
            is Intent.Link -> reduce { copy(url = intent.text) }
            Intent.Noise -> reduce { copy(noise = !noise) }
            Intent.Tools -> reduce { copy(tools = !tools) }
            Intent.Pierce -> reduce { copy(urgent = !urgent) }
            Intent.LoadMore -> if (s.hasMore) pageLimit.value += 60
            Intent.ScrollToBottom -> if (s.firstUnread > 0) locate(s.firstUnread)
                else reduce { copy(scrollToBottomTick = scrollToBottomTick + 1) }
            is Intent.ViewportBottom -> reduce { copy(isAtBottom = intent.atBottom) }
            is Intent.JumpToQuote -> locate(-1L, intent.messageId)
            is Intent.Locate -> locate(intent.seq)
            is Intent.Scrolling -> sync.scrolling(member.key, intent.active)
            is Intent.Receipt -> showReceipt(intent.item)
            is Intent.Viewed -> if (member.writable && intent.seq > 0) sync.viewed(member.key, intent.seq)
            Intent.ToggleDefaultSpeaker -> reduce { copy(defaultSpeaker = !defaultSpeaker) }
            Intent.ToggleAudioOnlyAnswer -> reduce { copy(audioOnlyAnswer = !audioOnlyAnswer) }
            Intent.ClearHighlight -> reduce { copy(jumpToMsgKey = null) }
            Intent.ClearPendingScroll -> reduce { copy(pendingScrollToKey = null) }
            is Intent.ReloadDraft -> {
                if (s.draftUnavailable && !draftLoad.isActive && !draftReady) {
                    draftLoad = restorePersistedDraft(intent.discard)
                }
            }
            Intent.ClearDraft -> {
                bots.inputChanged("")
                draftCopy?.cancel()
                discardImages(s.draftImages)
                _draft.value = ""
                nextInlineImgNo = 1
                reduce { copy(draftImages = emptyList()) }
                scheduleDraftPersist("", emptyList())
                notifyTyping("")
            }
            is Intent.Send -> perform {
                val isSticker = intent.sticker.isNotEmpty()
                if (!isSticker) {
                    if (s.preparingImages || s.draftImages.any { it.uploading }) {
                        emit("图片正在处理，请稍候…")
                        return@perform
                    }
                    if (s.draftImages.any { it.failed }) {
                        emit("有图片未准备好，请重试或移除")
                        return@perform
                    }
                }
                // 只交接通过指令分流的同一份草稿，防止异步任务读取后续输入。
                if (!isSticker && _draft.value != submittedText) return@perform
                val text = if (isSticker) intent.sticker else expandDraftBlocks(submittedText, s.draftImages)
                val kind = when {
                    isSticker -> "sticker"
                    s.quote != null || s.quoteQuestion != null || s.quotePost != null || s.quoteTx != null -> "quote"
                    else -> "markdown"
                }
                val key = messageKey()
                val messageQuote = if (isSticker) null else s.quote
                val question = if (isSticker) null else s.quoteQuestion.takeIf {
                    messageQuote == null && s.quotePost == null && s.quoteTx == null
                }
                val post = if (isSticker) null else s.quotePost.takeIf {
                    messageQuote == null && s.quoteQuestion == null && s.quoteTx == null
                }
                val tx = if (isSticker) null else s.quoteTx.takeIf {
                    messageQuote == null && s.quoteQuestion == null && s.quotePost == null
                }
                val value = Outgoing(
                    key, kind, text,
                    quoteMsgId = messageQuote?.messageId.orEmpty(),
                    quoteQuestionId = question?.id.orEmpty(),
                    quoteQuestionTitle = question?.title.orEmpty(),
                    quoteQuestionAnswersJson = question?.answers?.let(::encodeQuotedAnswers).orEmpty(),
                    quotePostId = post?.id.orEmpty(),
                    quotePostAuthorId = post?.authorId.orEmpty(),
                    quotePostTitle = post?.title.orEmpty(),
                    quotePostExcerpt = post?.excerpt.orEmpty(),
                    quotePostMediaId = post?.mediaId.orEmpty(),
                    quoteTxId = tx?.id.orEmpty(),
                    quoteTxType = tx?.txType.orEmpty(),
                    quoteTxCategory = tx?.category.orEmpty(),
                    quoteTxAmountCents = tx?.amountCents ?: 0L,
                    quoteTxCurrency = tx?.currency.orEmpty(),
                    quoteTxAccountName = tx?.accountName.orEmpty(),
                    quoteTxToAccountName = tx?.toAccountName.orEmpty(),
                    quoteTxOperatorId = tx?.operatorId.orEmpty(),
                    quoteTxNote = tx?.note.orEmpty(),
                    quoteTxOccurredAt = tx?.occurredAt ?: 0L,
                    quoteTxReceiptMediaId = tx?.receiptMediaId.orEmpty(),
                )
                require(value.contentMd.isNotBlank() && codec.encodeToString(value).toByteArray().size <= 65536)
                val task = if (isSticker) null else inlineTransfer(member.key, value, s.draftImages, System.currentTimeMillis())
                // 队列接收失败时保留草稿，原有文字和贴纸仍使用普通发件箱。
                handingOff = true
                try {
                    // 只等待本机持久交接。网络补发前允许继续输入，交接失败保留加密草稿。
                    withContext(NonCancellable) {
                        if (!isSticker) {
                            draftSaveJob?.cancelAndJoin()
                            // 用户可能在输入后立即发送并离页。队列拒收时要能取回最后一次修改。
                            persistDraft(submittedText, s.draftImages)
                        }
                        if (task == null) sync.stageOutgoing(member.key, value)
                        else enqueueEditor(task.copy(urgent = s.urgent && s.partnerFocus != null))
                        if (!isSticker) safely { persistDraft("", emptyList()) }
                    }
                } finally {
                    handingOff = false
                }
                if (!isSticker) {
                    discardImages(s.draftImages)
                    _draft.value = ""
                    bots.inputChanged("")
                    nextInlineImgNo = 1
                    notifyTyping("")
                }
                reduce {
                    copy(
                        quote = null,
                        quoteQuestion = null,
                        quotePost = null,
                        quoteTx = null,
                        urgent = false,
                        pendingScrollToKey = key,
                        scrollToBottomTick = scrollToBottomTick + 1,
                        draftImages = if (isSticker) draftImages else emptyList(),
                    )
                }
                if (task == null) {
                    safely { sync.flush() }
                    if (s.urgent && s.partnerFocus != null) api.signal("chat.urgent", value)
                }
            }
            is Intent.Retry -> perform { sync.retry(intent.clientMsgId) }
            is Intent.ReactMessage -> perform {
                val mid = intent.messageId
                val emoji = intent.emoji
                if (mid.isBlank() || emoji.isBlank() || !member.writable) return@perform
                val res = api.toggleMessageReaction(mid, emoji)
                reduce {
                    val list = reactions[mid].orEmpty()
                    val next = if (res.deleted) {
                        list.filterNot { it.userId == member.uid && it.emoji == emoji }
                    } else if (list.any { it.userId == member.uid && it.emoji == emoji }) {
                        list
                    } else {
                        list + res
                    }
                    copy(reactions = reactions + (mid to next))
                }
            }
            is Intent.Recall -> perform {
                api.recall(intent.messageId)
                cycles.forget(intent.messageId)
                sync.recalled(member, intent.messageId, now())
            }
            is Intent.Attach -> perform {
                try {
                    if (state.value.pendingCycle != null) {
                        emit("请先移除或发送日历卡片")
                        return@perform
                    }
                    if (intent.voice) attachVoice(intent.uri)
                    else {
                        val pick = withContext(io) { inspectMedia(context, intent.uri, intent.forcedKind) }
                        accept(Intent.SendAttachments(listOf(pick)))
                    }
                } finally {
                    if (intent.voice && intent.uri.scheme == "file") {
                        val file = File(requireNotNull(intent.uri.path))
                        if (file.parentFile == context.cacheDir && file.name.startsWith("voice-")) file.delete()
                    }
                }
            }
            is Intent.InsertImageMd -> perform {
                val pick = withContext(io) { inspectMedia(context, intent.uri, "image") }
                accept(Intent.InsertImages(listOf(pick)))
            }
            is Intent.InsertImages -> insertImages(intent.picks)
            is Intent.SendAttachments -> perform { sendAttachments(intent.picks) }
            is Intent.SendGif -> sendGif(intent)
            is Intent.CancelUpload -> if (sync.member.value.key == member.key) transfers.cancel(intent.id)
            is Intent.RetryUpload -> if (sync.member.value.key == member.key) transfers.retry(intent.id)
            is Intent.OpenAttachment -> openAttachment(intent)
            is Intent.VisibleThumbnails -> showThumbnails(intent.ids)
            is Intent.PreviewPresented -> transfers.previewPresented(intent.id)
            Intent.MediaConsumed -> {
                opened.removeFirstOrNull()
                while (opened.isNotEmpty() && !state.value.items.containsAttachment(opened.first().first)) {
                    opened.removeFirst()
                }
                reduce { copy(openedMedia = opened.firstOrNull()?.second) }
            }
            is Intent.RemoveInlineImage -> {
                val next = _draft.value.replace(intent.token, "").replace(Regex(" {2,}"), " ")
                val nextBlocks = s.draftImages.filterNot { it.token == intent.token }
                discardImages(s.draftImages - nextBlocks.toSet())
                _draft.value = next
                reduce { copy(draftImages = nextBlocks) }
                scheduleDraftPersist(next, nextBlocks)
            }
            is Intent.RetryInlineImage -> {
                // 旧版本中断上传的临时图片也只迁移至私有草稿，确认发送前不上传。
                val target = s.draftImages.firstOrNull { it.token == intent.token && it.failed } ?: return
                if (s.preparingImages) return
                reduce { copy(preparingImages = true) }
                draftCopy = perform {
                    try {
                        val file = File(draftDirectory, "${messageKey()}.bin")
                        withContext(io) {
                            draftDirectory.mkdirs()
                            stageSource(context, Uri.fromFile(target.localFile), file)
                        }
                        val pick = MediaPick(Uri.fromFile(file).toString(), "照片", "image/jpeg", "image", token = target.token)
                        val migrated = target.copy(localFile = file, failed = false, pick = pick)
                        if (target !in state.value.draftImages) return@perform discardImages(listOf(migrated))
                        val images = state.value.draftImages.map { if (it == target) migrated else it }
                        draftSaveJob?.cancelAndJoin()
                        persistDraft(_draft.value, images)
                        reduce { copy(draftImages = images) }
                    } finally {
                        reduce { copy(preparingImages = false) }
                    }
                }
            }
            is Intent.Open -> perform {
                require(intent.id.matches(Regex("[a-f0-9-]{36}")))
                val file = loadManualMedia(
                    visible = { state.value.items.containsAttachment(intent.id) },
                    fetch = { readCachedMedia(intent.id) },
                    canPublish = { canPublish(intent.id, it) },
                ) ?: return@perform
                reduce { copy(media = media + (intent.id to file)) }
            }
            is Intent.Dial -> {
                calls.dial(intent.video, s.partnerFocus != null, s.urgent)
                reduce { copy(urgent = false) }
            }
            is Intent.Duo -> duoFocus.accept(intent.action, scheduleSession ?: return)
            is Intent.StartFocus -> duoFocus.accept(FocusAction.Act(DuoAction.Start,
                s.duo.view.state?.key.orEmpty(), intent.title.ifBlank { "专注中" }, intent.minutes), scheduleSession ?: return)
            is Intent.Search -> if (intent.open) {
                search(SearchView(s.search.filters.copy(keyword = intent.query)))
            } else if (s.searching) {
                locateJob?.cancel()
                reduce { copy(targetSeq = 0L, jumpToMsgKey = null) }
                closeSearch()
            }
            is Intent.FilterSearch -> if (s.searching) search(SearchView(intent.filters))
            is Intent.SearchPageChange -> if (s.searching) {
                val cursors = s.search.cursors
                val changed = if (intent.older) cursors + (s.search.page.next ?: return) else cursors.dropLast(1)
                search(s.search.copy(cursors = changed))
            }
            is Intent.SearchResult -> if (s.searching) {
                val hit = s.search.page.hits.firstOrNull { it.id == intent.id } ?: return
                locate(hit.seq, hit.id, fromSearch = true)
            }
            Intent.Focus -> if (s.mine) {
                duoFocus.accept(FocusAction.Act(DuoAction.Stop, s.duo.view.state?.mine.orEmpty()), scheduleSession ?: return)
            } else accept(Intent.StartFocus("专注 25 分钟", 25))
            Intent.Join -> perform {
                require(s.url.startsWith("https://"))
                api.cowatch(EntryInput(title = "一起看", url = s.url))
                accept(Intent.Control(Watch(s.url)))
            }
            is Intent.Control -> perform {
                reduce { copy(watch = intent.watch) }
                api.signal("watch.sync", intent.watch)
            }
        }
    }
}
