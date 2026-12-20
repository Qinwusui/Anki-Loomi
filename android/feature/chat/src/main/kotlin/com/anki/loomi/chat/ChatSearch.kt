package com.anki.loomi.chat

import androidx.compose.runtime.Immutable
import com.anki.loomi.database.StoredMessage
import com.anki.loomi.model.*
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeFormatter
import java.time.format.DateTimeParseException

/** 对方只匹配当前配对中的用户，不把系统消息归给对方。 */
enum class SearchSender(val label: String) { All("不限"), Mine("我"), Partner("对方") }

/** 按实际内容分类，带插图的正文也能从图片入口找到。 */
enum class SearchType(val label: String) {
    All("全部"), Text("文字"), Image("图片"), File("文件"), Card("卡片"),
    Video("视频"), Voice("语音"), Sticker("表情")
}

/** 文本原样留在当前页面，关闭或换号时销毁。日期两端均包含。 */
@Immutable
data class SearchFilters(
    val keyword: String = "",
    val sender: SearchSender = SearchSender.All,
    val type: SearchType = SearchType.All,
    val from: String = "",
    val until: String = "",
    val amount: String = "",
    val currency: String = "",
)

/** 摘要不持有消息、原件链接或在线授权信息。 */
@Immutable
data class SearchHit(val id: String, val seq: Long, val label: String, val preview: String, val area: LockArea? = null)

/** 下一页由第一条尚未展示的命中序号开始。 */
@Immutable
data class SearchPage(val hits: List<SearchHit> = emptyList(), val next: Long? = null)

/** 搜索访问范围不包含身份、凭据或其他模块的设置。 */
@Immutable
data class SearchAccess(val ledger: Boolean = true, val album: Boolean = true) {
    /** 在匹配任何字段前过滤整个来源，拒绝的卡片不影响页数。 */
    fun allows(area: LockArea?): Boolean = when (area) {
        LockArea.Ledger -> ledger
        LockArea.Album -> album
        LockArea.App -> false
        null -> true
    }
}

internal fun LockSession.searchAccess(): SearchAccess = SearchAccess(allowed(LockArea.Ledger), allowed(LockArea.Album))

/** 历史页仅保存各自的起始序号，返回时重新核对撤回和权限。 */
@Immutable
data class SearchView(
    val filters: SearchFilters = SearchFilters(),
    val page: SearchPage = SearchPage(),
    val cursors: List<Long> = emptyList(),
    val loading: Boolean = false,
    val error: String = "",
    val access: SearchAccess = SearchAccess(),
)

/** 筛选条件只编译一次，避免每条消息重复做日期转换与金额解析。 */
internal fun SearchFilters.compile(zone: ZoneId, access: SearchAccess = SearchAccess()): MessageQuery {
    fun day(raw: String): LocalDate? {
        if (raw.isBlank()) return null
        require(raw.trim().length == 10) { "日期请用 YYYY-MM-DD" }
        return try {
            LocalDate.parse(raw.trim())
        } catch (_: DateTimeParseException) {
            throw IllegalArgumentException("请检查日期，格式为 YYYY-MM-DD")
        }
    }
    val start = day(from)
    val end = day(until)
    require(start == null || end == null || start <= end) { "结束日期不能早于开始日期" }
    val cents = amount.trim().takeIf { it.isNotEmpty() }?.let { value ->
        require(value.matches(Regex("[0-9]{1,17}([.][0-9]{1,2})?"))) { "金额请输入非负数字，最多两位小数" }
        try {
            value.toBigDecimal().movePointRight(2).longValueExact()
        } catch (_: ArithmeticException) {
            throw IllegalArgumentException("金额超出范围")
        }
    }
    val unit = currency.trim()
    require(unit.isEmpty() || unit.matches(Regex("[a-zA-Z]{3}"))) { "请输入三位币种代码，如 CNY" }
    return MessageQuery(copy(keyword = keyword.trim(), currency = unit), zone,
        start?.atStartOfDay(zone)?.toEpochSecond() ?: Long.MIN_VALUE,
        end?.plusDays(1)?.atStartOfDay(zone)?.toEpochSecond() ?: Long.MAX_VALUE, cents, access)
}

private val searchTime = DateTimeFormatter.ofPattern("yyyy-MM-dd HH:mm")

/** 仅使用可见内容。受限卡片只允许公开标题，引用原聊天的预览不参与检索。 */
internal fun Message.searchText(files: List<ChatAttachment>, card: ChatCard?): String {
    if (recalledAt != null) return ""
    if (card != null) return card.searchText()
    if (contentMd == NUDGE_SENTINEL) return "想你了"
    return buildString {
        if (cycleCard == 1) append("日历卡片 ")
        files.forEach { append(it.name).append(' ') }
        if (!quoteTxId.isNullOrBlank()) {
            append(quoteTxCategory.orEmpty()).append(' ').append(quoteTxNote.orEmpty()).append(' ')
            append(quoteTxAccountName.orEmpty()).append(' ').append(quoteTxToAccountName.orEmpty()).append(' ')
        }
        if (!quotePostId.isNullOrBlank()) append(quotePostTitle.orEmpty()).append(' ').append(quotePostExcerpt.orEmpty()).append(' ')
        if (!quoteQuestionId.isNullOrBlank()) append(quoteQuestionTitle.orEmpty()).append(' ')
        append(mdMediaRegex.replace(cycleCaption(), ""))
    }.trim()
}

/** 对同一账号和配对的加密时间线进行可取消的倒序扫描。 */
internal class MessageQuery(
    private val filters: SearchFilters, private val zone: ZoneId,
    private val start: Long, private val end: Long, private val cents: Long?, private val access: SearchAccess,
) {
    /** 日期使用消息发送时间。只比较流水卡片中的整数分，绝不从正文猜金额。 */
    fun hit(row: Message, member: Membership): SearchHit? {
        if (row.recalledAt != null || row.coupleId != member.pair.id || row.id.isBlank() ||
            row.seq <= 0 || row.createdAt < start || row.createdAt >= end) return null
        val transaction = !row.quoteTxId.isNullOrBlank()
        val card = row.chatCard()
        if ((transaction && !access.ledger) || !access.allows(card?.protection())) return null
        val mine = row.senderId == member.uid
        val partner = row.senderId.isNotEmpty() && row.senderId == member.pair.partnerId
        when (filters.sender) {
            SearchSender.Mine -> if (!mine) return null
            SearchSender.Partner -> if (!partner) return null
            SearchSender.All -> Unit
        }
        if (cents != null && (!transaction || cents != row.quoteTxAmountCents)) return null
        if (filters.currency.isNotEmpty() && (!transaction ||
            !filters.currency.equals(row.quoteTxCurrency?.trim(), ignoreCase = true))) return null
        val files = row.chatAttachments()
        val isCard = card != null || transaction || row.cycleCard == 1 ||
            !row.quoteQuestionId.isNullOrBlank() || !row.quotePostId.isNullOrBlank()
        val matched = when (filters.type) {
            SearchType.All -> true
            // 撤回原文时只解除引用关系，回复仍是 quote，按其自身正文匹配。
            SearchType.Text -> (row.msgType == "text" || row.msgType == "markdown" || row.msgType == "quote") &&
                !isCard && files.none { it.kind == "file" }
            SearchType.Image -> row.msgType == "image" || files.any { it.kind == "image" } ||
                (!isCard && mdMediaRegex.containsMatchIn(row.contentMd))
            SearchType.File -> row.msgType == "file" || files.any { it.kind == "file" }
            SearchType.Card -> isCard
            SearchType.Video -> row.msgType == "video" || files.any { it.kind == "video" }
            SearchType.Voice -> row.msgType == "voice"
            SearchType.Sticker -> row.msgType == "sticker"
        }
        if (!matched) return null
        val text = row.searchText(files, card)
        val match = text.indexOf(filters.keyword, ignoreCase = true)
        if (match < 0) return null
        val offset = (match - 18).coerceAtLeast(0)
        val preview = if (text.isBlank()) when (row.msgType) {
            "image" -> "图片"
            "video" -> "视频"
            "voice" -> "语音"
            "sticker" -> "表情"
            "file" -> "文件"
            else -> "聊天消息"
        } else (if (offset > 0) "…" else "") + text.substring(offset, minOf(text.length, offset + 90))
        val sender = if (mine) "我" else if (partner) member.partnerName else "系统"
        val time = Instant.ofEpochSecond(row.createdAt).atZone(zone).format(searchTime)
        val money = row.quoteTxAmountCents?.takeIf { transaction }?.let {
            " · " + row.quoteTxCurrency.orEmpty() + " " + formatMoneyCents(it)
        }.orEmpty()
        return SearchHit(row.id, row.seq, "$sender · $time$money", preview,
            if (transaction) LockArea.Ledger else card?.protection())
    }

    /** 每批最多 128 条，读到第 13 个匹配项即停止。无 OFFSET，新增消息不挤动下一页。 */
    suspend fun page(member: Membership, cursor: Long, read: suspend (Long, Int) -> List<StoredMessage>): SearchPage {
        val hits = mutableListOf<SearchHit>()
        var through = cursor
        while (through > 0) {
            val batch = read(through, 128)
            for (stored in batch) {
                currentCoroutineContext().ensureActive()
                if (stored.owner != member.key) continue
                val row = codec.decodeFromString<Message>(stored.payload)
                if (stored.seq != row.seq) continue
                val hit = hit(row, member) ?: continue
                if (hits.size == 12) return SearchPage(hits, hit.seq)
                hits.add(hit)
            }
            if (batch.size < 128) break
            through = batch.last().seq - 1
        }
        return SearchPage(hits)
    }
}
