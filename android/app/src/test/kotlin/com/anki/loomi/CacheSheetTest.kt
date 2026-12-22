package com.anki.loomi

import android.app.Application
import androidx.compose.ui.test.*
import androidx.compose.ui.test.junit4.v2.createComposeRule
import com.anki.loomi.designsystem.FluentGlassTheme
import com.anki.loomi.settings.CacheOptions
import com.anki.loomi.sync.*
import org.junit.Assert.*
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** 用户必须看到实际选中范围并二次确认。取消和非法上限都不写入。 */
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [35], application = Application::class, qualifiers = "w390dp-h844dp")
class CacheSheetTest {
    @get:Rule val ui = createComposeRule()

    @Test fun filterCancelAndConfirmThenEnableLimit(): Unit {
        var refreshes = 0
        val submitted = mutableListOf<CacheFilter>()
        val policies = mutableListOf<CacheRule>()
        ui.setContent {
            FluentGlassTheme {
                CacheOptions(CacheRule(), { if (it.scope == CacheScope.Chat) 12L else 20L },
                    submitted::add, policies::add, {}, refresh = { refreshes++ })
            }
        }
        fun click(tag: String): Unit { ui.onNodeWithTag("cache.$tag").performScrollTo().performClick() }
        ui.onNodeWithTag("cache.menu").performClick()
        ui.onNodeWithTag("cache.refresh").performClick()
        ui.runOnIdle { assertEquals(1, refreshes) }
        click("Chat")
        ui.onNodeWithTag("cache.estimate").assertTextContains("12 B", substring = true)
        val date = ui.onNodeWithTag("cache.date")
        date.performTextReplacement("2026-02-30")
        ui.onNodeWithTag("cache.clear").assertIsNotEnabled()
        date.performTextClearance()
        click("clear")
        ui.onNodeWithTag("cache.cancel").performClick()
        ui.runOnIdle { assertTrue(submitted.isEmpty()) }
        click("clear")
        click("confirm")
        ui.runOnIdle { assertEquals(listOf(CacheFilter(CacheScope.Chat)), submitted) }
        click("auto")
        click("Limit")
        val input = ui.onNodeWithTag("cache.capacity")
        input.performScrollTo().performTextReplacement("0")
        ui.onNodeWithTag("cache.save").assertIsNotEnabled()
        input.performTextReplacement("128")
        click("save")
        ui.runOnIdle { assertEquals(listOf(CacheRule(CacheMode.Limit, 134217728L)), policies) }
    }
}
