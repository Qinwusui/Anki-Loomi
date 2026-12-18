package com.anki.loomi.finance

import androidx.compose.runtime.Immutable
import com.anki.loomi.model.ledgerSeconds
import com.anki.loomi.model.ledgerTime
import java.time.ZoneId
import kotlinx.serialization.Serializable

/** 只识别准确的 Android 包名。银行没有默认模板，必须由本人显式指定。 */
internal enum class PaymentSource(val label: String, val pkg: String, val bank: Boolean = true) {
    WeChat("微信", "com.tencent.mm", false),
    Alipay("支付宝", "com.eg.android.AlipayGphone", false),
    Cmb("招商银行", "cmb.pb"),
    Icbc("工商银行", "com.icbc"),
    Ccb("建设银行", "com.chinamworld.main"),
    Boc("中国银行", "com.chinamworld.bocmbci"),
    Abc("农业银行", "com.android.bankabc"),
    Custom("自选银行", "");

    /** 微信的普通聊天、银行营销、余额或登录提醒不能依靠正文变为交易。 */
    fun accepts(title: String): Boolean = when (this) {
        WeChat -> title in setOf("微信支付", "微信收款助手", "微信收款商业版")
        Alipay -> title in setOf("支付宝", "支付宝到账通知", "支付宝收款", "支付成功", "收款通知")
        Cmb, Icbc, Ccb, Boc, Abc, Custom -> (this != Custom && title == label) || title in setOf("交易提醒", "交易通知", "动账提醒", "动账通知")
    }
}

/** 非序列化、无自动 toString，仅在当前回调内读取标题与单一正文。 */
internal class PaymentText(val title: String, val body: String)

@Immutable @Serializable
internal data class PaymentRules(
    val enabled: Set<PaymentSource> = emptySet(),
    val templates: Map<PaymentSource, String> = emptyMap(),
    val customPackage: String = "",
) {
    val valid: Boolean get() = enabled.isNotEmpty() && templates.values.all { compileTemplate(it) != null } &&
        enabled.all { !it.bank || it in templates } && (PaymentSource.Custom !in enabled || bankPackage(customPackage))

    /** 不按前缀、名称或通配符匹配，用户选择的额外银行也必须有规则。 */
    fun sourceFor(pkg: String, defaultSms: String? = null): PaymentSource? = enabled.singleOrNull {
        if (it == PaymentSource.Custom) pkg != defaultSms && bankPackage(customPackage) && customPackage == pkg
        else it.pkg == pkg
    }

    /** 试算只反馈命中字段，绝不把通知、卡号、金额、商户或具体时刻回显到结果。 */
    fun trial(source: PaymentSource, text: String, zone: ZoneId): String? {
        val bill = parsePayment(source, templates[source].orEmpty(), text, 1000, zone) ?: return null
        val shop = if (bill.merchant.isBlank()) "未提供商户" else "商户已隐藏"
        val time = if ("通知时间" in bill.status) "使用通知时间" else "交易时间已隐藏"
        return "${source.label} · ${bill.direction} · ¥＊＊ · $shop · $time"
    }
}

/** 即使换了默认处理器，常见短信应用也不能充当自选银行。 */
private val messagingPackages = setOf(
    "com.android.mms", "com.android.messaging", "com.google.android.apps.messaging",
    "com.samsung.android.messaging", "com.sonyericsson.conversations", "com.htc.sense.mms",
    "com.huawei.message", "com.miui.mms", "com.coloros.mms", "com.oppo.mms", "com.vivo.mms",
    "com.oneplus.mms", "org.thoughtcrime.securesms", "com.whatsapp", "org.telegram.messenger",
)

/** 只接受 Android 应用包名，不允许复用内置来源绕过判定。 */
private fun bankPackage(pkg: String): Boolean {
    if (pkg.lowercase() in messagingPackages) return false
    if (pkg.length !in 3..200 || '.' !in pkg || PaymentSource.entries.any { it.pkg == pkg }) return false
    return pkg.split('.').all { part ->
        part.isNotEmpty() && part.first().isLetter() && part.all { it in 'A'..'Z' || it in 'a'..'z' || it in '0'..'9' || it == '_' }
    }
}

internal const val PAYMENT_LIMIT = 512
internal const val TEMPLATE_LIMIT = 96
private const val AMOUNT = "{金额}"
private const val DIRECTION = "{方向}"
private const val MERCHANT = "{商户}"
private const val TIME = "{时间}"
private val literals = listOf(
    "人民币", "银行卡", "借记卡", "信用卡", "尾号", "账户", "交易", "金额", "商户", "时间",
    "交易对方", "对方", "支付方式", "您", "的", "卡", "在", "于", "向", "元", "，", ",", "。", "：", ":", " ", "¥", "￥",
)
private val directions = mapOf(
    "支付成功" to "支出", "付款成功" to "支出", "已支付" to "支出", "已付款" to "支出",
    "消费" to "支出", "支出" to "支出", "扣款" to "支出",
    "微信支付收款" to "收入", "支付宝到账" to "收入", "收款成功" to "收入",
    "已收款" to "收入", "收款" to "收入", "到账" to "收入", "入账" to "收入", "收入" to "收入",
)
private val prohibited = listOf(
    "验证", "驗證", "码", "碼", "校验", "动态", "口令", "密码", "otp", "code", "pin", "登录", "登陆", "卡号",
    "余额", "餘額", "余額", "餘额", "可用", "退款", "退回", "撤销", "失败", "待支付", "申请", "取消", "未完成",
    "还款", "转账", "预授权", "支付中", "验证码", "红包", "充值", "提现", "积分", "优惠", "奖励", "邀请",
)
private val atoms = listOf(AMOUNT, DIRECTION, MERCHANT, TIME, """\d{4}""", """\s""") + literals

/** 固定宽度正则仅支持四位数字与单个空格。词表之外的字符不会被当作规则持久化。 */
private fun compileTemplate(pattern: String): List<String>? {
    if (pattern.length !in 1..TEMPLATE_LIMIT) return null
    val tokens = mutableListOf<String>()
    var offset = 0
    while (offset < pattern.length) {
        val token = atoms.firstOrNull { pattern.startsWith(it, offset) } ?: return null
        tokens += token
        offset += token.length
    }
    if (tokens.count { it == AMOUNT } != 1 || tokens.count { it == DIRECTION } != 1 ||
        tokens.count { it == MERCHANT } > 1 || tokens.count { it == TIME } > 1) return null
    val shop = tokens.indexOf(MERCHANT)
    if (shop >= 0 && shop < tokens.lastIndex && tokens[shop + 1] !in literals) return null
    return tokens
}

private val presets = listOf(
    "{方向}{金额}元", "{方向} {金额}元", "{方向}¥{金额}", "{方向}￥{金额}", "{方向}{金额}元。",
    "{方向}{金额}元，商户：{商户}", "向{商户} {方向}{金额}元", "{方向}{金额}元，交易对方：{商户}",
).map { requireNotNull(compileTemplate(it)) }

/** 输入最多 512 字符，模板最多 96 个记号。每次只向前消费，不回溯、不调用用户正则。 */
internal fun parsePayment(
    source: PaymentSource, template: String, text: String, posted: Long, zone: ZoneId,
    clock: () -> Long = System::nanoTime,
): Bill? {
    val start = clock()
    fun expired(): Boolean = clock() - start > 50_000_000L
    if (text.length !in 1..PAYMENT_LIMIT || posted <= 0 || prohibited.any { text.contains(it, true) }) return null
    val choices = when {
        template.isNotEmpty() -> listOf(compileTemplate(template) ?: return null)
        source.bank -> return null
        else -> presets
    }
    for (tokens in choices) {
        if (expired()) return null
        val result = matchPayment(source, tokens, text, posted, zone, ::expired)
        if (result != null && !expired()) return result
    }
    return null
}

/** 只接受整条匹配。数字不进入商户，尾号不生成字段，缺少原时间时明确采用系统通知时间。 */
private fun matchPayment(
    source: PaymentSource, tokens: List<String>, text: String, posted: Long, zone: ZoneId, expired: () -> Boolean,
): Bill? {
    var pos = 0
    var merchant = ""
    var direction = ""
    var cents = 0L
    var time = ""
    for ((i, token) in tokens.withIndex()) {
        if (expired() || pos >= text.length) return null
        when (token) {
            TIME -> {
                if (pos + 19 > text.length) return null
                time = text.substring(pos, pos + 19)
                pos += 19
            }
            DIRECTION -> {
                val word = directions.keys.firstOrNull { text.startsWith(it, pos) } ?: return null
                direction = directions.getValue(word)
                pos += word.length
            }
            AMOUNT -> {
                val from = pos
                while (pos < text.length && (text[pos] in '0'..'9' || text[pos] == '.')) pos++
                cents = parseReceiptCents(text.substring(from, pos))?.takeIf { it > 0 } ?: return null
            }
            MERCHANT -> {
                val end = if (i == tokens.lastIndex) text.length else text.indexOf(tokens[i + 1], pos)
                if (end - pos !in 1..32) return null
                merchant = text.substring(pos, end)
                pos = end
                if (merchant.any { !it.isLetter() && it !in "·（）()-" }) return null
            }
            """\d{4}""" -> repeat(4) {
                if (pos >= text.length || text[pos++] !in '0'..'9') return null
            }
            """\s""" -> if (text[pos++] != ' ') return null
            else -> {
                if (!text.startsWith(token, pos)) return null
                pos += token.length
            }
        }
    }
    if (pos != text.length) return null
    val seconds = if (time.isEmpty()) posted / 1000 else time.ledgerSeconds(zone) ?: return null
    if (seconds <= 0) return null
    return Bill("${source.label}通知", merchant, seconds.ledgerTime(zone), seconds, direction,
        cents, "其他", if (time.isEmpty()) "按通知时间" else "按交易时间", "")
}
