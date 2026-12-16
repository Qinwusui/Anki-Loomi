package com.anki.loomi

import android.app.Application
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.net.Uri
import com.anki.loomi.model.MediaPick
import com.anki.loomi.sync.prepareMedia
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.io.File

/** 用合成素材走 Android 解码、压缩、本地暂存和缩略图生成，无真实用户文件。 */
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class LocalThumbnailsTest {
    private val app: Application get() = RuntimeEnvironment.getApplication()
    private fun checkPreview(path: String) {
        val file = File(path)
        assertTrue(file.length() in 1L..524288L)
        val decoded = BitmapFactory.decodeFile(path)!!
        try { assertTrue(maxOf(decoded.width, decoded.height) <= 384) }
        finally { decoded.recycle() }
    }

    @Test fun thumbnailDoesNotReplaceTheOriginalAndPreparedTextHasAPreview() = runTest {
        val drafts = File(app.filesDir, "chat-drafts/sample/pair").apply { mkdirs() }
        val raw = File(drafts, "photo.bin")
        val image = Bitmap.createBitmap(1200, 900, Bitmap.Config.ARGB_8888)
        image.eraseColor(Color.BLUE)
        raw.outputStream().use { assertTrue(image.compress(Bitmap.CompressFormat.PNG, 100, it)) }
        image.recycle()
        val photo = MediaPick(Uri.fromFile(raw).toString(), "风景.png", "image/png", "image", original = true)
        val ready = prepareMedia(app, photo, File(app.noBackupFilesDir, "test/photo"))
        checkPreview(ready.thumbPath)
        assertArrayEquals(raw.readBytes(), File(ready.path).readBytes())
        assertNotEquals(ready.thumbPath, ready.path)
        val doc = File(drafts, "doc.bin").apply { writeText("旅行计划\n行李\n雨伞") }
        val note = MediaPick(Uri.fromFile(doc).toString(), "计划.txt", "text/plain", "file")
        val text = prepareMedia(app, note, File(app.noBackupFilesDir, "test/text"))
        checkPreview(text.thumbPath)
        assertArrayEquals(doc.readBytes(), File(text.path).readBytes())
    }

    @Test fun documentWithoutPreviewStillHasCompleteFile() = runTest {
        val drafts = File(app.filesDir, "chat-drafts/sample/pair").apply { mkdirs() }
        val raw = File(drafts, "sample.bin").apply { writeBytes(byteArrayOf(0, 1, 2, 3)) }
        val pick = MediaPick(Uri.fromFile(raw).toString(), "项目数据.sample", "application/octet-stream", "file")
        val result = prepareMedia(app, pick, File(app.noBackupFilesDir, "test/other"))
        assertEquals("", result.thumbPath)
        assertArrayEquals(raw.readBytes(), File(result.path).readBytes())
    }
}
