package com.anki.loomi

import android.app.Application
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import java.io.ByteArrayOutputStream
import java.io.File
import kotlinx.coroutines.runBlocking
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** 仅使用合成照片和文字跑真实画布，避免把相册素材带入测试。 */
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class LifeRenderTest {
    @Test fun savesPhotoCardAndRendersAllDocumentPages(): Unit = runBlocking {
        val file = File.createTempFile("story", ".png")
        try {
            val photo = Bitmap.createBitmap(64, 96, Bitmap.Config.ARGB_8888)
            photo.eraseColor(0xff448833.toInt())
            file.outputStream().use { photo.compress(Bitmap.CompressFormat.PNG, 100, it) }
            photo.recycle()
            val card = ByteArrayOutputStream()
            StoryPrint("纪念卡", "公园散步", listOf(file)).write(card, false)
            val image = BitmapFactory.decodeByteArray(card.toByteArray(), 0, card.size())
            assertEquals(960, image.width)
            assertNotEquals(image.getPixel(1, 1), image.getPixel(300, 200))
            image.recycle()
            // Robolectric 不提供 Android PDF 原生编码器，给每一页传入独立画布检查实际绘制结果。
            val rendered = mutableListOf<Int>()
            StoryPrint("相册", "雨中的小径\n".repeat(80), listOf(file)).renderPages { number, height, draw ->
                val page = Bitmap.createBitmap(960, height, Bitmap.Config.ARGB_8888)
                try {
                    draw(Canvas(page))
                    val background = page.getPixel(0, 0)
                    assertTrue((130..260).any { y -> (80..240).any { x -> page.getPixel(x, y) != background } })
                    rendered.add(number)
                } finally { page.recycle() }
            }
            assertEquals(listOf(1, 2, 3, 4), rendered)
        } finally {
            file.delete()
        }
    }
}
