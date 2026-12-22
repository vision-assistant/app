package com.visionassistant.presentation.design

import androidx.compose.ui.geometry.Rect
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import com.visionassistant.presentation.guidance.placeGuide
import com.visionassistant.presentation.guidance.spokenMenuHeight
import kotlin.math.max
import kotlin.math.min
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class PaletteContrastTest {
    @Test
    fun placeGuide_neverForcesHorizontalPlacementBelow244DpForButtons() {
        val placement = placeGuide(
            w = 500f,
            h = 320f,
            box = Rect(10f, 100f, 243f, 240f),
            headerBottom = 0f,
            dockTop = 320f,
        )
        assertTrue(
            "Horizontal guide strip (${placement.width}dp) cannot clip 244dp 5-button row",
            !placement.horizontal || placement.width >= 244f,
        )
    }

    @Test
    fun uxFix1_typeStylesUseZeroLetterSpacingForVietnameseLegibility() {
        for (size in listOf(14, 16, 18, 22, 27)) {
            assertEquals(0.sp, type(size, FontWeight.Medium, Color.Black).letterSpacing)
        }
    }

    private fun contrastRatio(a: Color, b: Color): Double {
        val la = a.luminance().toDouble()
        val lb = b.luminance().toDouble()
        return (max(la, lb) + 0.05) / (min(la, lb) + 0.05)
    }

    @Test
    fun highContrastPalettePreservesStrongSeparationAndDistinctTokens() {
        for (feature in features) {
            for (dark in listOf(false, true)) {
                val normal = Palette(dark = dark, strong = false, feature = feature)
                val high = Palette(dark = dark, strong = true, feature = feature)

                assertEquals(if (dark) Color.Black else Color.White, high.base)
                assertEquals(if (dark) Color.Black else Color.White, high.panel)
                assertEquals(if (dark) Color.White else Color.Black, high.text)
                assertEquals(high.text, high.secondary)
                assertEquals(high.panel, high.faint)
                assertEquals(high.text, high.line)

                // #VISUAL-1 dedicated tokens
                assertEquals(high.secondary, high.switchOffTrack)
                assertNotEquals(normal.switchOffTrack, high.switchOffTrack)
                assertEquals(Color.Black, high.viewfinderFill)
                assertNotEquals(normal.viewfinderFill, high.viewfinderFill)
                assertEquals(Color.Black, high.lightOffFill)
                assertEquals(Color.White, high.lightOffInk)

                if (dark) {
                    assertEquals(Color.White, high.lightOnFill)
                    assertEquals(Color.Black, high.lightOnInk)
                } else {
                    assertEquals(Color(0xFF003B99), high.lightOnFill)
                    assertEquals(Color.White, high.lightOnInk)
                }
                assertNotEquals(normal.lightOnFill, high.lightOnFill)
                assertNotEquals(normal.lightOffFill, high.lightOffFill)

                assertTrue(
                    "Text/base contrast must be >= 21:1 in high contrast (${feature.mode}, dark=$dark)",
                    contrastRatio(high.text, high.base) >= 20.9,
                )
                assertTrue(
                    "Filled CTA contrast must be >= 4.5:1 in high contrast (${feature.mode}, dark=$dark)",
                    contrastRatio(high.onFilled, high.filled) >= 4.5,
                )
                assertTrue(
                    "Light on contrast must be >= 7:1 in high contrast (${feature.mode}, dark=$dark)",
                    contrastRatio(high.lightOnInk, high.lightOnFill) >= 7.0,
                )
            }
        }
    }

    @Test fun cameraLightContrastAndMenuClearanceHoldForAllSixModes() {
        for (feature in features) for (dark in listOf(false, true)) for (strong in listOf(false, true)) {
            val palette = Palette(dark, strong, feature)
            assertTrue(contrastRatio(palette.lightOffInk, palette.lightOffFill) >= 7.0)
            assertTrue(contrastRatio(palette.lightOnInk, palette.lightOnFill) >= 7.0)
            assertNotEquals(palette.lightOffFill, palette.lightOnFill)
        }
        for (height in listOf(284f, 320f, 420f, 568f, 844f)) for (scale in listOf(1f, 1.6f, 2f)) {
            val strip = spokenMenuHeight(320f, height, scale)
            assertTrue(strip - 21 >= 49)
            assertTrue(height - strip >= 204)
        }
    }
}
