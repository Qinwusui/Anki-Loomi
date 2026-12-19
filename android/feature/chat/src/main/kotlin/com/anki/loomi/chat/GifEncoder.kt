package com.anki.loomi.chat

import java.io.ByteArrayOutputStream

/** 逐帧写入 GIF89a。固定 RGB332 全局色表，避免收集整段视频学习调色板。 */
internal class GifEncoder(private val width: Int, private val height: Int) {
    init { require(width in 1..320 && height in 1..320) }

    /** [frame] 返回完整画布的 ARGB 像素，允许下一帧复用。延时以百分之一秒为单位。 */
    fun encode(count: Int, delay: Int, frame: (Int) -> IntArray): ByteArray {
        require(count in 1..32 && delay in 2..100)
        return encodeTimed(count, count * delay * 10, frame)
    }

    /** 按累计毫秒四舍五入到 GIF 的百分之一秒，避免固定延时的误差随帧数累积。 */
    fun encodeTimed(count: Int, durationMs: Int, frame: (Int) -> IntArray): ByteArray {
        require(count in 1..32 && durationMs in count * 20..count * 1000)
        val out = ByteArrayOutputStream()
        fun word(value: Int): Unit {
            out.write(value)
            out.write(value ushr 8)
        }
        out.write("GIF89a".encodeToByteArray())
        word(width)
        word(height)
        out.write(0xf7)
        word(0)
        repeat(256) {
            out.write((it ushr 5) * 255 / 7)
            out.write(((it ushr 2) and 7) * 255 / 7)
            out.write((it and 3) * 85)
        }
        if (count > 1) {
            out.write(byteArrayOf(0x21, -1, 11))
            out.write("NETSCAPE2.0".encodeToByteArray())
            out.write(byteArrayOf(3, 1, 0, 0, 0))
        }
        val codes = GifCodes(out)
        var elapsed = 0
        repeat(count) { index ->
            val pixels = frame(index)
            require(pixels.size == width * height)
            out.write(byteArrayOf(0x21, -7, 4, 4))
            val end = ((index + 1) * durationMs + count * 5) / (count * 10)
            word(end - elapsed)
            elapsed = end
            word(0)
            out.write(0x2c)
            word(0)
            word(0)
            word(width)
            word(height)
            out.write(0)
            codes.write(pixels)
        }
        out.write(0x3b)
        return out.toByteArray()
    }
}

/** GIF LZW 使用 9 到 12 位的低位优先编码，按最多 255 字节分块。 */
private class GifCodes(private val out: ByteArrayOutputStream) {
    private val block = ByteArray(255)
    private var size = 0
    private var bits = 0
    private var buffer = 0
    // 定长开地址表使用「前缀码 + 像素索引」查找短语，无逐像素对象分配。
    private val keys = IntArray(8192)
    private val values = IntArray(8192)
    private var next = 258
    private var width = 9

    private fun reset(): Unit {
        keys.fill(-1)
        next = 258
        width = 9
    }

    private fun flush(): Unit {
        out.write(size)
        out.write(block, 0, size)
        size = 0
    }

    private fun put(code: Int): Unit {
        buffer = buffer or (code shl bits)
        bits += width
        while (bits >= 8) {
            block[size++] = buffer.toByte()
            if (size == block.size) flush()
            buffer = buffer ushr 8
            bits -= 8
        }
        // 解码器在收到后一项时才补上上一项，跨位宽边界的首码仍沿用原位宽。
        if (next == (1 shl width) && width < 12) width++
    }

    private fun color(pixel: Int): Int = ((pixel ushr 16) and 224) or
        ((pixel ushr 11) and 28) or ((pixel ushr 6) and 3)

    /** [pixels] 已合成到不透明背景，每个图像描述块独立重置字典。 */
    fun write(pixels: IntArray): Unit {
        out.write(8)
        reset()
        put(256)
        var prefix = color(pixels[0])
        for (i in 1 until pixels.size) {
            val suffix = color(pixels[i])
            val key = (prefix shl 8) or suffix
            var slot = (key * -1640531527) ushr 19
            while (keys[slot] >= 0 && keys[slot] != key) slot = (slot + 1) and 8191
            if (keys[slot] == key) {
                prefix = values[slot]
                continue
            }
            put(prefix)
            if (next == 4096) {
                put(256)
                reset()
            } else {
                keys[slot] = key
                values[slot] = next++
            }
            prefix = suffix
        }
        put(prefix)
        put(257)
        if (bits > 0) block[size++] = buffer.toByte()
        if (size > 0) flush()
        out.write(0)
        bits = 0
        buffer = 0
    }
}
