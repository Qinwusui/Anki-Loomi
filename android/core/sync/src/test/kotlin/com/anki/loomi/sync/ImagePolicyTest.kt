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
}
