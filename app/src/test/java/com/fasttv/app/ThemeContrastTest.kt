package com.fasttv.app

import androidx.compose.ui.graphics.Color
import com.fasttv.app.data.model.AppThemeId
import com.fasttv.app.ui.theme.FastTvThemes
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

class ThemeContrastTest {
    @Test
    fun testAllThemesMeetWcagAaForRestingAndFocusedButtons() {
        assertEquals(AppThemeId.entries.size, FastTvThemes.all.size)
        for (theme in FastTvThemes.all) {
            val restingContrast = wcagContrastRatio(theme.buttonFill, theme.onButtonFill)
            assertTrue(
                "${theme.id} resting (buttonFill, onButtonFill) contrast ${"%.2f".format(restingContrast)}:1 must be >= 4.5:1",
                restingContrast >= 4.5
            )
            val focusContrast = wcagContrastRatio(theme.focusFill, theme.onFocusFill)
            assertTrue(
                "${theme.id} focus (focusFill, onFocusFill) contrast ${"%.2f".format(focusContrast)}:1 must be >= 4.5:1",
                focusContrast >= 4.5
            )
        }
    }

    @Test
    fun testExpectedHexValuesForAllThemes() {
        assertEquals(Color(0xFFD4A359), FastTvThemes.NOIR.buttonFill)
        assertEquals(Color(0xFF050505), FastTvThemes.NOIR.onButtonFill)
        assertEquals(Color(0xFFF0F0F2), FastTvThemes.NOIR.focusFill)
        assertEquals(Color(0xFF050505), FastTvThemes.NOIR.onFocusFill)

        assertEquals(Color(0xFF2563EB), FastTvThemes.COBALT.buttonFill)
        assertEquals(Color(0xFFF8FAFC), FastTvThemes.COBALT.onButtonFill)
        assertEquals(Color(0xFFEDF2F7), FastTvThemes.COBALT.focusFill)
        assertEquals(Color(0xFF050505), FastTvThemes.COBALT.onFocusFill)

        assertEquals(Color(0xFFE08E2B), FastTvThemes.EMBER.buttonFill)
        assertEquals(Color(0xFF050505), FastTvThemes.EMBER.onButtonFill)
        assertEquals(Color(0xFFF5A623), FastTvThemes.EMBER.focusFill)
        assertEquals(Color(0xFF050505), FastTvThemes.EMBER.onFocusFill)

        assertEquals(Color(0xFFB82233), FastTvThemes.VELVET.buttonFill)
        assertEquals(Color(0xFFF8FAFC), FastTvThemes.VELVET.onButtonFill)
        assertEquals(Color(0xFFC92A3B), FastTvThemes.VELVET.focusFill)
        assertEquals(Color(0xFFF8FAFC), FastTvThemes.VELVET.onFocusFill)
    }

    private fun wcagContrastRatio(a: Color, b: Color): Double {
        val la = relativeLuminance(a)
        val lb = relativeLuminance(b)
        val lighter = max(la, lb)
        val darker = min(la, lb)
        return (lighter + 0.05) / (darker + 0.05)
    }

    private fun relativeLuminance(color: Color): Double {
        val r = linearizeChannel(color.red.toDouble())
        val g = linearizeChannel(color.green.toDouble())
        val b = linearizeChannel(color.blue.toDouble())
        return 0.2126 * r + 0.7152 * g + 0.0722 * b
    }

    private fun linearizeChannel(value: Double): Double {
        return if (value <= 0.03928) {
            value / 12.92
        } else {
            ((value + 0.055) / 1.055).pow(2.4)
        }
    }
}
