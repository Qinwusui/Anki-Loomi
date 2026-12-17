package com.anki.loomi.sync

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

    private val money = Regex("""(?<![0-9.,])([0-9]{1,6}(?:\.[0-9]{1,2})?)(?![0-9.,])""")
    private val total = Regex("实付|合计|应付|金额|总价|收款|付款|支出|收入|支付")
    private val privateLine = Regex("账号|卡号|电话|手机|订单|流水|单号|地址|编号|验证码|收货|取件|密码|[0-9]{7,}|@")
    private val categories = mapOf("餐饮" to "餐饮", "午餐" to "餐饮", "晚餐" to "餐饮",
        "咖啡" to "餐饮", "地铁" to "交通", "公交" to "交通", "出租车" to "交通",
        "超市" to "购物", "商场" to "购物", "酒店" to "住宿")
    private val date = Regex("""(?<!\d)20\d{2}[-/.年](?:0?[1-9]|1[0-2])[-/.月](?:0?[1-9]|[12]\d|3[01])日?(?!\d)""")

    /** 只允许重新绘制已识别金额及通用类别，不复用原图像素或任意店名。 */
    fun receiptFields(text: String): List<String> {
        val normalized = Normalizer.normalize(text, Normalizer.Form.NFKC)
        if (unsafe.containsMatchIn(normalized)) return emptyList()
        val lines = normalized.lines().map { it.replace(" ", "") }.filterNot(privateLine::containsMatchIn)
        val amounts = lines.mapNotNull { line ->
            val kind = total.find(line)?.value
            if (kind == null && '¥' !in line && !line.endsWith("元") && !line.matches(Regex("""-?\d{1,6}\.\d{2}"""))) return@mapNotNull null
            if (date.containsMatchIn(line) || ':' in line && line.count { it == ':' } >= 2) return@mapNotNull null
            val value = money.findAll(line).singleOrNull()?.value ?: return@mapNotNull null
            if (value.toDouble() <= 0) return@mapNotNull null
            (kind ?: "金额") + " " + value + " 元"
        }.distinct().take(12)
        if (amounts.isEmpty()) return emptyList()
        return buildList {
            date.find(normalized)?.value?.let { add("日期 $it") }
            categories.entries.firstOrNull { it.key in normalized }?.value?.let { add("类别 $it") }
            addAll(amounts)
        }
    }
}
