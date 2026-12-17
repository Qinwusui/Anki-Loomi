package com.anki.loomi.sync

import com.anki.loomi.model.ScannedPayment
import java.math.BigDecimal
import java.time.DateTimeException
import java.time.LocalDate
import java.time.LocalTime
import java.text.Normalizer

/** 只输出固定词表，绝不把 OCR 原文、识别到的码值或任意模型标签写入聊天。 */
internal object ImagePolicy {
    private val scenes = mapOf(
        "beach" to "海滩", "mountain" to "山景", "sky" to "天空", "sunset" to "日落",
        "lake" to "湖泊", "sea" to "海边", "waterfall" to "瀑布", "forest" to "森林",
        "landscape" to "风景", "garden" to "花园", "flower" to "鲜花", "tree" to "树木",
        "cat" to "猫咪", "dog" to "狗狗", "bird" to "小鸟", "pet" to "宠物",
        "food" to "美食", "meal" to "用餐", "dish" to "菜品", "cuisine" to "美食",
        "cake" to "蛋糕", "coffee" to "咖啡", "fruit" to "水果", "dessert" to "甜品",
        "snow" to "雪景", "train" to "火车", "airplane" to "飞机", "architecture" to "建筑",
    )
    private val topics = mapOf(
        "旅行" to "旅行", "登机" to "旅行", "电影" to "电影", "演唱会" to "演唱会",
        "生日快乐" to "生日", "纪念日" to "纪念日", "咖啡" to "咖啡", "蛋糕" to "蛋糕",
    )
    private val excluded = setOf("person", "human", "skin", "underwear", "swimsuit", "bikini",
        "baby", "child", "nudity", "weapon", "gun", "blood", "document", "passport", "tattoo")
    private val unsafe = Regex("身份证|病历|就诊|诊断|处方|检验报告|住院|孕检|护照|出生证明|色情|裸照|暴力|自残|毒品|博彩")

    /** 不可靠场景不保留像素，聊天最多返回经过白名单归类的内容。 */
    fun tags(labels: List<Pair<String, Float>>, text: String, album: Boolean): List<String> {
        if (unsafe.containsMatchIn(text) || labels.any { it.first.lowercase() in excluded }) return emptyList()
        val tags = labels.mapNotNull { (label, score) ->
            if (score >= (if (album) .90f else .80f)) scenes[label.lowercase()] else null
        }
        return (tags + if (album) emptyList() else topics.filterKeys { it in text }.values).distinct().take(4)
    }

    private val money = Regex("""(?<![0-9.,])([-+]?)\s*¥?\s*([0-9]{1,3}(?:,[0-9]{3})+|[0-9]{1,6})(?:\.([0-9]{1,2}))?(?![0-9.,])""")
    private val total = Regex("实际支付|实付金额|实付款|实付|支付金额|付款金额|收款金额|合计|应付|金额|总价|收款|付款|支出|收入|支付")
    private val privateLine = Regex("账号|卡号|电话|手机|订单|流水|单号|地址|编号|验证码|收货|取件|密码|[0-9]{7,}|@|银行卡|余额|找零|已关闭|交易失败")
    private val categories = mapOf("餐饮" to "餐饮", "午餐" to "餐饮", "晚餐" to "餐饮",
        "咖啡" to "餐饮", "地铁" to "交通", "公交" to "交通", "出租车" to "交通",
        "超市" to "购物", "商场" to "购物", "酒店" to "住宿")
    private val date = Regex("""(?<!\d)(20\d{2})[-/.年](\d{1,2})[-/.月](\d{1,2})日?(?!\d)""")
    private val time = Regex("""(?<!\d)([01]?\d|2[0-3]):([0-5]\d)(?::([0-5]\d))?(?!\d)""")
    private val partialDay = Regex("""(?<![\d.])(\d{1,2})[-/月](\d{1,2})日?(?![\d.])""")
    private val storeName = Regex("""(?:商户(?:名称)?|商家(?:名称)?|门店|店名)[:\s]+([\p{L}·（）() ]{2,32})""")
    private val merchant = Regex("""[\p{L}·（）() ]{2,32}""")
    private val summary = Regex("总支出|总收入|本月收入|本月支出|本月结余|月度账单|账单统计|小计|优惠|折扣|原价|立减|手续费|总计.*笔")
    private val finalLabels = setOf("实际支付", "实付金额", "实付款", "实付", "支付金额", "付款金额", "收款金额")

    /** 一张摘要保留所有候选行，仅缩短行距。 */
    fun summaryHeight(count: Int): Int = 80 + minOf(14, count) * 70

    /** 只允许重新绘制金额、日期和通用类别，不复用原图像素或任意店名。 */
    fun receiptFields(text: String, payments: List<ScannedPayment> = receiptPayments(text)): List<String> {
        if (payments.isEmpty()) return emptyList()
        return buildList {
            if (payments.size == 1) {
                date.find(text)?.value?.let { add("日期 $it") }
                payments.single().category.takeIf { it.isNotEmpty() }?.let { add("类别 $it") }
            }
            payments.forEach { row ->
                val amount = BigDecimal.valueOf(row.cents, 2).toPlainString()
                add(row.label + " " + amount + " 元")
            }
        }
    }

    /** 单张收银条优先实付。带符号的微信、支付宝流水逐行保留，包括重叠截图中的同额行。 */
    fun receiptPayments(text: String, today: LocalDate = LocalDate.now()): List<ScannedPayment> {
        val normalized = Normalizer.normalize(text, Normalizer.Form.NFKC).replace('−', '-')
        if (unsafe.containsMatchIn(normalized)) return emptyList()
        val lines = normalized.lines().map(String::trim).filter { it.isNotBlank() && !privateLine.containsMatchIn(it) }
        val candidates = lines.mapIndexedNotNull { index, line -> payment(index, line) }
        val signed = candidates.filter { it.signed }
        val paid = candidates.filter { it.label in finalLabels }
        val totals = candidates.filter { it.label in setOf("合计", "应付", "总价") }
        val chosen = when {
            signed.size >= 2 -> signed
            paid.isNotEmpty() -> paid
            totals.isNotEmpty() -> listOf(totals.last())
            else -> candidates
        }
        val single = chosen.size == 1
        val name = if (single) lines.firstNotNullOfOrNull { storeName.matchEntire(it)?.groupValues?.get(1) } else null
        val dates = if (single) lines.mapNotNull { day(it, today) }.distinct().singleOrNull() else null
        val times = if (single) lines.mapNotNull(::clock).distinct().singleOrNull() else null
        return chosen.map { item ->
            val line = lines[item.index]
            // 列表时间一般紧跟商户行。相邻的另一笔交易不能借用其金额或时间。
            val next = lines.getOrNull(item.index + 1)?.takeIf { candidate ->
                !single && candidates.none { it.index == item.index + 1 } && time.containsMatchIn(candidate)
            }.orEmpty()
            val category = categories.entries.firstOrNull { it.key in if (single) normalized else line }?.value.orEmpty()
            val label = when (item.label) {
                "收款金额" -> "收款"
                in finalLabels -> "实付"
                else -> item.label
            }
            ScannedPayment(item.cents, label, category, item.name.ifBlank { name.orEmpty().trim() },
                day(line, today) ?: day(next, today) ?: dates, clock(line) ?: clock(next) ?: times)
        }
    }

    private data class Candidate(val index: Int, val cents: Long, val label: String, val signed: Boolean, val name: String)

    /** 避免把日期、钟点、订单号和汇总金额当成交易。多金额的歧义行交给用户裁剪。 */
    private fun payment(index: Int, raw: String): Candidate? {
        if (summary.containsMatchIn(raw)) return null
        val line = withoutTime(raw)
        val match = money.findAll(line).singleOrNull() ?: return null
        val (sign, units, fraction) = match.destructured
        val kind = total.find(line)?.value
        val signed = sign.isNotEmpty()
        if (!signed && kind == null && '¥' !in line && !line.endsWith("元") &&
            !(fraction.length == 2 && match.value.trim() == line.trim())) return null
        val value = units.replace(",", "").toLongOrNull() ?: return null
        if (value > 999999) return null
        val cents = value * 100 + fraction.padEnd(2, '0').toLong()
        if (cents == 0L) return null
        val label = when (sign) {
            "+" -> "收入"
            "-" -> "支出"
            else -> kind ?: "金额"
        }
        val prefix = line.substring(0, match.range.first).trim(' ', ':', '¥', '-')
        val name = prefix.takeIf { signed && merchant.matches(it) && !total.containsMatchIn(it) }.orEmpty()
        return Candidate(index, cents, label, signed, name)
    }

    private fun withoutTime(raw: String): String =
        time.replace(partialDay.replace(date.replace(raw, " "), " "), " ").trim()

    /** 缺少年份时采用最近出现的月日，跨年账单避免误记到未来。 */
    private fun day(line: String, today: LocalDate): LocalDate? = try {
        val full = date.find(line)
        val short = partialDay.find(line)
        when {
            full != null -> LocalDate.of(full.groupValues[1].toInt(), full.groupValues[2].toInt(), full.groupValues[3].toInt())
            short != null -> LocalDate.of(today.year, short.groupValues[1].toInt(), short.groupValues[2].toInt())
                .let { if (it > today) it.minusYears(1) else it }
            "昨天" in line -> today.minusDays(1)
            "今天" in line -> today
            else -> null
        }
    } catch (_: DateTimeException) { null }

    private fun clock(line: String): LocalTime? = time.find(line)?.groupValues?.let {
        LocalTime.of(it[1].toInt(), it[2].toInt(), it[3].toIntOrNull() ?: 0)
    }
}
