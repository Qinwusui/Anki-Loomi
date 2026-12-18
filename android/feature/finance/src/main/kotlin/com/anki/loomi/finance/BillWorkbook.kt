package com.anki.loomi.finance

import java.io.IOException
import java.io.StringReader
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.zip.ZipInputStream
import javax.xml.parsers.SAXParserFactory
import kotlin.math.roundToLong
import org.xml.sax.Attributes
import org.xml.sax.InputSource
import org.xml.sax.SAXException
import org.xml.sax.helpers.DefaultHandler

private val sheetName = Regex("""xl/worksheets/sheet\d+\.xml""")
private val excelStamp = DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm:ss")

/** 仅解析 Open XML 表数据，不展开到磁盘。限制全部条目的累计解压大小。 */
internal fun excelRows(bytes: ByteArray): List<List<List<String>>> = try {
    val parts = mutableMapOf<String, ByteArray>()
    ZipInputStream(bytes.inputStream()).use { zip ->
        var remaining = 16 * 1024 * 1024
        var entries = 0
        while (true) {
            val path = zip.nextEntry?.name ?: break
            require(++entries <= 256)
            val contents = zip.limitedBytes(remaining)
            remaining -= contents.size
            if (sheetName.matches(path) || path == "xl/sharedStrings.xml" || path == "xl/workbook.xml") {
                require(parts.put(path, contents) == null)
            }
        }
    }
    val reader = WorkbookReader()
    parts["xl/workbook.xml"]?.let { reader.parse(it) }
    parts["xl/sharedStrings.xml"]?.let { reader.parse(it) }
    val sheets = mutableListOf<List<List<String>>>()
    for ((name, content) in parts) {
        if (!sheetName.matches(name)) continue
        reader.parse(content)
        sheets += reader.rows
        reader.rows = mutableListOf()
    }
    require(sheets.isNotEmpty())
    sheets
} catch (_: IOException) {
    throw IllegalArgumentException()
} catch (_: SAXException) {
    throw IllegalArgumentException()
}

/** SAX 按单元格读取，拒绝外部实体、公式、超长文本及异常稀疏坐标。 */
private class WorkbookReader : DefaultHandler() {
    var rows = mutableListOf<List<String>>()
    private val strings = mutableListOf<String>()
    private var columns = mutableListOf<String>()
    private val value = StringBuilder()
    private var capturing = false
    private var type = ""
    private var dateColumn = -1
    private var epoch = LocalDate.of(1899, 12, 30)
    private var cells = 0
    private var rowCount = 0

    /** 统一按严格 UTF-8 解码后再交给 XML 解析器，避免编码声明绕过 DTD 检查。 */
    fun parse(bytes: ByteArray): Unit {
        val xml = bytes.decodeToString(throwOnInvalidSequence = true).removePrefix("\uFEFF")
        require("<!DOCTYPE" !in xml && "<!ENTITY" !in xml)
        val parser = SAXParserFactory.newInstance().apply { isNamespaceAware = true }.newSAXParser()
        StringReader(xml).use { parser.parse(InputSource(it), this) }
    }

    override fun resolveEntity(publicId: String?, systemId: String?): InputSource = throw SAXException()

    override fun startElement(uri: String, local: String, q: String, attrs: Attributes): Unit {
        when (local) {
            "workbookPr" -> if (attrs.getValue("date1904") in listOf("1", "true")) epoch = LocalDate.of(1904, 1, 1)
            "worksheet" -> dateColumn = -1
            "row" -> {
                require(++rowCount <= BILL_ROWS + 200)
                columns = mutableListOf()
            }
            "c" -> {
                require(++cells <= 200000)
                type = attrs.getValue("t").orEmpty()
                value.clear()
                val letters = attrs.getValue("r").orEmpty().takeWhile { it in 'A'..'Z' }
                require(letters.length <= 2)
                val column = letters.fold(0) { n, ch -> n * 26 + (ch - 'A') + 1 } - 1
                require(column < 80 && columns.size < 80)
                while (columns.size < column) columns.add("")
            }
            "si" -> value.clear()
            "v", "t" -> capturing = true
            "f" -> throw SAXException()
        }
    }

    override fun characters(ch: CharArray, start: Int, length: Int): Unit {
        if (!capturing) return
        require(value.length + length <= 4096)
        value.append(ch, start, length)
    }

    override fun endElement(uri: String, local: String, q: String): Unit {
        when (local) {
            "t", "v" -> capturing = false
            "si" -> {
                require(strings.size < 100000)
                strings += value.toString()
            }
            "c" -> {
                val raw = value.toString()
                val text = if (type == "s") requireNotNull(strings.getOrNull(raw.toInt())) else raw
                if (text.trim() in listOf("交易时间", "创建时间", "交易创建时间")) dateColumn = columns.size
                val serial = if (columns.size == dateColumn && (type.isEmpty() || type == "n")) text.toDoubleOrNull() else null
                columns += if (serial != null && serial in 1.0..2958465.0) {
                    epoch.atStartOfDay().plusSeconds((serial * 86400).roundToLong()).format(excelStamp)
                } else text
            }
            "row" -> rows += columns
        }
    }
}
