package com.anki.loomi.model

import androidx.compose.runtime.Immutable
import java.time.LocalDate
import java.time.LocalTime
import java.time.Instant
import java.time.ZoneId

/** 只在本机核对时使用。商户和时间不参与重绘，也不进入机器人提问。 */
@Immutable
data class ScannedPayment(
    val cents: Long, val label: String, val category: String = "", val merchant: String = "",
    val date: LocalDate? = null, val clock: LocalTime? = null,
) {
    /** 没有可信时间时保留草稿创建时间，日期按设备本地时区解释。 */
    fun occurred(fallback: Long, zone: ZoneId = ZoneId.systemDefault()): Long {
        val base = Instant.ofEpochSecond(fallback).atZone(zone)
        val local = (date ?: base.toLocalDate()).atTime(clock ?: base.toLocalTime())
        return local.atZone(zone).toEpochSecond()
    }

    /** 带正负号或收付款标识的金额优先采用识别方向。 */
    fun kind(suggested: String?): String = when {
        label in setOf("收入", "收款") -> "income"
        label == "金额" && suggested == "income" -> "income"
        else -> "expense"
    }
}

/** 仅 [summary] 可发给模型，内容为白名单字段重绘的 JPEG。 */
@Immutable
data class ReceiptScan(val summary: String, val payments: List<ScannedPayment>)

/** 整批核对容量，明确拒绝超限，不能静默截断。 */
fun List<ReceiptScan>.appendScans(more: List<ReceiptScan>, limit: Int): List<ReceiptScan> {
    if (size + more.size > 4) throw RequestFailure(400, "每批最多 4 张，请分批识别")
    val batch = this + more
    val count = batch.sumOf { it.payments.size }
    if (count > limit) throw RequestFailure(400, "识别到 ${count} 笔，每批最多 ${limit} 笔，请裁剪或分批添加")
    return batch
}

/** 每一个建议最多使用一次。即使生成结果合并了同额交易，本地仍逐行保留。 */
fun <T> List<ScannedPayment>.matchSuggestions(items: List<T>, amount: (T) -> Long): List<Pair<ScannedPayment, T?>> {
    val remaining = items.toMutableList()
    return map { payment ->
        val index = remaining.indexOfFirst { amount(it) == payment.cents }
        payment to if (index >= 0) remaining.removeAt(index) else null
    }
}
