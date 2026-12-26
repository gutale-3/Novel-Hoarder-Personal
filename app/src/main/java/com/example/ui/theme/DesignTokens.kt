package com.example.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp

/** Shared spacing, corner radius, and reader-theme tokens so every screen shares one visual rhythm. */
object DesignTokens {
    val RadiusSm = 10.dp
    val RadiusMd = 14.dp
    val RadiusLg = 20.dp

    val ShapeSm = RoundedCornerShape(RadiusSm)
    val ShapeMd = RoundedCornerShape(RadiusMd)
    val ShapeLg = RoundedCornerShape(RadiusLg)

    val ScreenPaddingH = 16.dp
    val CardPadding = 16.dp
    val SectionGap = 16.dp
    val ItemGap = 10.dp
}

/**
 * Single source of truth for reader page themes across Settings, the in-reader Style dialog,
 * and [com.example.ui.screens.ReaderScreen], mapping legacy preference keys cleanly.
 */
enum class ReaderThemePreset(
    val key: String,
    val label: String,
    val background: Color?,
    val text: Color?
) {
    AUTO("auto", "Follow App", null, null),
    LIGHT("light", "Paper Light", Color(0xFFFCFBF9), Color(0xFF1E1E1E)),
    SEPIA("sepia", "Warm Sepia", Color(0xFFF4ECD8), Color(0xFF4A3728)),
    CHARCOAL("charcoal", "Charcoal", Color(0xFF262729), Color(0xFFDCDCDC)),
    OLED("oled", "Pure Black", Color(0xFF000000), Color(0xFFE4E4E4)),
    EINK("eink", "E-Ink", Color(0xFFFFFFFF), Color(0xFF000000));

    companion object {
        fun fromPreference(raw: String?): ReaderThemePreset = when (raw?.trim()?.lowercase()) {
            null, "", "auto", "default", "follow_app" -> AUTO
            "light" -> LIGHT
            "sepia" -> SEPIA
            "charcoal", "dark" -> CHARCOAL
            "oled" -> OLED
            "eink" -> EINK
            else -> AUTO
        }
    }
}
