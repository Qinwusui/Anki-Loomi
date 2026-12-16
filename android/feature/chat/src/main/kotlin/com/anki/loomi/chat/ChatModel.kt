package com.anki.loomi.chat

import android.app.Application
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Matrix
import android.media.ExifInterface
import android.net.Uri
import com.anki.loomi.designsystem.isAnimatedImageFile
import androidx.compose.runtime.Immutable
import com.anki.loomi.model.*
import com.anki.loomi.network.Api
import com.anki.loomi.sync.*
import com.anki.loomi.webrtc.Calls
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.decodeFromJsonElement
import java.io.File
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter

data class Pending(val value: Outgoing, val failed: Boolean, val queuedAtSec: Long = now())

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
) : ChatListItem {
    override val contentType: String
        get() = when {
            recalled -> "recalled"
            isCycleCard -> "cycle"
            stickerOnly -> "sticker"
            msgType == "image" -> "image"
            msgType == "voice" -> "voice"
            msgType == "video" -> "video"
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
    val uploading: Boolean = true,
    val failed: Boolean = false,
)

@Immutable
data class State(
    val items: List<ChatListItem> = emptyList(),
    val quote: BubbleItem? = null,
    val quoteQuestion: QuotedQuestion? = null,
    val quotePost: QuotedPost? = null,
    val quoteTx: QuotedTransaction? = null,
    val focusComposerTick: Int = 0,
    val myPresence: Presence? = null,
    val partnerPresence: Presence? = null,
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
    val query: String = "",
    val hasMore: Boolean = false,
    val unreadCount: Int = 0,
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
)

sealed interface Intent {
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
    data class Send(val sticker: String = "") : Intent
    data class Quote(val row: BubbleItem?) : Intent
    data class QuoteQuestion(val question: QuotedQuestion?) : Intent
    data class QuotePost(val post: QuotedPost?) : Intent
    data class QuoteTransaction(val transaction: QuotedTransaction?) : Intent
    data object Nudge : Intent
    data class Retry(val clientMsgId: String) : Intent
    data class Recall(val messageId: String) : Intent
    data class Attach(val uri: Uri, val voice: Boolean = false, val forcedKind: String? = null) : Intent
    data class InsertImageMd(val uri: Uri) : Intent
    data class RemoveInlineImage(val token: String) : Intent
    data class RetryInlineImage(val token: String) : Intent
    data class Open(val id: String) : Intent
    data class Dial(val video: Boolean) : Intent
    data class Link(val text: String) : Intent
    data class Control(val watch: Watch) : Intent
    data class StartFocus(val title: String, val minutes: Int) : Intent
    data class Search(val open: Boolean, val query: String = "") : Intent
    data class ViewportBottom(val atBottom: Boolean) : Intent
    data class JumpToQuote(val messageId: String) : Intent
    data object ToggleDefaultSpeaker : Intent
    data object ToggleAudioOnlyAnswer : Intent
    data class ReactMessage(val messageId: String, val emoji: String) : Intent
    data object ClearHighlight : Intent
    data object ClearPendingScroll : Intent
    data object ClearDraft : Intent
    data object ScrollToBottom : Intent
    data object LoadMore : Intent
    data object Focus : Intent
    data object Noise : Intent
    data object Tools : Intent
    data object Pierce : Intent
    data object Join : Intent
    data object MarkRead : Intent
}

private val timeFmt = DateTimeFormatter.ofPattern("HH:mm")
private val mdDateFmt = DateTimeFormatter.ofPattern("M月d日")
private val fullDateFmt = DateTimeFormatter.ofPattern("yyyy年M月d日")

const val NUDGE_SENTINEL: String = "[[loomi:nudge]]"

private val QUOTE_MD_IMG_REGEX = Regex("!\\[[^\\]]*]\\(loomi://media/([a-zA-Z0-9_-]+)\\)")
private val QUOTE_RAW_URI_REGEX = Regex("loomi://media/[a-zA-Z0-9_-]+")

/** 净化引用预览文本（绝不暴露 loomi:// 链接），并提取首张缩略图 mediaId。 */
internal fun summarizeQuote(msg: Message?): Pair<String, String?> {
    if (msg == null || msg.recalledAt != null) return "引用消息" to null
    if (msg.cycleCard == 1) return CYCLE_PLACEHOLDER to null
    val firstInlineId = QUOTE_MD_IMG_REGEX.find(msg.contentMd)?.groupValues?.getOrNull(1)
    val thumbId = msg.mediaId?.takeIf { msg.msgType == "image" || msg.msgType == "sticker" } ?: firstInlineId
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
    val thumbId = item.mediaId?.takeIf { item.msgType == "image" || item.msgType == "sticker" } ?: firstInlineId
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
private data class PersistedImg(val token: String, val path: String, val mediaId: String? = null)

@Serializable
private data class PersistedDraft(val text: String = "", val images: List<PersistedImg> = emptyList())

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
    today: LocalDate = LocalDate.now(zone),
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
            if (prev is NudgeBannerItem && prev.mine == mine && prev.dateLabel == dLabel) {
                rawNodes[rawNodes.lastIndex] = prev.copy(
                    count = prev.count + 1,
                    timestamps = prev.timestamps + tText,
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
                        createdAt = m.createdAt,
                    )
                )
            }
            return@forEach
        }
        if (query.isNotBlank() && (m.recalledAt != null || !m.contentMd.contains(query, ignoreCase = true))) return@forEach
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
                msgType = m.msgType,
                contentMd = m.cycleCaption(),
                isCycleCard = m.cycleCard == 1 && m.recalledAt == null,
                mediaId = m.mediaId,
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
            older.mine == curr.mine &&
            older.dateLabel == curr.dateLabel &&
            kotlin.math.abs(curr.createdAt - older.createdAt) <= 180L
        ) curr.copy(compactWithPrev = true) else curr
        result.add(item)
        val currDate = dateOf(curr)
        if (older == null || dateOf(older) != currDate) {
            result.add(DateDividerItem(stableKey = "date_$currDate", label = currDate))
        }
    }
    return result
}

/** Chat 的单向状态入口。输入框草稿与消息流解耦，避免打字时触发全列表重组。 */
@OptIn(ExperimentalCoroutinesApi::class)
class ChatViewModel(
    private val api: Api,
    private val sync: Sync,
    private val calls: Calls,
    private val context: Application,
    private val io: CoroutineDispatcher,
) : ScreenModel<State, Intent>(State()) {
    private val member = sync.member.value
    private val cache = File(context.cacheDir, "session-media/" + member.uid + "/" + member.pair.id)
    private val prefetching = java.util.Collections.synchronizedSet(mutableSetOf<String>())
    private val mdMediaRegex = Regex("loomi://media/([a-zA-Z0-9_-]+)")
    private val decodedCache = HashMap<Long, Pair<String, Message>>()
    private val pageLimit = MutableStateFlow(60)
    private val searchQuery = MutableStateFlow("")
    private var maxKnownSeq: Long = -1L
    private var nextInlineImgNo: Int = 1
    /** 从选取图片到生成草稿块之间，卡片不能抢占先前的图片操作。 */
    private var preparingImages: Int = 0
    private var lastTypingSentAtMs: Long = 0L
    private var typingActiveSent: Boolean = false
    private var typingIdleJob: Job? = null
    private var partnerTypingClearJob: Job? = null
    private var draftSaveJob: Job? = null
    private val draftPrefs by lazy { context.getSharedPreferences("loomi_chat_drafts", Context.MODE_PRIVATE) }

    private val _draft = MutableStateFlow("")
    val draft: StateFlow<String> = _draft.asStateFlow()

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
        restorePersistedDraft()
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
                        val file = api.cachedMedia(m.partnerAvatar, File(context.cacheDir, "avatars"))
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
                    if (ev.type == "location.focus" || ev.type == "cycle.changed") return@collect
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
            val timeline = sync.timeline()
            val messagesFlow = pageLimit.flatMapLatest { limit -> timeline.messagesPaged(member.key, limit) }
            val pendingFlow = timeline.pending(member.key)
            val countFlow = timeline.messageCount(member.key)

            combine(messagesFlow, pendingFlow, countFlow, searchQuery) { rows, outbox, totalCount, q ->
                withContext(io) {
                    val zone = ZoneId.systemDefault()
                    val today = LocalDate.now(zone)
                    val decoded = rows.map { row ->
                        val cached = decodedCache[row.seq]
                        if (cached != null && cached.first == row.payload) cached.second
                        else codec.decodeFromString<Message>(row.payload).also { decodedCache[row.seq] = row.payload to it }
                    }
                    val pend = outbox.map { Pending(codec.decodeFromString(it.payload), it.failed, it.queued / 1000L) }
                    val items = buildChatItems(decoded, pend, member.uid, q, zone, today)
                    Triple(decoded, items, totalCount > decoded.size)
                }
            }.collect { (decoded, items, hasMore) ->
                cycles.reconcile(items)
                val newestSeq = decoded.firstOrNull()?.seq ?: 0L
                val prevMax = maxKnownSeq
                if (prevMax < 0L) {
                    maxKnownSeq = newestSeq
                } else if (newestSeq > prevMax) {
                    val newPartnerMsgs = decoded.count { it.seq > prevMax && it.senderId != member.uid }
                    maxKnownSeq = newestSeq
                    if (newPartnerMsgs > 0 && !state.value.isAtBottom) {
                        reduce { copy(unreadCount = unreadCount + newPartnerMsgs) }
                    } else if (newPartnerMsgs > 0 && state.value.isAtBottom) {
                        accept(Intent.MarkRead)
                    }
                }
                reduce { copy(items = items, hasMore = hasMore) }
                prefetchMedia(decoded)
            }
        }

        perform {
            sync.focus.collect { rows ->
                val partner = rows.firstOrNull { it.userId != member.uid }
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

    private fun prefetchMedia(list: List<Message>) {
        val byId = list.associateBy { it.id }
        val ids = buildSet {
            list.take(30).forEach { msg ->
                if (msg.recalledAt == null) {
                    val mid = msg.mediaId
                    if (!mid.isNullOrBlank() && msg.msgType in listOf("image", "sticker", "voice")) add(mid)
                    mdMediaRegex.findAll(msg.contentMd).forEach { add(it.groupValues[1]) }
                    msg.quoteMsgId?.let { qid ->
                        summarizeQuote(byId[qid]).second?.let(::add)
                    }
                    msg.quotePostMediaId?.takeIf { it.isNotBlank() }?.let(::add)
                    msg.quoteTxReceiptMediaId?.takeIf { it.isNotBlank() }?.let(::add)
                }
            }
        }
        ids.forEach { id ->
            if (state.value.media.containsKey(id) || !prefetching.add(id)) return@forEach
            perform {
                try {
                    val file = api.cachedMedia(id, cache)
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
                val file = api.cachedMedia(id, cache)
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
            target
        } catch (e: Exception) { target.delete(); throw e }
    }

    private suspend fun prepareChatImage(uri: Uri): File = withContext(io) {
        val raw = copyUriToTemp(uri)
        val mime = context.contentResolver.getType(uri).orEmpty().lowercase()
        if (mime == "image/gif" || isAnimatedImageFile(raw) || (raw.length() in 1..409_600L && mime != "image/heic" && mime != "image/heif")) {
            return@withContext raw
        }
        try {
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeFile(raw.absolutePath, bounds)
            val w = bounds.outWidth
            val h = bounds.outHeight
            if (w <= 0 || h <= 0) return@withContext raw
            var sample = 1
            while (w / sample > 2048 || h / sample > 2048) sample *= 2
            val decoded = BitmapFactory.decodeFile(raw.absolutePath, BitmapFactory.Options().apply { inSampleSize = sample })
                ?: return@withContext raw
            val orientation = runCatching {
                ExifInterface(raw.absolutePath).getAttributeInt(ExifInterface.TAG_ORIENTATION, ExifInterface.ORIENTATION_NORMAL)
            }.getOrDefault(ExifInterface.ORIENTATION_NORMAL)
            val matrix = Matrix().apply {
                when (orientation) {
                    ExifInterface.ORIENTATION_ROTATE_90 -> postRotate(90f)
                    ExifInterface.ORIENTATION_ROTATE_180 -> postRotate(180f)
                    ExifInterface.ORIENTATION_ROTATE_270 -> postRotate(270f)
                }
                val maxDim = maxOf(decoded.width, decoded.height)
                if (maxDim > 2048) {
                    val scale = 2048f / maxDim.toFloat()
                    postScale(scale, scale)
                }
            }
            val bmp = if (matrix.isIdentity) decoded else {
                Bitmap.createBitmap(decoded, 0, 0, decoded.width, decoded.height, matrix, true).also {
                    if (it !== decoded) decoded.recycle()
                }
            }
            val out = File.createTempFile("chat_opt", ".jpg", context.cacheDir)
            out.outputStream().use { bmp.compress(Bitmap.CompressFormat.JPEG, 86, it) }
            bmp.recycle()
            raw.delete()
            out
        } catch (_: Throwable) {
            raw
        }
    }

    private suspend fun attach(uri: Uri, voice: Boolean, forcedKind: String? = null) {
        val isImage = forcedKind == "image" || (!voice && forcedKind == null && context.contentResolver.getType(uri).orEmpty().lowercase().startsWith("image/"))
        val file = if (isImage) prepareChatImage(uri) else copyUriToTemp(uri)
        try {
            val media = api.upload(file)
            val kind = when {
                forcedKind != null -> forcedKind
                voice -> "voice"
                media.mimeType.startsWith("image") -> "image"
                media.mimeType.startsWith("video") -> "video"
                else -> "voice"
            }
            val cached = withContext(io) {
                cache.mkdirs()
                File(cache, "${media.id}.bin").also { dst -> file.copyTo(dst, overwrite = true) }
            }
            val key = messageKey()
            reduce {
                copy(
                    media = this.media + (media.id to cached),
                    unreadCount = 0,
                    pendingScrollToKey = key,
                    scrollToBottomTick = scrollToBottomTick + 1,
                )
            }
            sync.enqueue(Outgoing(key, kind, mediaId = media.id))
        } finally { file.delete() }
    }

    private fun uploadInlineImage(item: DraftInlineImage) {
        perform {
            try {
                val media = api.upload(item.localFile)
                val cached = withContext(io) {
                    cache.mkdirs()
                    File(cache, "${media.id}.bin").also { dst -> item.localFile.copyTo(dst, overwrite = true) }
                }
                val updated = state.value.draftImages.map {
                    if (it.token == item.token) it.copy(mediaId = media.id, uploading = false, failed = false)
                    else it
                }
                reduce {
                    copy(
                        media = this.media + (media.id to cached),
                        draftImages = updated,
                    )
                }
                scheduleDraftPersist(_draft.value, updated)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                reduce {
                    copy(draftImages = draftImages.map {
                        if (it.token == item.token) it.copy(uploading = false, failed = true) else it
                    })
                }
                emit("图片上传失败，可点击缩略图重试")
            }
        }
    }

    private fun restorePersistedDraft() {
        val raw = draftPrefs.getString(member.key, null) ?: return
        val saved = runCatching { codec.decodeFromString<PersistedDraft>(raw) }.getOrNull() ?: return
        val restoredImgs = saved.images.mapNotNull { img ->
            val file = File(img.path)
            if (file.exists() && file.length() > 0L) {
                DraftInlineImage(token = img.token, localFile = file, mediaId = img.mediaId, uploading = false, failed = img.mediaId == null)
            } else null
        }
        val maxIdx = restoredImgs.mapNotNull { Regex("\\[图片(\\d+)]").matchEntire(it.token)?.groupValues?.getOrNull(1)?.toIntOrNull() }.maxOrNull() ?: 0
        nextInlineImgNo = maxOf(nextInlineImgNo, maxIdx + 1)
        _draft.value = saved.text
        val mediaMap = restoredImgs.mapNotNull { b -> b.mediaId?.let { it to b.localFile } }.toMap()
        if (restoredImgs.isNotEmpty() || mediaMap.isNotEmpty()) {
            reduce { copy(draftImages = restoredImgs, media = media + mediaMap) }
        }
    }

    /** 切页时先保存最后一次输入，避免 250 毫秒防抖被页面销毁取消。 */
    internal fun leaveComposer(memory: ChatQuoteMemory?) {
        memory?.capture(member.key, state.value)
        draftSaveJob?.cancel()
        persistDraft(_draft.value, state.value.draftImages)
    }

    internal fun restoreReferences(memory: ChatQuoteMemory?) {
        val restored = memory?.restore(member.key, state.value) ?: return
        reduce { restored }
    }

    private fun scheduleDraftPersist(text: String, blocks: List<DraftInlineImage>) {
        draftSaveJob?.cancel()
        if (text.isBlank() && blocks.isEmpty()) return persistDraft(text, blocks)
        draftSaveJob = launch {
            delay(250)
            persistDraft(text, blocks)
        }
    }

    private fun persistDraft(text: String, blocks: List<DraftInlineImage>) {
        if (text.isBlank() && blocks.isEmpty()) {
            draftPrefs.edit().remove(member.key).apply()
            return
        }
        val payload = PersistedDraft(
            text = text,
            images = blocks.map { PersistedImg(it.token, it.localFile.absolutePath, it.mediaId) },
        )
        draftPrefs.edit().putString(member.key, codec.encodeToString(payload)).apply()
    }

    private fun notifyTyping(text: String) {
        if (!member.writable) return
        if (text.isBlank()) {
            typingIdleJob?.cancel()
            if (typingActiveSent) {
                typingActiveSent = false
                launch { runCatching { api.signal("chat.typing", Typing(false)) } }
            }
            return
        }
        val nowMs = System.currentTimeMillis()
        if (!typingActiveSent || nowMs - lastTypingSentAtMs >= 2500L) {
            typingActiveSent = true
            lastTypingSentAtMs = nowMs
            launch { runCatching { api.signal("chat.typing", Typing(true)) } }
        }
        typingIdleJob?.cancel()
        typingIdleJob = launch {
            delay(4000)
            if (typingActiveSent) {
                typingActiveSent = false
                runCatching { api.signal("chat.typing", Typing(false)) }
            }
        }
    }

    /** 保留卡片之外的原草稿，拒绝待发期间混用附件或普通发送。 */
    override fun accept(intent: Intent): Unit {
        val s = state.value
        if (s.cycleSending && (intent is Intent.Type || intent == Intent.ClearDraft)) return
        if (s.pendingCycle != null && intent.conflictsWithCycle()) {
            emit("请先移除或发送日历卡片")
            return
        }
        when (intent) {
            is Intent.AttachCycle -> {
                if (preparingImages > 0) emit("图片正在处理，请稍后重新选择卡片")
                else cycles.attach(intent.pending)
            }
            is Intent.SendCycle -> cycles.submit(intent.token, _draft.value)
            Intent.ClearCycle -> cycles.clear()
            is Intent.VisibleCycles -> cycles.visible(intent.ids)
            is Intent.CycleActive -> cycles.active(intent.active)
            is Intent.Type -> {
                val (nextText, nextBlocks) = reconcileDraftBlocks(_draft.value, intent.text, s.draftImages)
                _draft.value = nextText
                if (nextBlocks != s.draftImages) {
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
            Intent.ScrollToBottom -> {
                reduce { copy(unreadCount = 0, scrollToBottomTick = scrollToBottomTick + 1) }
                accept(Intent.MarkRead)
            }
            is Intent.ViewportBottom -> {
                if (intent.atBottom != s.isAtBottom) {
                    reduce { copy(isAtBottom = intent.atBottom, unreadCount = if (intent.atBottom) 0 else unreadCount) }
                } else if (intent.atBottom && s.unreadCount > 0) {
                    reduce { copy(unreadCount = 0) }
                }
                if (intent.atBottom) accept(Intent.MarkRead)
            }
            is Intent.JumpToQuote -> {
                val targetKey = s.items.firstOrNull { it is BubbleItem && it.messageId == intent.messageId }?.stableKey
                if (targetKey != null) reduce { copy(jumpToMsgKey = targetKey) }
            }
            Intent.ToggleDefaultSpeaker -> reduce { copy(defaultSpeaker = !defaultSpeaker) }
            Intent.ToggleAudioOnlyAnswer -> reduce { copy(audioOnlyAnswer = !audioOnlyAnswer) }
            Intent.ClearHighlight -> reduce { copy(jumpToMsgKey = null) }
            Intent.ClearPendingScroll -> reduce { copy(pendingScrollToKey = null) }
            Intent.ClearDraft -> {
                _draft.value = ""
                nextInlineImgNo = 1
                reduce { copy(draftImages = emptyList()) }
                scheduleDraftPersist("", emptyList())
                notifyTyping("")
            }
            is Intent.Send -> perform {
                val isSticker = intent.sticker.isNotEmpty()
                if (!isSticker) {
                    if (s.draftImages.any { it.uploading }) {
                        emit("图片正在上传，请稍候…")
                        return@perform
                    }
                    if (s.draftImages.any { it.failed || it.mediaId.isNullOrBlank() }) {
                        emit("有图片上传失败，请重试或移除")
                        return@perform
                    }
                }
                val text = if (isSticker) intent.sticker else expandDraftBlocks(_draft.value, s.draftImages)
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
                if (!isSticker) {
                    _draft.value = ""
                    nextInlineImgNo = 1
                    scheduleDraftPersist("", emptyList())
                    notifyTyping("")
                }
                reduce {
                    copy(
                        quote = null,
                        quoteQuestion = null,
                        quotePost = null,
                        quoteTx = null,
                        urgent = false,
                        unreadCount = 0,
                        pendingScrollToKey = key,
                        scrollToBottomTick = scrollToBottomTick + 1,
                        draftImages = if (isSticker) draftImages else emptyList(),
                    )
                }
                sync.enqueue(value)
                if (s.urgent && s.partnerFocus != null) api.signal("chat.urgent", value)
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
                sync.timeline().markRecalled(member.key, intent.messageId, now())
            }
            is Intent.Attach -> perform {
                try {
                    if (state.value.pendingCycle != null) {
                        emit("请先移除或发送日历卡片")
                        return@perform
                    }
                    attach(intent.uri, intent.voice, intent.forcedKind)
                } finally {
                    if (intent.voice && intent.uri.scheme == "file") {
                        val file = File(requireNotNull(intent.uri.path))
                        if (file.parentFile == context.cacheDir && file.name.startsWith("voice-")) file.delete()
                    }
                }
            }
            is Intent.InsertImageMd -> perform {
                preparingImages++
                val file = try { prepareChatImage(intent.uri) } finally { preparingImages-- }
                val token = "[图片${nextInlineImgNo++}]"
                val cur = _draft.value
                val prefix = if (cur.isNotBlank() && !cur.endsWith("\n") && !cur.endsWith(" ")) "$cur " else cur
                val nextText = "$prefix$token "
                _draft.value = nextText
                val item = DraftInlineImage(token = token, localFile = file, uploading = true)
                val nextBlocks = state.value.draftImages + item
                reduce { copy(draftImages = nextBlocks) }
                scheduleDraftPersist(nextText, nextBlocks)
                uploadInlineImage(item)
            }
            is Intent.RemoveInlineImage -> {
                val next = _draft.value.replace(intent.token, "").replace(Regex(" {2,}"), " ")
                val nextBlocks = s.draftImages.filterNot { it.token == intent.token }
                _draft.value = next
                reduce { copy(draftImages = nextBlocks) }
                scheduleDraftPersist(next, nextBlocks)
            }
            is Intent.RetryInlineImage -> {
                val target = s.draftImages.firstOrNull { it.token == intent.token } ?: return
                reduce {
                    copy(draftImages = draftImages.map {
                        if (it.token == intent.token) it.copy(uploading = true, failed = false) else it
                    })
                }
                uploadInlineImage(target)
            }
            is Intent.Open -> perform {
                require(intent.id.matches(Regex("[a-f0-9-]{36}")))
                val file = api.cachedMedia(intent.id, cache)
                reduce { copy(media = media + (intent.id to file)) }
            }
            is Intent.Dial -> {
                calls.dial(intent.video, s.partnerFocus != null, s.urgent)
                reduce { copy(urgent = false) }
            }
            is Intent.StartFocus -> perform {
                val mins = intent.minutes.coerceIn(5, 240)
                sync.setFocus(EntryInput(intent.title.ifBlank { "专注中" }, now() + mins * 60L))
            }
            is Intent.Search -> {
                searchQuery.value = if (intent.open) intent.query else ""
                reduce { copy(searching = intent.open, query = if (intent.open) intent.query else "") }
            }
            Intent.Focus -> perform {
                sync.setFocus(if (s.mine) null else EntryInput("专注 25 分钟", now() + 1500))
            }
            Intent.Join -> perform {
                require(s.url.startsWith("https://"))
                api.cowatch(EntryInput(title = "一起看", url = s.url))
                accept(Intent.Control(Watch(s.url)))
            }
            is Intent.Control -> perform {
                reduce { copy(watch = intent.watch) }
                api.signal("watch.sync", intent.watch)
            }
            Intent.MarkRead -> perform {
                val latest = s.items.firstOrNull { it is BubbleItem && !it.mine && it.status != MsgStatus.Read && it.seq < Long.MAX_VALUE } as? BubbleItem
                if (latest != null && member.writable && s.isAtBottom) api.read(latest.seq)
            }
        }
    }
}
