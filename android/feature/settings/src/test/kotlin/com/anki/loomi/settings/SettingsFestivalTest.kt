package com.anki.loomi.settings

import android.app.Application
import android.provider.Settings
import androidx.compose.ui.test.assertIsDisplayed
import androidx.compose.ui.test.assertIsEnabled
import androidx.compose.ui.test.assertIsNotEnabled
import androidx.compose.ui.test.junit4.v2.createComposeRule
import androidx.compose.ui.test.onNodeWithTag
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performScrollTo
import com.anki.loomi.designsystem.FluentGlassTheme
import com.anki.loomi.model.ActiveFestival
import com.anki.loomi.model.FestivalId
import com.anki.loomi.model.Mode
import com.anki.loomi.model.ThemeConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode
import java.time.LocalDate

/** 验证圣诞限定主题生效时设置页的横幅展示、明暗模式切换与调色控件只读锁定。 */
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w390dp-h844dp")
class SettingsFestivalTest {
    @get:Rule val ui = createComposeRule()

    @Test fun christmasLocksColorControlsWhileKeepingModeSwitchInteractive() {
        // 验证减弱动画设置下的静态背景渲染，同时避免 Robolectric 测试时钟空转无限帧。
        Settings.Global.putFloat(
            RuntimeEnvironment.getApplication().contentResolver,
            Settings.Global.ANIMATOR_DURATION_SCALE,
            0f,
        )
        val sent = mutableListOf<Intent>()
        val original = ThemeConfig(mode = Mode.Light, primary = 0xFF0078D4L)
        val christmas = ActiveFestival(FestivalId.Christmas, "圣诞节", forced = false, restoreDate = LocalDate.of(2026, 12, 29))

        ui.setContent {
            FluentGlassTheme(config = original, festival = christmas) {
                SettingsScreen(State(theme = original), back = {}) { sent += it }
            }
        }

        ui.onNodeWithTag("theme.festival.banner").performScrollTo().assertIsDisplayed()
        ui.onNodeWithTag("theme.mode.Dark").performScrollTo().assertIsEnabled().performClick()
        assertEquals(listOf<Intent>(Intent.Style(original.copy(mode = Mode.Dark))), sent)

        sent.clear()
        ui.onNodeWithTag("theme.hex").performScrollTo().assertIsNotEnabled()
        ui.onNodeWithTag("theme.apply").performScrollTo().assertIsNotEnabled()
        ui.onNodeWithTag("theme.reset").performScrollTo().assertIsNotEnabled()
        ui.onNodeWithTag("theme.swatch.0F9D8A").performScrollTo().assertIsNotEnabled()
        assertTrue(sent.isEmpty())
    }
}
