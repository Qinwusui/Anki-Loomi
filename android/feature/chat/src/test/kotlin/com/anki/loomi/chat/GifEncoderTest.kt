package com.anki.loomi.chat

import java.util.Random
import javax.imageio.ImageIO
import javax.imageio.metadata.IIOMetadataNode
import javax.imageio.stream.MemoryCacheImageInputStream
import kotlinx.coroutines.CancellationException
import org.junit.Assert.*
import org.junit.Test

/** 用 JDK 独立解码器校验颜色、帧序及 LZW 字典扩容和重置。 */
class GifEncoderTest {
    @Test fun noisyFramesRoundTrip(): Unit {
        val noise = Random(17)
        val frames = List(2) { IntArray(320 * 320) { noise.nextInt() or -0x1000000 } }
        val bytes = GifEncoder(320, 320).encode(2, 12) { frames[it] }
        val reader = ImageIO.getImageReadersByFormatName("gif").next()
        MemoryCacheImageInputStream(bytes.inputStream()).use {
            reader.input = it
            assertEquals(2, reader.getNumImages(true))
            for (index in frames.indices) {
                val image = reader.read(index)
                assertEquals(320, image.width)
                assertEquals(320, image.height)
                for (i in frames[index].indices step 31) {
                    val color = image.getRGB(i % 320, i / 320)
                    assertEquals(frames[index][i] and 0xe0e0c0, color and 0xe0e0c0)
                }
            }
        }
        reader.dispose()
    }

    /** 8 fps 的 125ms 不能用单个 GIF 延时精确表达，逐帧取整会把 4 秒拉长至 4.16 秒。 */
    @Test fun fractionalDelaysPreserveTotalDuration(): Unit {
        for ((length, count) in listOf(4000 to 32, 1873 to 15, 255 to 3)) {
            val bytes = GifEncoder(1, 1).encodeTimed(count, length) { intArrayOf(-1) }
            val reader = ImageIO.getImageReadersByFormatName("gif").next()
            MemoryCacheImageInputStream(bytes.inputStream()).use {
                reader.input = it
                var total = 0
                repeat(count) { index ->
                    val tree = reader.getImageMetadata(index).getAsTree("javax_imageio_gif_image_1.0") as IIOMetadataNode
                    val control = tree.getElementsByTagName("GraphicControlExtension").item(0) as IIOMetadataNode
                    total += control.getAttribute("delayTime").toInt() * 10
                    assertEquals(length * (index + 1.0) / count, total.toDouble(), 5.0)
                }
            }
            reader.dispose()
        }
    }

    @Test fun staticImageUsesOneFrameAndCompressesRepeatedPixels(): Unit {
        val bytes = GifEncoder(160, 160).encode(1, 50) { IntArray(160 * 160) { -65536 } }
        assertTrue(bytes.size < 1400)
        assertEquals(-65536, ImageIO.read(bytes.inputStream()).getRGB(159, 159))
    }

    @Test fun rejectsOversizeAndIncompleteInputsAndPropagatesCancellation(): Unit {
        assertThrows(IllegalArgumentException::class.java) { GifEncoder(321, 1) }
        assertThrows(IllegalArgumentException::class.java) { GifEncoder(0, 1) }
        val encoder = GifEncoder(1, 1)
        assertThrows(IllegalArgumentException::class.java) { encoder.encode(33, 12) { error("never") } }
        assertThrows(IllegalArgumentException::class.java) { encoder.encode(1, 12) { intArrayOf() } }
        assertThrows(CancellationException::class.java) {
            encoder.encode(2, 12) { if (it == 1) throw CancellationException() else intArrayOf(-1) }
        }
    }
}
