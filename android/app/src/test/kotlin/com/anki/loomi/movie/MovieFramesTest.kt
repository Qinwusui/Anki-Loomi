package com.anki.loomi.movie

import android.app.Application
import android.graphics.Bitmap
import android.graphics.Color
import java.nio.ByteBuffer
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** 真正的画布、文字、缩放和 AVC 编码器输入平面，无需平台硬编。 */
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class MovieFramesTest {
    @Test fun centerFitBurnedCaptionAndInterleavedChromaRespectStride(): Unit {
        val photo = Bitmap.createBitmap(640, 320, Bitmap.Config.ARGB_8888)
        photo.eraseColor(Color.RED)
        MovieFrames().use { frames ->
            val bitmap = frames.draw(photo, "")
            assertEquals(Color.RED, bitmap.getPixel(288, 512))
            assertNotEquals(Color.RED, bitmap.getPixel(288, 360))
            assertEquals(Color.RED, bitmap.getPixel(288, 370))
            val plain = bitmap.copy(Bitmap.Config.ARGB_8888, false)
            frames.draw(photo, "A short trip")
            assertFalse(bitmap.sameAs(plain))
            frames.draw(photo, "")
            assertTrue(bitmap.sameAs(plain))
            val y = ByteBuffer.allocate(592 * 1024)
            val uv = ByteBuffer.allocate(592 * 512)
            frames.yuv()
            frames.copyPlane(0, y, 592, 1)
            frames.copyPlane(1, uv, 592, 2)
            frames.copyPlane(2, uv.duplicate().apply { position(1) }, 592, 2)
            assertEquals(82, y.get(512 * 592 + 288).toInt() and 255)
            assertEquals(90, uv.get(256 * 592 + 288).toInt() and 255)
            assertEquals(240, uv.get(256 * 592 + 289).toInt() and 255)
            assertEquals(0, uv.get(256 * 592 + 577).toInt())
            plain.recycle()
        }
        photo.recycle()
    }
}
