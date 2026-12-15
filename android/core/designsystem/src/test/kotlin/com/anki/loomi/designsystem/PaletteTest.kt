package com.anki.loomi.designsystem

import androidx.compose.ui.graphics.Color
import com.anki.loomi.model.ThemeConfig
import org.junit.Assert.*
import org.junit.Test

/** 对照最新核准单主题毛玻璃参数检查色板与降级上限。 */
class PaletteTest {
    @Test fun approvedSingleThemeLightAndDark() {
        val light = fluentPalette(ThemeConfig(), false)
        assertEquals(Color(0xFFB63E7A), light.primary)
        assertEquals(Color(0xFFDF9677), light.secondary)
        assertEquals(Color(0xFF913B49), light.loveAccent)
        assertEquals(Color(0xFFF0F0F0), light.acrylicSurface)
        assertEquals(Color(0xFFF8FBFF), light.cardSurface)

        val dark = fluentPalette(ThemeConfig(), true)
        assertEquals(Color(0xFFEE5899), dark.primary)
        assertEquals(Color(0xFF514E56), dark.secondary)
        assertEquals(Color(0xFFC64E68), dark.loveAccent)
        assertEquals(Color(0xFF1F2636), dark.acrylicSurface)
        assertEquals(Color(0xFF262E40), dark.cardSurface)
        assertNotEquals(dark.micaStart, dark.micaEnd)
    }

    @Test fun legacyFrost() {
        assertEquals(.54f, glassAlpha(.54f, false), .0001f)
        assertEquals(.76f, glassAlpha(.54f, true), .0001f)
        assertEquals(.97f, glassAlpha(.9f, true), .0001f)
    }
}
