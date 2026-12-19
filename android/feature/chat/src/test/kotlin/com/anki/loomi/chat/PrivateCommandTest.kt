package com.anki.loomi.chat

import com.anki.loomi.model.*
import java.time.Clock
import java.time.Instant
import java.time.ZoneId
import org.junit.Assert.*
import org.junit.Test

/** 固定换夏令时的日期，确保过滤按设备自然日计算。 */
class PrivateCommandTest {
    private val clock = Clock.fixed(Instant.parse("2026-03-08T19:20:00Z"), ZoneId.of("America/New_York"))
    private val accounts = listOf(BotAccount("x", "现金", "personal"), BotAccount("y", "日常", "shared"))
    private fun parse(raw: String): CommandPlan = requireNotNull(botInput(raw)).plan(clock, accounts, emptyList())

    @Test fun merchantAndLocalDayAreBounded(): Unit {
        val read = parse("／查账 今天 共同 星巴克") as CommandPlan.Query
        val query = requireNotNull(read.filter)
        assertEquals("星巴克", query.merchant)
        assertEquals("shared", query.scope)
        assertEquals(23 * 3600L, query.end - query.start)
        assertEquals("America/New_York", query.zone)
        val range = (parse("/查账 我的 2026-02-28 12:00:00-13:00:00 奶茶") as CommandPlan.Query).filter!!
        assertEquals("mine", range.scope)
        assertEquals(3600L, range.end - range.start)
        for (raw in listOf("今天 02:30-03:00", "2026-02-29", "昨天 24:01", "我的 共同", "上周 本周")) {
            assertTrue(raw, parse("/查账 $raw") is CommandPlan.Ask)
        }
    }

    @Test fun moneyScopesAndDecisionUseSameReview(): Unit {
        val bill = (parse("/记账 共同 早餐18.01元；个人 收入 退款5元") as CommandPlan.Stage).draft
        assertEquals(listOf("y","x"), bill.entries.map { it.accountId })
        assertEquals(listOf("expense","income"), bill.entries.map { it.type })
        assertEquals(listOf(1801L,500L), bill.entries.map { it.amountCents })
        for (text in listOf("-5元", "1e3", "2.000", "0元", "2026-02-29 米饭20", "早餐 5 晚餐", "早餐1元，午餐")) {
            assertTrue(text, parse("/记账 $text") is CommandPlan.Ask)
        }
        val choice = parse("/决定 周末去哪？徒步还是看展") as CommandPlan.Stage
        assertEquals(listOf("徒步", "看展"), choice.draft.options)
        assertEquals("周末去哪", choice.draft.title)
    }

    @Test fun restaurantWithKuaiKeepsNoteAndCurrentEpochSecond(): Unit {
        val entry = (parse("/记账 大米先生 18块") as CommandPlan.Stage).draft.entries.single()
        assertEquals("大米先生", entry.note)
        assertEquals(1800L, entry.amountCents)
        assertEquals("expense", entry.type)
        assertEquals(clock.instant().epochSecond, entry.occurredAt)
    }

    @Test fun salaryAccountDoesNotImplyIncome(): Unit {
        for (line in listOf("工资卡买菜 50元", "用工资账户支付 50元", "工资卡花了 50元", "工资卡 支出 50元")) {
            val entry = (parse("/记账 $line") as CommandPlan.Stage).draft.entries.single()
            assertEquals(line, "expense", entry.type)
        }
        for (line in listOf("工资到账 5000元", "收到工资 5000元", "工资卡收到工资 5000元", "工资 5000元")) {
            val entry = (parse("/记账 $line") as CommandPlan.Stage).draft.entries.single()
            assertEquals(line, "income", entry.type)
        }
    }

    @Test fun unclearSalaryDirectionStopsBatch(): Unit {
        for (line in listOf("工资卡 50元", "工资账户 50元", "工资卡到账后买菜 50元", "工资到账 付款 50元")) {
            assertTrue(line, parse("/记账 早餐 10元，$line") is CommandPlan.Ask)
        }
    }

    @Test fun merchantBeforeOrAfterTimeKeepsExactRange(): Unit {
        val range = (parse("/查账 今天 商户：大米先生 09:00-12:00") as CommandPlan.Query).filter!!
        assertEquals("大米先生", range.merchant)
        assertEquals(Instant.parse("2026-03-08T13:00:00Z").epochSecond, range.start)
        assertEquals(Instant.parse("2026-03-08T16:00:00Z").epochSecond, range.end)
        assertEquals(range, (parse("/查账 今天 09:00-12:00 商户：大米先生") as CommandPlan.Query).filter)
        val second = (parse("/查账 商户：我的 今天咖啡 昨天 09:10:15") as CommandPlan.Query).filter!!
        assertEquals("我的 今天咖啡", second.merchant)
        assertEquals("all", second.scope)
        assertEquals(Instant.parse("2026-03-07T14:10:15Z").epochSecond, second.start)
        assertEquals(1L, second.end - second.start)
        val week = (parse("/查账 共同 商户：咖啡 上周") as CommandPlan.Query).filter!!
        assertEquals("咖啡", week.merchant)
        assertEquals("shared", week.scope)
        assertEquals(7 * 86400L, week.end - week.start)
    }

    @Test fun merchantDoesNotHideConflictingDatesOrClocks(): Unit {
        for (text in listOf("今天 商户：咖啡 09:00 或 10:00", "今天 商户：咖啡 昨天", "商户：咖啡 今天或昨天",
            "今天 商户：咖啡 02:30", "昨天 商户：咖啡 24:01", "今天 商户：咖啡 9:0-12:00",
            "商户：咖啡 09:00 10:00", "商户：咖啡 本周 09:00", "今天 商户：09:00-12:00",
            "今天 09:00- 商户：咖啡 10:00", "商户：咖啡09:00或10:00")) {
            assertTrue(text, parse("/查账 $text") is CommandPlan.Ask)
        }
    }

    /** 商品的首字与买方称谓重叠时，工资卡消费仍应保留购买动作和原备注。 */
    @Test fun salaryCardPurchasesKeepBuyVerb(): Unit {
        for (note in listOf("工资卡买手机", "工资卡买家具", "工资卡买主机", "工资卡买方糖")) {
            val plan = parse("/记账 ${note}50元")
            assertTrue(note, plan is CommandPlan.Stage)
            val entry = (plan as CommandPlan.Stage).draft.entries.single()
            assertEquals(note, "expense", entry.type)
            assertEquals(note, entry.note)
        }
    }

    /** 同一笔收款后又买东西必须追问，不能因出现买方称谓而遗漏后面的支出。 */
    @Test fun purchasesAfterReceiptsStopTheWholeBatch(): Unit {
        assertTrue(parse("/记账 收到工资后买家具50元") is CommandPlan.Ask)
        for (line in listOf("工资到账后买手机", "收到买家付款后买手机壳", "收到买手货款后买家电")) {
            assertTrue(line, parse("/记账 早餐10元，${line}50元") is CommandPlan.Ask)
        }
    }

    @Test fun buyerNounsAreNotPurchases(): Unit {
        for (line in listOf("收到买家货款 50元", "收款 买方尾款 50元", "收到买主定金 50元",
            "买受人货款到账 50元", "收到买家付款 50元", "收到买方支付的定金 50元",
            "收到买手的货款 50元", "买家货款到账 50元")) {
            val entry = (parse("/记账 $line") as CommandPlan.Stage).draft.entries.single()
            assertEquals(line, "income", entry.type)
            assertEquals(line, 5000L, entry.amountCents)
        }
        for (line in listOf("收到买家货款后买菜 50元", "收到买家付款 支出 50元", "工资卡到账后买菜 50元")) {
            assertTrue(line, parse("/记账 $line") is CommandPlan.Ask)
        }
    }

    @Test fun punctuationAfterMerchantDateOrTimeDoesNotChangeFilter(): Unit {
        val yesterday = (parse("/查账 昨天 大米先生") as CommandPlan.Query).filter!!
        for (ending in listOf("？", "?", "！", "!", "。", ".", "……", "？！", " ？ ", "，", "；")) {
            val text = "/查账 商户：大米先生 昨天$ending"
            assertEquals(text, yesterday, (parse(text) as CommandPlan.Query).filter)
        }
        for (date in listOf("昨天", "上周", "2026-02-28", "昨天 09:00-12:00", "今天 09:10:15")) {
            val expected = (parse("/查账 $date 大米先生") as CommandPlan.Query).filter
            for (text in listOf("/查账 商户：大米先生 $date！", "/查账 $date 商户：大米先生？",
                "/查账 商户：大米先生，$date。", "/查账 $date 大米先生！")) {
                assertEquals(text, expected, (parse(text) as CommandPlan.Query).filter)
            }
        }
    }

    @Test fun punctuationCannotHideConflictingDatesOrTimes(): Unit {
        for (text in listOf("今天 商户：咖啡 昨天？", "商户：咖啡 昨天、今天？", "商户：咖啡 昨天，还是今天？",
            "商户：咖啡 昨天上午？", "商户：咖啡 2026-02-29！", "商户：咖啡 昨天 09:00 或 10:00？",
            "商户：咖啡 今天 09:00？10:00！", "商户：咖啡 今天 02:30！", "商户：咖啡 09:00-？")) {
            assertTrue(text, parse("/查账 $text") is CommandPlan.Ask)
        }
    }

    @Test fun formsAreLocalAndReminderIsExplicit(): Unit {
        val shop = parse("/购物 牛奶 2瓶") as CommandPlan.Edit
        assertEquals(CommandForm.Product("牛奶","2","瓶"), shop.form)
        assertEquals(CommandForm.Budget("12.30",true), (parse("/预算 共同 12.30") as CommandPlan.Edit).form)
        val reminder = (parse("/提醒 明天 09:00 浇花") as CommandPlan.Edit).form as CommandForm.Calendar
        assertEquals("2026-03-09", reminder.plan.date)
        assertEquals("09:00", reminder.plan.start)
        assertTrue(reminder.reminder)
        val date = (parse("/约会 后天 18:00 看展") as CommandPlan.Edit).form as CommandForm.Calendar
        assertFalse(date.reminder)
        assertTrue(date.plan.title.contains("看展"))
        assertTrue(parse("/日程 今天 18:00-20:00 吃饭") is CommandPlan.Edit)
        assertEquals(CommandPlan.Memory("海边"), parse("/回忆 海边"))
    }

    /** 恢复旧查询词，并把问题中的角色和语气词从商户过滤条件里移除。 */
    @Test fun conversationalQuestionsAreNotMerchantNames(): Unit {
        for (text in listOf("/问 我们本周共同账本花了多少", "＠小账 我们这周共同账户花了多少钱？",
            "/查账 我们本周共同账本花了多少", "/问 请问我们本周的共同账本支出多少呢")) {
            val query = (parse(text) as CommandPlan.Query).filter!!
            assertEquals(text, "shared", query.scope)
            assertEquals(text, "", query.merchant)
        }
        for (word in listOf("总收入", "支出明细", "消费记录", "记了多少", "账目", "花了几块", "账本统计")) {
            val query = (parse("/问 $word") as CommandPlan.Query).filter!!
            assertEquals(word, "", query.merchant)
        }
        for (word in listOf("恋爱天数","恋爱几天","谈了多久","相爱多久","恋爱多久","上次的决定","以前的决定","确认的决定")) {
            assertEquals(word, CommandPlan.Query(), parse("/问 $word"))
        }
        val query = (parse("/问 我们今天在星巴克花了多少钱？") as CommandPlan.Query).filter!!
        assertEquals("星巴克", query.merchant)
        assertEquals("我们咖啡", (parse("/查账 今天 商户：我们咖啡") as CommandPlan.Query).filter!!.merchant)
        val literal = (parse("/查账 今天 商户：我的咖啡") as CommandPlan.Query).filter!!
        assertEquals("我的咖啡", literal.merchant)
        assertEquals("all", literal.scope)
        assertEquals("星巴克", (parse("@小账 查账 今天 星巴克") as CommandPlan.Query).filter!!.merchant)
        assertTrue(parse("/问 我们本周咖啡还是茶花了多少") is CommandPlan.Ask)
        assertTrue(parse("/查账 今天 09:00到明天10:00") is CommandPlan.Ask)
    }

    /** 单行时间或方向冲突，整批必须追问，不能把工资记成支出。 */
    @Test fun conflictingDateAndDirectionStopWholeBatch(): Unit {
        for (line in listOf("昨天 今天 咖啡 15元", "09:00 10:00 咖啡 15元",
            "支出 收入 13元", "工资到账 支出 5000元", "收到 花了 10元")) {
            assertTrue(line, parse("/记账 早餐10元，$line") is CommandPlan.Ask)
        }
        val draft = (parse("/记账 工资到账 5000元，收到 红包30元，午饭10元") as CommandPlan.Stage).draft
        assertEquals(listOf("income","income","expense"), draft.entries.map { it.type })
    }

    /** 只把明确范围当作起止时间，跨午夜校验次日，夏令时重叠和跳时不自动决定。 */
    @Test fun ambiguousTimesAndDaylightSavingAreQuestions(): Unit {
        for (raw in listOf("/提醒 明天 09:00 或 10:00 取件", "/日程 周一 09:00 10:00 会议",
            "/查账 明天 09:00 或 10:00 咖啡", "/查账 今天 01:00-02:30 咖啡",
            "/日程 今天 01:00-02:30 开车", "/约会 昨天 22:00-02:30 夜游",
            "/日程 2026-11-01 00:15-01:30 会议", "/查账 2026-11-01 00:15-01:30 会议")) {
            assertTrue(raw, parse(raw) is CommandPlan.Ask)
        }
        val valid = parse("/日程 明天 09:00 到 10:00 取件") as CommandPlan.Edit
        assertEquals("取件", (valid.form as CommandForm.Calendar).plan.title)
    }
}
