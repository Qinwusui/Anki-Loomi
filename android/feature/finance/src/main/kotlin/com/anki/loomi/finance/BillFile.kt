package com.anki.loomi.finance

import androidx.compose.runtime.Immutable
import com.anki.loomi.model.ledgerSeconds
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.nio.ByteBuffer
import java.nio.charset.CharacterCodingException
import java.nio.charset.Charset
import java.security.MessageDigest
import java.time.ZoneId
import kotlinx.serialization.Serializable

/** 只提取预览与去重所需字段。原始订单号、商品说明和付款账号不进入草稿。 */
@Immutable @Serializable
internal data class Bill(
    val source: String, val merchant: String, val time: String, val seconds: Long,
    val direction: String, val amount: Long, val category: String, val status: String,
    val digest: String, val problem: String = "", val special: Boolean = false,
    val selected: Boolean = false,
    val eventDigest: String = "",
) {
    val kind: String get() = if (direction == "支出") "expense" else "income"
    val selectable: Boolean get() = problem.isEmpty()
    val normal: Boolean get() = selectable && !special
}

internal const val BILL_ROWS = 5000
internal const val BILL_BYTES = 8 * 1024 * 1024

/** 不依赖文件选择器报告的大小，限制实际读入量与解压量。 */
internal fun InputStream.limitedBytes(limit: Int): ByteArray {
    val bytes = ByteArrayOutputStream()
    val buffer = ByteArray(8192)
    while (true) {
        val count = read(buffer)
        if (count < 0) break
        require(bytes.size() + count <= limit)
        bytes.write(buffer, 0, count)
    }
    return bytes.toByteArray()
}

/** 文件按魔数判型，不信任扩展名或 MIME 类型。 */
internal fun readBills(bytes: ByteArray, zone: ZoneId): List<Bill> {
    require(bytes.size in 1..BILL_BYTES)
    val rows = if (bytes[0] == 80.toByte() && bytes.getOrNull(1) == 75.toByte()) {
        excelRows(bytes)
    } else csvRows(decodeCsv(bytes))
    val result = mutableListOf<Bill>()
    for (sheet in rows) {
        val start = sheet.indexOfFirst { row ->
            row.any { it.trim() in listOf("交易时间", "创建时间", "交易创建时间") } &&
                row.any { it.trim() in listOf("收/支", "收支", "收支类型") }
        }
        if (start < 0) continue
        val header = sheet[start].map { it.trim().replace('（', '(').replace('）', ')') }
        fun index(vararg names: String): Int = header.indexOfFirst { it in names }
        val date = index("交易时间", "创建时间", "交易创建时间")
        val category = index("交易分类", "交易类型", "分类", "类型")
        val refund = index("成功退款(元)", "退款金额(元)", "退款金额")
        val shop = index("交易对方", "对方名称", "商户名称")
        val direction = index("收/支", "收支", "收支类型")
        val price = index("金额(元)", "金额", "交易金额(元)")
        val status = index("当前状态", "交易状态", "状态")
        val order = index("交易单号", "交易订单号", "交易号")
        require(minOf(shop, price, status) >= 0)
        val source = when {
            sheet.take(start).any { row -> row.any { "支付宝" in it } } -> "支付宝"
            sheet.take(start).any { row -> row.any { "微信" in it } } -> "微信"
            index("交易订单号", "交易号", "交易分类", "对方账号") >= 0 -> "支付宝"
            index("交易单号", "当前状态", "商户单号") >= 0 -> "微信"
            else -> throw IllegalArgumentException()
        }
        for (i in start + 1 until sheet.size) {
            val row = sheet[i]
            fun at(column: Int): String = row.getOrNull(column)?.trim().orEmpty()
            if (at(date).isEmpty() && at(price).isEmpty() && at(status).isEmpty()) continue
            if (at(date).startsWith("---") || at(date) == header[date]) continue
            val time = at(date)
            val seconds = billTime(time, zone)
            val amount = at(price).removePrefix("¥").removePrefix("￥").trim()
            val cents = if (groupedAmount.matches(amount)) parseReceiptCents(amount.replace(",", "")) else null
            // 旧版支付宝导出保留交易成功状态，另列成功退款金额。
            val returned = at(refund).removePrefix("¥").removePrefix("￥").replace(",", "")
            val state = if (returned.isNotBlank() && parseReceiptCents(returned) != 0L)
                at(status) + " · 退款 " + at(refund) else at(status)
            val kind = at(category)
            val flow = at(direction)
            val problem = when {
                seconds == null -> "时间无效"
                cents == null || cents <= 0L -> "金额无效"
                flow !in setOf("收入", "支出") -> "不计收支"
                state !in paid -> "未成交或状态待核对"
                kind.length > 100 || at(shop).length > 2000 -> "内容过长"
                else -> ""
            }
            val id = at(order).removeSurrounding("=\"", "\"").trim()
            val digest = if (id in listOf("", "-", "/")) "" else {
                val hash = MessageDigest.getInstance("SHA-256").digest("$source:$id".toByteArray())
                hash.toHexString()
            }
            require(result.size < BILL_ROWS)
            result += Bill(source, at(shop), time, seconds ?: 0L, flow, cents ?: 0L, kind, state, digest,
                problem, specialTransaction.containsMatchIn(kind + state) || state == "对方已收钱")
        }
    }
    require(result.isNotEmpty())
    return result
}

private val paid = setOf("支付成功", "交易成功", "已收钱", "已收款", "已转账", "已存入零钱", "收款成功", "对方已收钱", "已到账", "退款成功")
private val specialTransaction = Regex("退款|退回|转账|提现|还款|充值|理财|红包|撤销|转入|转出")
private val groupedAmount = Regex("""(?:[0-9]+|[0-9]{1,3}(?:,[0-9]{3})+)(?:\.[0-9]{1,2})?""")
private val stamp = Regex("""(\d{4})[-/](\d{1,2})[-/](\d{1,2})(?:[ T](\d{1,2}):(\d{2})(?::(\d{2})(?:\.\d{1,9})?)?)?""")

/** 日期与分钟精度仅在生成服务器秒时间戳时补零。 */
private fun billTime(text: String, zone: ZoneId): Long? {
    val fields = stamp.matchEntire(text)?.groupValues ?: return null
    fun two(index: Int): String = fields[index].padStart(2, '0')
    return ("${fields[1]}-${two(2)}-${two(3)} ${two(4)}:${two(5)}:${two(6)}").ledgerSeconds(zone)
}

private fun decodeCsv(bytes: ByteArray): String {
    val utf16 = bytes.take(2) == listOf((-1).toByte(), (-2).toByte()) ||
        bytes.take(2) == listOf((-2).toByte(), (-1).toByte())
    return try {
        (if (utf16) Charsets.UTF_16 else Charsets.UTF_8).newDecoder().decode(ByteBuffer.wrap(bytes)).toString()
    } catch (_: CharacterCodingException) {
        Charset.forName("GB18030").newDecoder().decode(ByteBuffer.wrap(bytes)).toString()
    }.removePrefix("\uFEFF")
}

/** 引号内保留换行、逗号与双引号；畸形引号拒绝整份，避免列错位。 */
private fun csvRows(text: String): List<List<List<String>>> {
    val rows = mutableListOf<List<String>>()
    var columns = mutableListOf<String>()
    val field = StringBuilder()
    var quoted = false
    var i = 0
    forLoop@ while (i <= text.length) {
        val c = text.getOrNull(i++) ?: '\n'
        require(field.length <= 4096 && columns.size < 80 && rows.size <= BILL_ROWS + 200)
        when {
            c == '"' && quoted && text.getOrNull(i) == '"' -> {
                field.append('"')
                i++
            }
            c == '"' && (quoted || field.isBlank()) -> quoted = !quoted
            quoted -> field.append(c)
            c == ',' || c == '\r' || c == '\n' -> {
                columns += field.toString()
                field.clear()
                if (c == ',') continue@forLoop
                if (c == '\r' && text.getOrNull(i) == '\n') i++
                if (columns.any { it.isNotBlank() }) rows += columns
                columns = mutableListOf()
            }
            else -> field.append(c)
        }
    }
    require(!quoted)
    return listOf(rows)
}
