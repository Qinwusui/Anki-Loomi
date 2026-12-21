package com.anki.loomi.chat

import com.anki.loomi.model.*
import java.time.Clock
import java.time.DateTimeException
import java.time.LocalDate
import java.time.LocalTime
import java.time.ZonedDateTime

/** 未知输入停在追问页。只有 Stage、Query 需要提交私有接口。 */
internal sealed interface CommandPlan {
    data class Stage(val draft: BotDraft) : CommandPlan
    data class Query(val filter: LedgerFilter? = null) : CommandPlan
    data class Edit(val form: CommandForm) : CommandPlan
    data class Memory(val keyword: String) : CommandPlan
    data class Ask(val hint: String) : CommandPlan
}

private val dayToken = Regex("""\d{4}-\d{2}-\d{2}|今天|昨天|前天|明天|后天|周[一二三四五六日天]""")
private val periodToken = Regex("""上个月|这个月|本月|上月|上周|这周|本周|今年|去年""")
private val timeToken = Regex("""(?<!\d)\d{1,2}:\d{2}(?::\d{2})?(?!\d)""")
private val accountToken = Regex("""(共同|公共|我的|个人|伴侣|对方)(?:账户|账本|账)?""")
// 旧问答的固定查询词只走私有确定性读取，不需要模型接管。
private val relationshipQuery = Regex(
    "上次的?决定|决定历史|决定了什么|最终选择|确认的决定|以前的决定|决定过|已选|" +
        "相恋(日|多久|几天|多少天)|相爱多久|谈了多久|恋爱(天数|几天|多久|多少天)|" +
        "在一起(多久|多少年|几天|第几天|多少天|多长|了多久)|纪念日|周年|下次见面|心愿|愿望清单"
)
private val merchantMarker = Regex("""商户(?:\s*:\s*|\s+)""")
// 只有与店名分开的日期或时刻才开始新的条件，保留“我的 今天咖啡”一类完整店名。
private val clockHint = Regex("""\d+[:点]""")
private val merchantSuffix = Regex(
    """(?:\s+|[，,]\s*)(?:(?:$dayToken|$periodToken)""" +
        """(?=$|\s|\p{P}|或|还是|至|到|\d|上午|下午|早上|晚上|中午|凌晨|傍晚|呢|吗|呀|啊)|$clockHint)"""
)
private val ledgerQuery = Regex(
    "查账|余额|花了多少|花费多少|收入多少|支出多少|消费多少|记了多少|记了几笔|花了几块|" +
        "账单统计|账本统计|账单|账本|账目|收支|总收入|总支出|开销|支出明细|消费记录"
)
private val incoming = Regex("收入|收款|收到|到账")
// 仅在明确的款项或收款短语中忽略买方称谓，避免吞掉“买手机”“买家具”的购买动作。
private const val buyerNoun = """买(?:家|方|主|手|受人)\s*(?:的\s*)?"""
private val buyerPhrase = Regex("""收到\s*$buyerNoun(?:付款|支付)|$buyerNoun(?:货款|尾款|定金|订金|款项)""")
private val outgoing = Regex("支出|付款|支付|付了|花了|消费了?|买")
private val rangeSeparator = Regex("""\s*[-至到~～]\s*""")
private val money = Regex("""(.*?)(?:付了|花了|消费了)?\s*[¥￥]?\s*([0-9]{1,9}(?:\.[0-9]{1,2})?)\s*(?:元|块)?""")
private val decision = Regex("""(.+?)[：:？?](.+)""")
private val product = Regex("""(.+?)\s+(\d+(?:\.\d{1,3})?)\s*([^\d\s.]+)""")

/** 日期按设备当前时区，单独星期取最近一次含今天。 */
private fun ZonedDateTime.day(token: String): LocalDate {
    val today = toLocalDate()
    return when (token) {
        "", "今天" -> today
        "昨天" -> today.minusDays(1)
        "前天" -> today.minusDays(2)
        "明天" -> today.plusDays(1)
        "后天" -> today.plusDays(2)
        else -> if (token.startsWith("周")) {
            val weekDay = "一二三四五六日".indexOf(token.replace('天','日').last()) + 1
            today.plusDays((weekDay - dayOfWeek.value + 7L) % 7)
        } else LocalDate.parse(token)
    }
}

private fun String.clockTime(): LocalTime = LocalTime.parse(if (indexOf(':') == 1) "0$this" else this)

/** 缺口或重叠时间由本人指定，不自动修正。 */
private fun ZonedDateTime.stamp(day: LocalDate, time: LocalTime): Long {
    val local = day.atTime(time)
    val offset = zone.rules.getValidOffsets(local).singleOrNull() ?: throw DateTimeException("ambiguous")
    return local.toEpochSecond(offset)
}

/** 按词元选择任务，金额、时间和候选项无歧义后才进入核对。 */
internal fun BotInput.plan(clock: Clock, accounts: List<BotAccount>, scans: List<ReceiptScan>): CommandPlan {
    if (text.length > 1800) return CommandPlan.Ask("请缩短到 1800 字以内，或拆分处理")
    val now = ZonedDateTime.now(clock)
    val content = body.replace('：', ':').trim()
    val intent = when {
        scans.isNotEmpty() -> BotCommand.Ledger
        command != null && command != BotCommand.Ask -> command
        ledgerQuery.containsMatchIn(content) -> BotCommand.Query
        relationshipQuery.containsMatchIn(content) -> BotCommand.Ask
        recipient == BotIdentity.Xuan || content.startsWith("发起决定") -> BotCommand.Decide
        recipient == BotIdentity.Zhang || Regex("^(记账|记一笔|帮我记|记个账)").containsMatchIn(content) -> BotCommand.Ledger
        else -> BotCommand.entries.firstOrNull { it.page == null && content.startsWith(it.label + " ") }
    }
    val value = if (command != intent && intent != null) content.removePrefix(intent.label).trim() else content
    val fallback = CommandPlan.Ask(intent?.let { "请核对" + it.label + "内容，例如「" + it.hint + "」" }
        ?: "请说明想查什么或做什么。可从助手面板选择，或修改后再试。")
    return try {
        when (intent) {
            BotCommand.Query -> now.query(value, direct = command == BotCommand.Query || content.startsWith("查账 "))
            BotCommand.Ledger -> now.entries(value, accounts, scans)
            BotCommand.Decide -> choice(value.removePrefix("发起决定"))
            BotCommand.Memory -> CommandPlan.Memory(value)
            BotCommand.Reminder, BotCommand.Schedule, BotCommand.Date -> now.event(value, intent)
            BotCommand.Shopping -> purchase(value)
            BotCommand.Budget -> budget(value)
            BotCommand.Ask, BotCommand.Together -> CommandPlan.Query()
            BotCommand.Suggest, BotCommand.Profiles, BotCommand.Help, BotCommand.Weekly, null -> null
        } ?: fallback
    } catch (_: DateTimeException) {
        CommandPlan.Ask("日期或时间不明确，请用 2026-12-20 09:00 这样的本地时间重试")
    }
}

/** 多笔整批核对，不截取第一笔。 */
private fun ZonedDateTime.entries(value: String, accounts: List<BotAccount>, scans: List<ReceiptScan>): CommandPlan? {
    val empty = BotDraft("", 0, BotKind.Ledger)
    if (scans.isNotEmpty()) {
        val rows = scans.flatMap { it.payments }
        if (rows.isEmpty()) return CommandPlan.Ask("没有读到可靠金额，请清空票据后手填或重新扫描")
        return CommandPlan.Stage(empty.withPayments(rows, accounts, toEpochSecond()))
    }
    val lines = value.replace(Regex("""[，,]\s*记入"""), " 记入").split(Regex("""[，,、;；\n]"""))
    if (lines.size !in 1..12) return CommandPlan.Ask("每批最多 12 笔，请分批核对")
    val items = lines.map { line ->
        val pool = accountToken.find(line)?.groupValues?.get(1)
        if (pool in listOf("对方", "伴侣") || accountToken.findAll(line).count() > 1) return null
        val allowed = when (pool) {
            "共同", "公共" -> accounts.filter { it.poolType == "shared" }
            "我的", "个人" -> accounts.filter { it.poolType == "personal" }
            else -> accounts
        }
        val cleaned = line.replace(accountToken, "").replace("记入", "").trim()
        if (dayToken.findAll(cleaned).count() > 1 || timeToken.findAll(cleaned).count() > 1 ||
            periodToken.containsMatchIn(cleaned)) return null
        val date = dayToken.find(cleaned)?.value.orEmpty()
        val time = timeToken.find(cleaned)?.value
        val stamp = stamp(day(date), time?.clockTime() ?: toLocalTime())
        val remainder = cleaned.replaceFirst(dayToken, "").replaceFirst(timeToken, "").trim()
        val (label, amount) = money.matchEntire(remainder)?.destructured ?: return null
        val cents = amount.botCents()?.takeIf { it <= 99_999_999_999L } ?: return null
        if (label.any { it.isDigit() || it in ".+-−:元块" } || "转账" in label ||
            (lines.size > 1 && label.isBlank())) return null
        // 先检查完整描述，金额前的“花了”等词随后会从商户字段中移除。
        // “工资”单列可记收入，工资卡或工资账户只是描述，方向要看收付动作。
        val income = label.trim() == "工资" || incoming.containsMatchIn(remainder)
        val expense = outgoing.containsMatchIn(remainder.replace(buyerPhrase, " "))
        if (income && expense) return null
        if (!income && !expense && "工资" in label) return null
        val note = label.replace(Regex("收入|支出|收款"), "").trim()
        if (note.length > 200 || stamp !in 1..toEpochSecond()+86400) return null
        BotEntry(allowed.singleOrNull()?.id.orEmpty(), cents, if (income) "income" else "expense", "其他", note, stamp)
    }
    return CommandPlan.Stage(empty.copy(entries = items))
}

/** 标题与候选项必须能分开，重复项不自动合并。 */
private fun choice(value: String): CommandPlan? {
    val (title, options) = decision.matchEntire(value)?.destructured ?: return null
    val draft = BotDraft("", 0, BotKind.Decision, title = title.trim(),
        options = options.split(Regex("""还是|[、,，;；/\n]""")).map(String::trim))
    return if (draft.validForConfirm(emptySet())) CommandPlan.Stage(draft) else null
}

/** 必须是两个相邻时刻组成的明确范围，不能把“或”、空格及标题内容解释为分隔符。 */
private fun String.withoutClockRange(): String? {
    val tokens = timeToken.findAll(this).toList()
    if (tokens.size != 2) return null
    val (first, last) = tokens
    val separator = substring(first.range.last + 1, last.range.first)
    if (!rangeSeparator.matches(separator)) return null
    return removeRange(first.range.first..last.range.last)
}

/** 只有明确指定商户或问句中“在…花了多少”一类词组才作为口语商户条件。
 * 未知残词改为追问，避免查出误导性的零笔。直接查账仍接受任意商户名。 */
private fun String.queryMerchant(direct: Boolean): String? {
    val text = trim()
    if (direct && !ledgerQuery.containsMatchIn(text)) return text
    val rest = text.replace(ledgerQuery, "").trim()
        .replace(Regex("""^(?:请问|帮我查一下|帮我查|请查|我们俩|我们|咱们|我|的|一共|总共|累计|\s)+"""), "")
        .replace(Regex("""(?:多少钱|多少|钱|呢|了|吗|呀|啊|的|\s)+$"""), "")
    if (rest.isEmpty()) return ""
    if (rest.startsWith("在") && rest.length > 1) return rest.drop(1).trim()
    return null
}

/** 常用自然周期、单日、精确时间段。缺省查本月，单独时间段按今天。 */
private fun ZonedDateTime.query(raw: String, direct: Boolean): CommandPlan? {
    // 先处理句末标点，以免“昨天？”被当成店名。句中的分隔符保留给日期和时段校验。
    val input = raw.trimEnd { it.isWhitespace() || it in "，,。.!！?？…;；" }
    if (input.isEmpty() && raw.isNotBlank()) return null
    // 显式商户名按字面使用，避免把店名里的“我的”、日期或账本关键词当条件。
    val (value, literal) = merchantMarker.find(input)?.let {
        val tail = input.substring(it.range.last + 1).trim()
        val split = merchantSuffix.find(tail)?.range?.first ?: tail.length
        val name = tail.take(split)
        if (name.length !in 1..80 || clockHint.containsMatchIn(name)) return null
        // 两侧的时刻不能跨商户名拼成范围。后缀保留原分隔词，交给同一套歧义检查。
        val before = input.take(it.range.first)
        val after = tail.drop(split).trimStart('，', ',')
        if (timeToken.containsMatchIn(before) && timeToken.containsMatchIn(after)) return null
        (before + after) to name
    } ?: (input to null)
    val periods = periodToken.findAll(value).toList()
    val days = dayToken.findAll(value).toList()
    val times = timeToken.findAll(value).map { it.value }.toList()
    val pools = accountToken.findAll(value).toList()
    if (days.size + periods.size > 1 || pools.size > 1 || times.size > 2 ||
        periods.isNotEmpty() && times.isNotEmpty()) return null
    val scope = when (pools.firstOrNull()?.groupValues?.get(1)) {
        "共同", "公共" -> "shared"
        "我的" -> "mine"
        "个人" -> "personal"
        "对方", "伴侣" -> "partner"
        else -> "all"
    }
    val today = toLocalDate()
    val month = today.withDayOfMonth(1)
    val monday = today.minusDays(dayOfWeek.value-1L)
    val year = today.withDayOfYear(1)
    val (first, after) = when (periods.firstOrNull()?.value) {
        "上周" -> monday.minusWeeks(1) to monday
        "本周", "这周" -> monday to today.plusDays(1)
        "上月", "上个月" -> month.minusMonths(1) to month
        "今年" -> year to today.plusDays(1)
        "去年" -> year.minusYears(1) to year
        else -> if (days.isEmpty() && times.isEmpty()) month to today.plusDays(1) else {
            val date = day(days.firstOrNull()?.value.orEmpty())
            date to date.plusDays(1)
        }
    }
    val start = if (times.isEmpty()) first.atStartOfDay(zone).toEpochSecond() else stamp(first, times.first().clockTime())
    val end = when (times.size) {
        0 -> after.atStartOfDay(zone).toEpochSecond()
        1 -> start + if (times.single().count { it == ':' } == 2) 1 else 60
        else -> stamp(first, times.last().clockTime())
    }
    if (start <= 0 || end <= start) return null
    val withoutTimes = if (times.size == 2) value.withoutClockRange() ?: return null else value.replace(timeToken, "")
    val rest = withoutTimes.replace(dayToken, "").replace(periodToken, "").replace(accountToken, "")
    val merchant = rest.queryMerchant(direct) ?: return null
    if (merchant.length > 80 || merchant.any { it in ":/" } || literal != null && merchant.isNotEmpty() ||
        Regex("""\d+(?:-|月|日|点|年)|最近|上星期|本季度|还是|或者""").containsMatchIn(merchant)) return null
    return CommandPlan.Query(LedgerFilter(start, end, literal ?: merchant, scope, zone.id))
}

/** 日程和约会先填入私人日历。提醒由本人再核对提前分钟。 */
private fun ZonedDateTime.event(value: String, command: BotCommand): CommandPlan? {
    val days = dayToken.findAll(value).toList()
    val times = timeToken.findAll(value).map { it.value }.toList()
    if (days.size != 1 || times.size !in 1..2 || times.any { it.count { c -> c == ':' } != 1 }) return null
    val date = day(days.single().value)
    val begin = times.first().clockTime()
    val finish = times.getOrNull(1)?.clockTime() ?: begin.plusHours(1)
    stamp(date, begin)
    stamp(if (finish <= begin) date.plusDays(1) else date, finish)
    val withoutTimes = if (times.size == 2) value.withoutClockRange() ?: return null else value.replace(timeToken, "")
    val title = withoutTimes.replace(dayToken, "").trim()
    if (title.isBlank()) return null
    val plan = Plan(if (command == BotCommand.Date) "约会 · $title" else title, date.toString(), begin.toString(), finish.toString(), zone.id)
    return if (plan.valid()) CommandPlan.Edit(CommandForm.Calendar(plan, command == BotCommand.Reminder)) else null
}

private fun purchase(value: String): CommandPlan? {
    if (value.isBlank() || value.length > 80) return null
    val match = product.matchEntire(value)
    val form = if (match == null) CommandForm.Product(value) else {
        val (name, quantity, unit) = match.destructured
        CommandForm.Product(name, quantity, unit)
    }
    return CommandPlan.Edit(form)
}

private fun budget(value: String): CommandPlan? {
    val pools = accountToken.findAll(value).toList()
    if (pools.size > 1) return null
    val shared = when (pools.firstOrNull()?.groupValues?.get(1)) {
        "共同", "公共" -> true
        "个人", "我的" -> false
        null -> null
        else -> return null
    }
    val amount = value.replace(accountToken, "").trim().removeSuffix("元").trim()
    val total = if (amount.isEmpty()) "" else amount.botCents()?.botMoney() ?: return null
    return CommandPlan.Edit(CommandForm.Budget(total, shared))
}
