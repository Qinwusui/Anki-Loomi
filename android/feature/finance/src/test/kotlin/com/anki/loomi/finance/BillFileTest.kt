package com.anki.loomi.finance

import com.anki.loomi.model.codec
import java.io.ByteArrayOutputStream
import java.nio.charset.Charset
import java.time.ZoneId
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import org.junit.Assert.*
import org.junit.Test

/** 全部订单和商户均为合成数据。 */
class BillFileTest {
    private val zone = ZoneId.of("Asia/Shanghai")
    private val header = "交易时间,交易类型,交易对方,商品,收/支,金额(元),当前状态,交易单号"
    private fun read(csv: String) = readBills(csv.toByteArray(), zone)

    @Test fun quotedFieldsAndPrecisionSurviveWithoutRawOrderIds() {
        val csv = "\uFEFF微信支付账单明细\r\n$header\r\n" +
            "2026/3/7 8:01,商户消费,\"店,铺\"\"猫\n狗\",商品,支出,\"¥1,012.30\",支付成功,000TEST999\t\r\n" +
            "2026/3/7,餐饮,饭店,,收入,2,已收钱,100"
        val rows = read(csv)
        assertEquals("店,铺\"猫\n狗", rows.first().merchant)
        assertEquals(101230L, rows.first().amount)
        assertEquals("2026/3/7 8:01", rows.first().time)
        assertEquals(8 * 3600L + 60, rows.first().seconds - rows.last().seconds)
        assertEquals("微信", rows.first().source)
        assertEquals("income", rows.last().kind)
        assertTrue(rows.all { it.normal && !it.selected })
        assertFalse(codec.encodeToString(rows).contains("000TEST999"))
        assertEquals(64, rows.first().digest.length)
    }

    @Test fun alipayAndUnsettledTransactionsStayVisibleWithoutCountingThem() {
        val csv = "支付宝交易记录\n交易时间,交易分类,交易对方,收/支,金额（元）,交易状态,交易订单号\n" +
            listOf("交易成功", "交易失败", "交易关闭", "已退款", "交易成功", "交易成功", "等待付款").mapIndexed { i, status ->
                val type = listOf("交通", "餐饮", "家居", "餐饮", "转账", "退款", "消费")[i]
                "2026-03-07 08:01:09,$type,店,支出,11.08,$status,T$i"
            }.joinToString("\n")
        for (encoding in listOf("GB18030", "UTF-16", "UTF-8")) {
            val rows = readBills(csv.toByteArray(Charset.forName(encoding)), zone)
            assertEquals("支付宝", rows.first().source)
            assertEquals(7, rows.size)
            assertEquals(listOf("交通"), rows.filter { it.normal }.map { it.category })
            assertFalse(rows[1].selectable)
            assertFalse(rows[2].selectable)
        }
    }

    @Test fun oldAlipayExportsReportRefundsInASeparateColumn() {
        val old = "交易号,交易创建时间,类型,交易对方,金额（元）,收/支,交易状态,成功退款（元）\n" +
            "aa,2026-03-07 13:14,餐饮,店,55.00,支出,交易成功,3.00\n" +
            "bb,2026-03-07 13:14,交通,店,55.00,支出,交易成功,0.00"
        val rows = read(old)
        assertFalse(rows.first().normal)
        assertTrue(rows.first().status.contains("退款"))
        assertEquals("交通", rows.last().category)
        assertTrue(rows.last().normal)
    }

    @Test fun invalidRowsCannotBeSelectedAndEmptyOrDamagedFilesFailClosed() {
        for (bad in listOf("", header, "不是账单", "$header\n\"broken", "PK\u0003\u0004broken")) {
            assertThrows(IllegalArgumentException::class.java) { read(bad) }
        }
        val data = listOf("1e8", "-5", "1.001", "0", "1,00").joinToString("\n") {
            "2026-03-07,餐饮,店,,收入,\"$it\",支付成功,1"
        }
        assertFalse(read("$header\n$data\n2026-02-31,餐饮,店,,收入,1,支付成功,2").any { it.selectable })
    }

    @Test fun xlsxHandlesSharedStringsInlineStringsMissingCellsAndExcelTime() {
        val sheet = "<worksheet><sheetData><row>" + header.split(',').mapIndexed { i, value ->
            "<c r=\"${'A' + i}1\" t=\"inlineStr\"><is><t>$value</t></is></c>"
        }.joinToString("") + "</row><row><c r=\"A2\"><v>46023.5</v></c>" +
            "<c r=\"B2\" t=\"str\"><v>购物</v></c><c r=\"C2\" t=\"s\"><v>0</v></c>" +
            "<c r=\"E2\" t=\"str\"><v>支出</v></c><c r=\"F2\"><v>13.09</v></c>" +
            "<c r=\"G2\" t=\"str\"><v>支付成功</v></c></row></sheetData></worksheet>"
        val bytes = workbook(sheet)
        val row = readBills(bytes, zone).single()
        assertEquals("小&店", row.merchant)
        assertEquals(1309L, row.amount)
        assertEquals("2026-01-01 12:00:00", row.time)
        assertTrue(row.normal)
        assertThrows(IllegalArgumentException::class.java) {
            readBills(workbook("<!DOCTYPE x [<!ENTITY bad 'xx'>]>" + sheet), zone)
        }
    }

    @Test fun numericExcelDatesUseFormatPrecisionAndMatchTransactionsLaterThatDay() {
        val styles = """<styleSheet><numFmts>
            <numFmt numFmtId="165" formatCode="yyyy-mm-dd hh:mm"/>
            <numFmt numFmtId="166" formatCode="yyyy-mm-dd hh:mm:ss"/>
            </numFmts><cellXfs><xf numFmtId="0"/><xf numFmtId="14"/><xf numFmtId="165"/>
            <xf numFmtId="166"/></cellXfs></styleSheet>"""
        val heading = header.split(',').joinToString("") { "<c t=\"str\"><v>$it</v></c>" }
        val cells = listOf("46023", "46023.5", "46023.5", "46023").mapIndexed { i, serial ->
            val style = (i + 1) % 4
            val tail = listOf("餐饮", "店", "", "支出", "5.50", "支付成功", "order$i")
                .joinToString("") { "<c t=\"str\"><v>$it</v></c>" }
            "<row><c s=\"$style\"><v>$serial</v></c>$tail</row>"
        }.joinToString("")
        val book = workbook("<worksheet><sheetData><row>$heading</row>$cells</sheetData></worksheet>", styles)
        val rows = readBills(book, zone)
        assertEquals(listOf("2026-01-01", "2026-01-01 12:00", "2026-01-01 12:00:00", "2026-01-01"),
            rows.map { it.time })
        val review = reviewBills(rows, emptyList(), emptyList(), zone)
        assertFalse(review[1].match!!.exact)
        assertFalse(review[2].match!!.exact)
    }

    @Test fun excelFractionalSecondsStayOnOriginalDayAndPreferMatchingMillis() {
        val styles = """<styleSheet><numFmts><numFmt numFmtId="165" formatCode="yyyy-mm-dd hh:mm:ss.000"/>
            </numFmts><cellXfs><xf numFmtId="0"/><xf numFmtId="165"/></cellXfs></styleSheet>"""
        val heading = header.split(',').joinToString("") { "<c t=\"str\"><v>$it</v></c>" }
        val tail = listOf("餐饮", "店", "", "支出", "5.50", "支付成功")
            .joinToString("") { "<c t=\"str\"><v>$it</v></c>" }
        val cells = listOf("46023.99998958333", "46023.99999710648", "46023.99999710648", "46024")
            .joinToString("") { "<row><c s=\"1\"><v>$it</v></c>$tail</row>" }
        val book = workbook("<worksheet><sheetData><row>$heading</row>$cells</sheetData></worksheet>", styles)
        val rows = readBills(book, zone)
        assertEquals("2026-01-01 23:59:59.100", rows[0].time)
        assertEquals("2026-01-01 23:59:59.750", rows[1].time)
        assertEquals("2026-01-02 00:00:00.000", rows.last().time)
        val review = reviewBills(rows, emptyList(), emptyList(), zone)
        assertEquals("2026-01-01 23:59:59.750", review[2].match!!.time)
        assertNull(review.last().match)
        assertEquals(1767283199L, BillLine("one", 1L, 0, rows[1], "wallet").input().occurredAt)
    }

    private fun workbook(sheet: String, styles: String = ""): ByteArray {
        val bytes = ByteArrayOutputStream()
        ZipOutputStream(bytes).use { zip ->
            zip.putNextEntry(ZipEntry("xl/worksheets/sheet1.xml"))
            zip.write(sheet.toByteArray())
            if (styles.isNotEmpty()) {
                zip.putNextEntry(ZipEntry("xl/styles.xml"))
                zip.write(styles.toByteArray())
            }
            zip.putNextEntry(ZipEntry("xl/sharedStrings.xml"))
            zip.write("<sst><si><r><t>小&amp;</t></r><r><t>店</t></r></si></sst>".toByteArray())
        }
        return bytes.toByteArray()
    }
}
