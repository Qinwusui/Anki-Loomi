package com.anki.loomi

import androidx.activity.ComponentActivity
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createAndroidComposeRule
import androidx.test.ext.junit.runners.AndroidJUnit4
import com.anki.loomi.designsystem.*
import com.anki.loomi.home.HomeScreen
import com.anki.loomi.home.State as Home
import com.anki.loomi.model.Couple
import com.anki.loomi.model.Membership
import com.anki.loomi.settings.SettingsScreen
import com.anki.loomi.settings.State as Settings
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith

/** 设备上覆盖真实地图、弹层、导航窗口与系统返回的组合。 */
@RunWith(AndroidJUnit4::class)
class FluentUiTest {
    @get:Rule val ui = createAndroidComposeRule<ComponentActivity>()

    @Test fun mapSheetAndSettingsBack() {
        val member = Membership("mine", Couple(status = "active"))
        ui.setContent {
            FluentGlassTheme {
                CompositionLocalProvider(LocalMember provides member) {
                    Dashboard { tab, back, _, _, links ->
                        if (tab == Tab.Settings) SettingsScreen(Settings(), back) {}
                        else HomeScreen(Home(), onOpenChat = links.openChat) {}
                    }
                }
            }
        }
        ui.onNode(hasTestTag("home.list") or hasTestTag("home.detail"))
            .performScrollToNode(hasTestTag("pin.open"))
        ui.onNodeWithTag("pin.open").performClick()
        ui.onNodeWithTag("place").performTextInput("公园")
        ui.onNodeWithTag("pin").assertIsEnabled()
        ui.onNodeWithTag("sheet.close").performClick()
        ui.onNodeWithTag("place").assertDoesNotExist()
        ui.onNodeWithTag("avatar").performClick()
        ui.onNodeWithTag("studio").assertIsDisplayed()
        ui.runOnUiThread { ui.activity.onBackPressedDispatcher.onBackPressed() }
        ui.onNodeWithTag("nav.Home").assertIsSelected()
        ui.onNodeWithTag("home").assertIsDisplayed()
    }
}
