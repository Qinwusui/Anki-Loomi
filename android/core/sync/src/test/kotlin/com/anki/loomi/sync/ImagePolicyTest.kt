package com.anki.loomi.sync

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

/** 图片传给云端前的白名单、失效条件和票据重绘字段。 */
class ImagePolicyTest {
    @Test
    fun chatEmitsOnlyKnownTags(): Unit {
        assertEquals(listOf("咖啡", "生日"), ImagePolicy.tags(
            listOf("Coffee" to .92f, "unknown" to 1f, "Cat" to .4f),
            "生日快乐，私密姓名 13800000000", false))
        assertTrue(ImagePolicy.tags(listOf("Sunset" to .99f), "病历", false).isEmpty())
        assertTrue(ImagePolicy.tags(emptyList(), "账号地址", false).isEmpty())
    }

    @Test
    fun albumRejectsUncertainOrSensitiveScenes(): Unit {
        assertTrue(ImagePolicy.tags(listOf("Garden" to .86f), "咖啡", true).isEmpty())
        assertTrue(ImagePolicy.tags(listOf("Garden" to .98f, "Person" to .40f), "", true).isEmpty())
        assertTrue(ImagePolicy.tags(listOf("Document" to .95f), "登机", true).isEmpty())
        assertEquals(listOf("花园"), ImagePolicy.tags(listOf("Garden" to .93f), "店铺地址", true))
    }

    @Test
    fun receiptOnlyRendersApprovedFields(): Unit {
        val fields = ImagePolicy.receiptFields("2026年12月15日\n午餐\n订单号 1234567890\n卡号 1234\n实付 ￥38.90\n电话 13800000000\n地址 88 号\n收货人 张三")
        assertEquals(listOf("日期 2026年12月15日", "类别 餐饮", "实付 38.90 元"), fields)
        assertTrue(ImagePolicy.receiptFields("身份证 12345\n实付￥58.00").isEmpty())
        assertTrue(ImagePolicy.receiptFields("实付 20 与 50 元").isEmpty())
        assertTrue(ImagePolicy.receiptFields("账号：12345678\n验证码：123456").isEmpty())
        assertTrue(ImagePolicy.receiptFields("金额 123456789 元").isEmpty())
    }

    /** 收银小票只记实际支付，优惠、商品和应付金额不重复入账。 */
    @Test fun receiptKeepsOnlyFinalPayment(): Unit {
        val lines = ImagePolicy.receiptFields("米饭 3.00元\n套餐 20元\n合计 23.00\n优惠 5元\n实付 ￥18.00")
        assertEquals(listOf("实付 18.00 元"), lines)
    }

    /** 同额交易分别保留，超过上限也必须交由调用方提示分批。 */
    @Test fun listKeepsRepeatedAmountsAndDirection(): Unit {
        val fields = ImagePolicy.receiptFields("微信支付账单\n大米先生 -18.00\n地铁 -3.00\n大米先生 -18.00\n退款 +3.00")
        assertEquals(2, fields.count { it == "支出 18.00 元" })
        assertTrue("收入 3.00 元" in fields)
        assertTrue(fields.none { "大米先生" in it })
        assertEquals(21, ImagePolicy.receiptFields(List(21) { "-19.00" }.joinToString("\n")).size)
    }

    /** 明细与时刻只留在本机。金额相同的两行不能互借时间。 */
    @Test fun paymentsKeepLocalMetadata(): Unit {
        val text = "大米先生 -18.00\n2026-12-17 12:05:06\n书店 -18.00\n2026-12-16 19:26\n卡号 123456789012"
        val rows = ImagePolicy.receiptPayments(text)
        assertEquals(listOf("大米先生", "书店"), rows.map { it.merchant })
        assertEquals(listOf("12:05:06", "19:26"), rows.map { it.clock.toString() })
        assertEquals(listOf("2026-12-17", "2026-12-16"), rows.map { it.date.toString() })
        assertEquals(listOf("支出 18.00 元", "支出 18.00 元"), ImagePolicy.receiptFields(text))
    }

    /** 不把账单页的统计金额、日期或订单号当作消费。 */
    @Test fun ignoresTotalsAndSensitiveRows(): Unit {
        val rows = ImagePolicy.receiptPayments("本月支出 ¥82.00\n订单号 123456\n12月15日 15:31\n地铁 -¥2.00\n超市 -1,088.99")
        assertEquals(listOf(200L, 108899L), rows.map { it.cents })
    }

    /** 20 笔明细完整保留，并满足现有服务端 JPEG 尺寸白名单。 */
    @Test fun summaryFitsServerBounds(): Unit {
        for (count in 1..20) {
            val height = ImagePolicy.summaryHeight(count)
            assertTrue(height in 150..1060 && (height - 80) % 70 == 0)
        }
    }
}
