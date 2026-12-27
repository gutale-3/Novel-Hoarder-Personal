package com.example.ui

import androidx.compose.ui.graphics.Color
import com.example.ui.theme.AppTheme
import com.example.ui.theme.ReaderThemePreset
import com.example.ui.theme.ThemeConfig
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/** Guards every app theme and reader preset against low-contrast text, invisible buttons, and broken mappings. */
class ThemeContrastTest {

    private fun linearize(channel: Float): Double =
        if (channel <= 0.03928f) channel / 12.92 else ((channel + 0.055) / 1.055).pow(2.4)

    private fun luminance(color: Color): Double =
        0.2126 * linearize(color.red) + 0.7152 * linearize(color.green) + 0.0722 * linearize(color.blue)

    private fun contrast(a: Color, b: Color): Double {
        val la = luminance(a)
        val lb = luminance(b)
        return (max(la, lb) + 0.05) / (min(la, lb) + 0.05)
    }

    @Test fun allAppThemes_meetWcagAaContrastOnTextContainersAndAccents() {
        for (theme in AppTheme.entries) {
            val s = ThemeConfig.getColorScheme(theme)
            val pairs = listOf(
                "onBackground/background" to (s.onBackground to s.background to 7.0),
                "onSurface/surface" to (s.onSurface to s.surface to 7.0),
                "onSurfaceVariant/surface" to (s.onSurfaceVariant to s.surface to 4.5),
                "onSurfaceVariant/surfaceVariant" to (s.onSurfaceVariant to s.surfaceVariant to 4.5),
                "onPrimary/primary" to (s.onPrimary to s.primary to 4.5),
                "onPrimaryContainer/primaryContainer" to (s.onPrimaryContainer to s.primaryContainer to 4.5),
                "onSecondary/secondary" to (s.onSecondary to s.secondary to 4.5),
                "onSecondaryContainer/secondaryContainer" to (s.onSecondaryContainer to s.secondaryContainer to 4.5),
                "onTertiary/tertiary" to (s.onTertiary to s.tertiary to 4.5),
                "onTertiaryContainer/tertiaryContainer" to (s.onTertiaryContainer to s.tertiaryContainer to 4.5),
                "onError/error" to (s.onError to s.error to 4.5),
                "onErrorContainer/errorContainer" to (s.onErrorContainer to s.errorContainer to 4.5),
                "primary/background" to (s.primary to s.background to 4.5),
                "primary/surface" to (s.primary to s.surface to 4.5),
                "secondary/background" to (s.secondary to s.background to 4.5),
                "secondary/surface" to (s.secondary to s.surface to 4.5)
            )
            val containers = listOf(
                s.surfaceContainerLowest, s.surfaceContainerLow, s.surfaceContainer,
                s.surfaceContainerHigh, s.surfaceContainerHighest
            ).flatMapIndexed { i, c ->
                listOf(
                    "onSurface/container$i" to (s.onSurface to c to 7.0),
                    "onSurfaceVariant/container$i" to (s.onSurfaceVariant to c to 4.5),
                    "primary/container$i" to (s.primary to c to 4.5)
                )
            } + ("inversePrimary/inverseSurface" to (s.inversePrimary to s.inverseSurface to 4.5))
            for ((label, spec) in pairs + containers) {
                val (fg, bg) = spec.first
                val minRatio = spec.second
                val ratio = contrast(fg, bg)
                assertTrue(
                    "$theme $label contrast ${"%.2f".format(ratio)} < $minRatio",
                    ratio >= minRatio
                )
            }
        }
    }

    @Test fun allReaderPresets_meetWcagAaaReadingContrast_andMapLegacyKeys() {
        for (preset in ReaderThemePreset.entries) {
            if (preset.background != null && preset.text != null) {
                val ratio = contrast(preset.text, preset.background)
                assertTrue("Reader preset ${preset.label} contrast ${"%.2f".format(ratio)} < 7.0", ratio >= 7.0)
            }
        }
        assertEquals(ReaderThemePreset.AUTO, ReaderThemePreset.fromPreference("follow_app"))
        assertEquals(ReaderThemePreset.AUTO, ReaderThemePreset.fromPreference("auto"))
        assertEquals(ReaderThemePreset.CHARCOAL, ReaderThemePreset.fromPreference("dark"))
        assertEquals(ReaderThemePreset.CHARCOAL, ReaderThemePreset.fromPreference("charcoal"))
        assertEquals(ReaderThemePreset.EINK, ReaderThemePreset.fromPreference("eink"))
    }
}
