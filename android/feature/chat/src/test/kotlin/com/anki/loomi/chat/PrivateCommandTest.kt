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
}
