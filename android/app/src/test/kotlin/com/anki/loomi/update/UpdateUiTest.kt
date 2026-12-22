package com.anki.loomi.update

import android.app.Application
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.*
import com.anki.loomi.designsystem.FluentGlassTheme
import org.junit.Assert.assertEquals
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

/** 仅用宿主 JVM 验证弹层行为，不会触发真实安装器或重启。 */
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class)
class UpdateUiTest {
    @get:Rule val ui = createComposeRule()
    @Test fun mandatoryFailureHasRetryButNoEscape() {
        var retries = 0
        var checks = 0
        ui.setContent {
            FluentGlassTheme {
                UpdateDialog(UpdateState(UpdatePhase.ERROR, version = 3, versionName = "1.2", mandatory = true,
                    visible = true, message = "网络异常"), { checks++ }, { retries++ }, {}, {}, {})
            }
        }
        ui.onNodeWithTag("update.dismiss").assertDoesNotExist()
        ui.onNodeWithTag("update.menu").performClick()
        ui.onNodeWithTag("update.check").performClick()
        assertEquals(1, checks)
        ui.onNodeWithTag("update.primary").performClick()
        assertEquals(1, retries)
    }

    @Test fun optionalRestartCanWait() {
        var dismissed = 0
        ui.setContent {
            FluentGlassTheme {
                UpdateDialog(UpdateState(UpdatePhase.RESTART, patchVersion = 5, visible = true, mode = PatchMode.PROMPT),
                    {}, {}, {}, {}, { dismissed++ })
            }
        }
        ui.onNodeWithTag("update.dismiss").performClick()
        assertEquals(1, dismissed)
    }
}
