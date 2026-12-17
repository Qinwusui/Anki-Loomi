package com.anki.loomi

import android.app.Application
import android.net.Uri
import androidx.activity.compose.LocalActivityResultRegistryOwner
import androidx.activity.result.ActivityResultRegistry
import androidx.activity.result.ActivityResultRegistryOwner
import androidx.activity.result.contract.ActivityResultContract
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.core.app.ActivityOptionsCompat
import com.anki.loomi.designsystem.Action
import com.anki.loomi.designsystem.FluentGlassTheme
import com.anki.loomi.designsystem.rememberReceiptCamera
import com.anki.loomi.sync.SafeImages
import com.anki.loomi.model.RequestFailure
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.ConscryptMode
import org.robolectric.annotation.GraphicsMode
import java.io.File

/** 本地 ActivityResult 替身只模拟系统权限和相机结果，绝不唤起真机。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [30], application = Application::class)
@GraphicsMode(GraphicsMode.Mode.LEGACY)
@ConscryptMode(ConscryptMode.Mode.OFF)
class ReceiptCameraTest {
    @get:Rule val ui = createComposeRule()

    @Test fun cancelAndDeniedPermissionLeaveNoPhotoAndNextShotWorks(): Unit {
        var allow = false
        var success = false
        var taken = 0
        val results = mutableListOf<Uri>()
        val registry = object : ActivityResultRegistry() {
            override fun <I, O> onLaunch(requestCode: Int, contract: ActivityResultContract<I, O>, input: I,
                options: ActivityOptionsCompat?) {
                when (contract) {
                    is ActivityResultContracts.RequestPermission -> dispatchResult(requestCode, allow)
                    is ActivityResultContracts.TakePicture -> {
                        taken++
                        dispatchResult(requestCode, success)
                    }
                    else -> error("意外调用")
                }
            }
        }
        val owner = object : ActivityResultRegistryOwner { override val activityResultRegistry = registry }
        lateinit var app: Application
        ui.setContent {
            app = LocalContext.current.applicationContext as Application
            CompositionLocalProvider(LocalActivityResultRegistryOwner provides owner) {
                FluentGlassTheme {
                    val take = rememberReceiptCamera("a") { results.add(it) }
                    Action("拍照扫描", "camera", onClick = take)
                }
            }
        }
        fun photos(): Int = File(app.cacheDir, "capture").listFiles().orEmpty().count { it.name.startsWith("scan_") }
        fun tap(): Unit {
            ui.onNodeWithTag("camera").performClick()
            ui.waitForIdle()
        }
        tap()
        assertEquals(0, taken)
        allow = true
        tap()
        assertTrue(results.isEmpty())
        assertEquals(0, photos())
        success = true
        tap()
        assertEquals(2, taken)
        assertEquals(1, results.size)
        assertEquals(1, photos())
        // 模拟系统返回成功但文件为空的失败路径，也要清理私有照片。
        runTest {
            try {
                SafeImages.readReceipt(app, results.single())
                fail("空图片不应识别成功")
            } catch (_: RequestFailure) {
                assertEquals(0, photos())
            }
        }
    }
}
