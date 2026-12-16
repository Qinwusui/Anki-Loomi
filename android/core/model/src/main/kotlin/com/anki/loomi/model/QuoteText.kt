package com.anki.loomi.model

import java.math.BigDecimal
import java.time.Instant
import java.time.ZoneId

private val quoteFence = Regex("(?m)^\\s*(?:`{3,}|~{3,}).*$")
private val quoteImage = Regex("!\\[[^\\]]*\\]\\([^)]*\\)")
private val quoteLink = Regex("\\[([^\\]]+)\\]\\([^)]*\\)")
private val quoteMediaUrl = Regex("loomi://media/([A-Za-z0-9_-]+)")
private val quoteRule = Regex("(?m)^\\s*(?:-{3,}|\\*{3,}|_{3,})\\s*$")
private val quoteHeading = Regex("(?m)^\\s{0,3}#{1,6}\\s+")
private val quoteMarker = Regex("(?m)^\\s{0,3}>\\s?")
private val quoteBullet = Regex("(?m)^\\s{0,3}[-*+]\\s+")
private val quoteEmphasis = Regex("[*_~`]")
private val quotePipe = Regex("\\|")
private val quoteSpace = Regex("\\s+")

/** 解析服务端存储的说说引用快照；没有有效 id 时返回 null。 */
fun quotedPost(
    id: String?,
    authorId: String?,
    title: String?,
    excerpt: String?,
    mediaId: String?,
): QuotedPost? {
    val postId = id.orEmpty()
    if (postId.isBlank()) return null
    return QuotedPost(postId, authorId.orEmpty(), title.orEmpty(), excerpt.orEmpty(), mediaId.orEmpty())
}

/** 解析服务端存储的流水引用快照；没有有效 id 时返回 null。 */
fun quotedTransaction(
    id: String?,
    txType: String? = null,
    category: String? = null,
    amountCents: Long? = null,
    currency: String? = null,
    accountName: String? = null,
    toAccountName: String? = null,
    operatorId: String? = null,
    note: String? = null,
    occurredAt: Long? = null,
    receiptMediaId: String? = null,
): QuotedTransaction? {
    val txId = id.orEmpty()
    if (txId.isBlank()) return null
    return QuotedTransaction(
        id = txId,
        txType = txType.orEmpty(),
        category = category.orEmpty(),
        amountCents = amountCents ?: 0L,
        currency = currency.orEmpty(),
        accountName = accountName.orEmpty(),
        toAccountName = toAccountName.orEmpty(),
        operatorId = operatorId.orEmpty(),
        note = note.orEmpty(),
        occurredAt = occurredAt ?: 0L,
        receiptMediaId = receiptMediaId.orEmpty(),
    )
}

/** 与服务端相同的纯文本摘要规则；预览与发送后卡片保持一致。 */
fun plainPostExcerpt(markdown: String, maxRunes: Int = 80): String {
    var s = markdown.replace("\r\n", "\n").replace('\r', '\n')
    s = quoteFence.replace(s, " ")
    s = quoteImage.replace(s, " ")
    s = quoteLink.replace(s) { it.groupValues[1] }
    s = quoteMediaUrl.replace(s, " ")
    s = quoteRule.replace(s, " ")
    s = quoteHeading.replace(s, "")
    s = quoteMarker.replace(s, "")
    s = quoteBullet.replace(s, "")
    s = quoteEmphasis.replace(s, "")
    s = quotePipe.replace(s, " ")
    s = quoteSpace.replace(s, " ").trim()
    if (maxRunes <= 0) return ""
    if (s.codePointCount(0, s.length) <= maxRunes) return s
    val end = s.offsetByCodePoints(0, maxRunes)
    return s.substring(0, end) + "…"
}

/** 首图优先取相册网格第一张，没有时回退到正文内第一张 Markdown 图片。 */
fun firstPostMediaId(mediaJson: String, contentMd: String): String {
    val ids = runCatching { codec.decodeFromString<List<String>>(mediaJson) }.getOrNull()
    ids?.firstOrNull { it.isNotBlank() }?.trim()?.let { return it }
    return quoteMediaUrl.find(contentMd)?.groupValues?.getOrNull(1).orEmpty()
}

fun transactionTypeLabel(txType: String): String = when (txType) {
    "expense" -> "支出"
    "income" -> "收入"
    "transfer" -> "转账"
    else -> txType.ifBlank { "流水" }
}

fun formatMoneyCents(cents: Long): String = BigDecimal.valueOf(cents, 2).toPlainString()

fun transactionAmountLabel(tx: QuotedTransaction): String {
    val sign = when (tx.txType) {
        "expense" -> "-"
        "income" -> "+"
        else -> ""
    }
    val currency = tx.currency.trim()
    val amount = formatMoneyCents(tx.amountCents)
    return if (currency.isBlank()) "$sign$amount" else "$sign$currency $amount"
}

fun transactionDateLabel(seconds: Long, zone: ZoneId = ZoneId.systemDefault()): String =
    if (seconds <= 0L) "" else Instant.ofEpochSecond(seconds).atZone(zone).toLocalDate().toString()
