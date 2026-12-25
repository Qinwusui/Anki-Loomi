package com.anki.loomi.designsystem

import androidx.compose.ui.graphics.Color
import com.anki.loomi.model.ActiveFestival
import com.anki.loomi.model.FestivalId
import com.anki.loomi.model.ThemeConfig
import org.junit.Assert.*
import org.junit.Test
import java.time.LocalDate

/** 对照最新核准单主题毛玻璃参数检查色板、圣诞覆写色板与降级上限。 */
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

    @Test fun christmasPaletteOverridesPersonalColorWhileRespectingMode() {
        val custom = ThemeConfig(primary = 0xFF0078D4L)
        val festival = ActiveFestival(FestivalId.Christmas, "圣诞节", false, LocalDate.of(2026, 12, 29))

        val light = fluentPalette(custom, dark = false, festival = festival)
        assertEquals(Color(0xFFC42838), light.primary)
        assertEquals(Color(0xFF1E6B4B), light.secondary)
        assertEquals(Color(0xFFC88A2B), light.loveAccent)
        assertEquals(Color(0xFFFBF1EC), light.micaStart)
        assertEquals(Color(0xFFEEF4EE), light.micaEnd)

        val dark = fluentPalette(custom, dark = true, festival = festival)
        assertEquals(Color(0xFFFF6B78), dark.primary)
        assertEquals(Color(0xFF3E9E75), dark.secondary)
        assertEquals(Color(0xFFF5C469), dark.loveAccent)
        assertEquals(Color(0xFF1D1016), dark.micaStart)
        assertEquals(Color(0xFF0E1D18), dark.micaEnd)
    }

    @Test fun newYearPaletteOverridesPersonalColorWhileRespectingMode() {
        val custom = ThemeConfig(primary = 0xFF0078D4L)
        val festival = ActiveFestival(FestivalId.NewYear, "元旦", false, LocalDate.of(2027, 1, 5))

        val light = fluentPalette(custom, dark = false, festival = festival)
        assertEquals(Color(0xFFC8284B), light.primary)
        assertEquals(Color(0xFFB57C18), light.secondary)
        assertEquals(Color(0xFFD94A6E), light.loveAccent)
        assertEquals(Color(0xFFFFF5E8), light.micaStart)
        assertEquals(Color(0xFFFCEEF2), light.micaEnd)

        val dark = fluentPalette(custom, dark = true, festival = festival)
        assertEquals(Color(0xFFF5C96B), dark.primary)
        assertEquals(Color(0xFFFF6B8B), dark.secondary)
        assertEquals(Color(0xFFFF8866), dark.loveAccent)
        assertEquals(Color(0xFF121226), dark.micaStart)
        assertEquals(Color(0xFF241328), dark.micaEnd)
    }

    @Test fun legacyFrost() {
        assertEquals(.54f, glassAlpha(.54f, false), .0001f)
        assertEquals(.76f, glassAlpha(.54f, true), .0001f)
        assertEquals(.97f, glassAlpha(.9f, true), .0001f)
    }
}
