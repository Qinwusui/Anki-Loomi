package com.anki.loomi.chat

import androidx.compose.runtime.Immutable
import com.anki.loomi.model.BotDraft
import com.anki.loomi.model.BotIdentity
import com.anki.loomi.model.BotKind
import java.math.BigDecimal
import java.time.Instant
import java.time.LocalDate
import java.time.ZoneId
import java.time.format.DateTimeParseException

/** 本地面板不进入聊天消息序列，也不会触发新模型请求。 */
enum class BotPage(val title: String) {
    Profiles("我们的画像"), Weekly("恋爱周报"), Help("机器人使用说明"), Edit("核对草稿"), Rewrite("重写草稿"),
    Replace("替换未结束的决定？"),
}

/** 每条指令有唯一的初始接收人，服务端负责按职责转交。 */
internal enum class BotCommand(
    val label: String, val hint: String, val recipient: BotIdentity, val page: BotPage? = null,
) {
    Ledger("记账", "晚餐 68 元，记入共同账户", BotIdentity.Zhang),
    Decide("决定", "周末去哪儿？看展、徒步、读书", BotIdentity.Xuan),
    Ask("问", "我们下一次纪念日是哪天？", BotIdentity.Yu),
    Together("在一起多久", "从相恋当天算起", BotIdentity.Yu),
    Suggest("建议", "给我们一个相处建议", BotIdentity.Yu),
    Profiles("画像", "查看或修正我们的画像", BotIdentity.Yu, BotPage.Profiles),
    Weekly("周报", "查看历次周报", BotIdentity.Ji, BotPage.Weekly),
    Help("帮助", "指令和隐私说明", BotIdentity.Yu, BotPage.Help),
}

@Immutable
internal data class BotInput(
    val recipient: BotIdentity,
    val text: String,
    val body: String,
    val command: BotCommand? = null,
) {
    val acceptsReceipt: Boolean get() = command == BotCommand.Ledger || command == null && recipient == BotIdentity.Zhang
}

/** 仅匹配行首完整词元，拒绝嵌入网址、转述、代码或普通输入的部分匹配。 */
internal fun botInput(raw: String): BotInput? {
    val prefix = raw.firstOrNull() ?: return null
    val token = raw.drop(1).takeWhile { !it.isWhitespace() }
    val body = raw.drop(token.length + 1).trim()
    return when (prefix) {
        '/', '／' -> {
            val command = BotCommand.entries.find { it.label == token } ?: return null
            BotInput(command.recipient, "/" + raw.drop(1).trimEnd(), body, command)
        }
        '@', '＠' -> {
            val bot = BotIdentity.entries.find { it.display == token } ?: return null
            BotInput(bot, "@" + raw.drop(1).trimEnd(), body)
        }
        else -> null
    }
}

/** 引用、插图、全屏编辑器与经期附言均保持原输入语义。 */
internal fun State.botComposerEnabled(): Boolean = quote == null && quoteQuestion == null &&
    quotePost == null && quoteTx == null && pendingCycle == null && draftImages.isEmpty() && !preparingImages

/** 提交前验证服务端实际会写入的数据，空值草稿仍允许取消或重写。 */
internal fun BotDraft.validForConfirm(accountIds: Set<String>): Boolean = when (kind) {
    BotKind.Decision -> title.isNotBlank() && title.codePointCount(0, title.length) <= 48 && options.size in 2..8 &&
        options.none { it.isBlank() || it.codePointCount(0, it.length) > 24 } &&
        options.map { it.trim() }.distinct().size == options.size
    BotKind.Ledger -> entries.isNotEmpty() && entries.all {
        it.amountCents in 1..99_999_999_999L && it.accountId in accountIds && it.category.isNotBlank() && it.occurredAt > 0 &&
            (it.type == "expense" || it.type == "income")
    }
}

internal fun Long.botMoney(): String = BigDecimal.valueOf(this, 2).toPlainString()

/** 不接受科学计数、溢出和三位小数，不能四舍五入悄悄改变用户填写的金额。 */
internal fun String.botCents(): Long? {
    if (!matches(Regex("""[0-9]{1,17}(?:\.[0-9]{1,2})?"""))) return null
    return try { BigDecimal(this).movePointRight(2).longValueExact().takeIf { it > 0 } }
    catch (_: ArithmeticException) { null }
}

internal fun Long.botDay(): String =
    Instant.ofEpochSecond(this).atZone(ZoneId.systemDefault()).toLocalDate().toString()

/** 编辑公历日期时保留原本的本地时分秒。 */
internal fun Long.withBotDate(date: String): Long? = try {
    val zone = ZoneId.systemDefault()
    LocalDate.parse(date).atTime(Instant.ofEpochSecond(this).atZone(zone).toLocalTime())
        .atZone(zone).toEpochSecond().takeIf { it > 0 }
} catch (_: DateTimeParseException) {
    null
}
