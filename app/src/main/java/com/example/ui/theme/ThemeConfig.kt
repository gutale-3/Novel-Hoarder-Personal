package com.example.ui.theme

import androidx.compose.material3.ColorScheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.lerp

enum class AppTheme(val displayName: String) {
    IMMERSIVE_UI("Immersive UI"),
    COSMIC_SLATE("Cosmic Slate"),
    CYBERPUNK("Cyberpunk Gold"),
    SAKURA_TWILIGHT("Sakura Twilight"),
    OBSIDIAN_ABYSS("Obsidian Abyss"),
    WARM_SEPIA("Warm Sepia"),
    PRISTINE_PAPER("Pristine Paper (Light)"),
    CLASSIC_LIGHT("Classic Light")
}

/**
 * Complete, WCAG-verified Material 3 color schemes for all 8 app themes.
 * Every theme defines primary, secondary, tertiary, error, and surface container pairs explicitly
 * so no default Material lilac leaks onto chips, banners, or tonal buttons.
 */
object ThemeConfig {

    /** Cards, menus, dialogs and sheets in the theme's own shades instead of Material's default lilac-grey. */
    private fun ColorScheme.withOwnContainers(): ColorScheme = copy(
        surfaceContainerLowest = background,
        surfaceContainerLow = surface,
        surfaceContainer = lerp(surface, surfaceVariant, 0.5f),
        surfaceContainerHigh = surfaceVariant,
        surfaceContainerHighest = lerp(surfaceVariant, outlineVariant, 0.3f),
        surfaceBright = lerp(surfaceVariant, outlineVariant, 0.3f),
        surfaceDim = background,
        surfaceTint = primary,
        inverseSurface = onSurface,
        inverseOnSurface = surface,
        inversePrimary = primaryContainer
    )

    // 0. Immersive UI (Refined slate dark + soft sky blue & teal accents)
    val ImmersiveUiScheme = darkColorScheme(
        primary = Color(0xFF9ECAFF),
        onPrimary = Color(0xFF003258),
        primaryContainer = Color(0xFF00497D),
        onPrimaryContainer = Color(0xFFD1E4FF),
        secondary = Color(0xFF80CBC4),
        onSecondary = Color(0xFF003733),
        secondaryContainer = Color(0xFF1C3A39),
        onSecondaryContainer = Color(0xFFC8EFEA),
        tertiary = Color(0xFFF0C078),
        onTertiary = Color(0xFF3F2700),
        tertiaryContainer = Color(0xFF4D3514),
        onTertiaryContainer = Color(0xFFFFE4B8),
        error = Color(0xFFFFB4AB),
        onError = Color(0xFF690005),
        errorContainer = Color(0xFF73181B),
        onErrorContainer = Color(0xFFFFDAD6),
        background = Color(0xFF0E1114),
        onBackground = Color(0xFFE6E9EE),
        surface = Color(0xFF15191E),
        onSurface = Color(0xFFE6E9EE),
        surfaceVariant = Color(0xFF1E242B),
        onSurfaceVariant = Color(0xFFA5AEBC),
        outline = Color(0xFF485260),
        outlineVariant = Color(0xFF2B323C)
    ).withOwnContainers()

    // 1. Cosmic Slate (Deep teal-slate + emerald & glacier accents)
    val CosmicSlateScheme = darkColorScheme(
        primary = Color(0xFF4FD4B5),
        onPrimary = Color(0xFF00382C),
        primaryContainer = Color(0xFF0F4F41),
        onPrimaryContainer = Color(0xFFBDF7E7),
        secondary = Color(0xFF8CC6DB),
        onSecondary = Color(0xFF003544),
        secondaryContainer = Color(0xFF1B3B46),
        onSecondaryContainer = Color(0xFFCBEBF7),
        tertiary = Color(0xFFE5C185),
        onTertiary = Color(0xFF3E2A06),
        tertiaryContainer = Color(0xFF4C3818),
        onTertiaryContainer = Color(0xFFFCE5BC),
        error = Color(0xFFFFB4AB),
        onError = Color(0xFF690005),
        errorContainer = Color(0xFF73181B),
        onErrorContainer = Color(0xFFFFDAD6),
        background = Color(0xFF0F1415),
        onBackground = Color(0xFFE5EFEF),
        surface = Color(0xFF151C1E),
        onSurface = Color(0xFFE5EFEF),
        surfaceVariant = Color(0xFF1E282B),
        onSurfaceVariant = Color(0xFF9EB4B4),
        outline = Color(0xFF44585B),
        outlineVariant = Color(0xFF273437)
    ).withOwnContainers()

    // 2. Cyberpunk Gold (Charcoal obsidian + warm amber gold & crisp cyan; readable neutral text)
    val CyberpunkScheme = darkColorScheme(
        primary = Color(0xFFFFC233),
        onPrimary = Color(0xFF2B1D00),
        primaryContainer = Color(0xFF573D00),
        onPrimaryContainer = Color(0xFFFFE4A3),
        secondary = Color(0xFF6ADCE8),
        onSecondary = Color(0xFF00363C),
        secondaryContainer = Color(0xFF143D44),
        onSecondaryContainer = Color(0xFFC4F5FA),
        tertiary = Color(0xFFFFA87A),
        onTertiary = Color(0xFF4B1D00),
        tertiaryContainer = Color(0xFF5A2B12),
        onTertiaryContainer = Color(0xFFFFDBC8),
        error = Color(0xFFFFB4AB),
        onError = Color(0xFF690005),
        errorContainer = Color(0xFF73181B),
        onErrorContainer = Color(0xFFFFDAD6),
        background = Color(0xFF0A0A0C),
        onBackground = Color(0xFFEFECE6),
        surface = Color(0xFF131317),
        onSurface = Color(0xFFEFECE6),
        surfaceVariant = Color(0xFF1E1D23),
        onSurfaceVariant = Color(0xFFB4AFA4),
        outline = Color(0xFF544E3F),
        outlineVariant = Color(0xFF2E2B24)
    ).withOwnContainers()

    // 3. Sakura Twilight (Midnight plum + sakura rose & soft iris)
    val SakuraTwilightScheme = darkColorScheme(
        primary = Color(0xFFF7A3C0),
        onPrimary = Color(0xFF4D0F28),
        primaryContainer = Color(0xFF6E2040),
        onPrimaryContainer = Color(0xFFFFD9E5),
        secondary = Color(0xFFC9B2F0),
        onSecondary = Color(0xFF311F57),
        secondaryContainer = Color(0xFF3F2E61),
        onSecondaryContainer = Color(0xFFEAE0FF),
        tertiary = Color(0xFFF4BE9A),
        onTertiary = Color(0xFF48230A),
        tertiaryContainer = Color(0xFF5A3219),
        onTertiaryContainer = Color(0xFFFFE0CC),
        error = Color(0xFFFFB4AB),
        onError = Color(0xFF690005),
        errorContainer = Color(0xFF73181B),
        onErrorContainer = Color(0xFFFFDAD6),
        background = Color(0xFF120C13),
        onBackground = Color(0xFFF2E7F3),
        surface = Color(0xFF1A121C),
        onSurface = Color(0xFFF2E7F3),
        surfaceVariant = Color(0xFF251B28),
        onSurfaceVariant = Color(0xFFC0ABC3),
        outline = Color(0xFF5D4861),
        outlineVariant = Color(0xFF362839)
    ).withOwnContainers()

    // 4. Obsidian Abyss (True OLED pure black + crisp ice blue)
    val ObsidianAbyssScheme = darkColorScheme(
        primary = Color(0xFF80D8FF),
        onPrimary = Color(0xFF00344B),
        primaryContainer = Color(0xFF004C6D),
        onPrimaryContainer = Color(0xFFCBEFFF),
        secondary = Color(0xFFA8C7FA),
        onSecondary = Color(0xFF0A2E5C),
        secondaryContainer = Color(0xFF1D3759),
        onSecondaryContainer = Color(0xFFD8E6FF),
        tertiary = Color(0xFFE9CA7E),
        onTertiary = Color(0xFF3E2C00),
        tertiaryContainer = Color(0xFF4E3A0D),
        onTertiaryContainer = Color(0xFFFDE8B4),
        error = Color(0xFFFFB4AB),
        onError = Color(0xFF690005),
        errorContainer = Color(0xFF73181B),
        onErrorContainer = Color(0xFFFFDAD6),
        background = Color(0xFF000000),
        onBackground = Color(0xFFF4F7FA),
        surface = Color(0xFF0C0E11),
        onSurface = Color(0xFFF4F7FA),
        surfaceVariant = Color(0xFF171B21),
        onSurfaceVariant = Color(0xFFA4AFBC),
        outline = Color(0xFF454E5A),
        outlineVariant = Color(0xFF242A32)
    ).withOwnContainers()

    // 5. Warm Sepia (Cozy dark espresso + amber parchment & sage accents)
    val WarmSepiaScheme = darkColorScheme(
        primary = Color(0xFFEBB06A),
        onPrimary = Color(0xFF3A2000),
        primaryContainer = Color(0xFF5C3A14),
        onPrimaryContainer = Color(0xFFFFE2C0),
        secondary = Color(0xFFB2C99A),
        onSecondary = Color(0xFF1E3110),
        secondaryContainer = Color(0xFF304221),
        onSecondaryContainer = Color(0xFFD7EBC2),
        tertiary = Color(0xFFE89F84),
        onTertiary = Color(0xFF481B0C),
        tertiaryContainer = Color(0xFF5B2B1B),
        onTertiaryContainer = Color(0xFFFFDBD0),
        error = Color(0xFFFFB4AB),
        onError = Color(0xFF690005),
        errorContainer = Color(0xFF73181B),
        onErrorContainer = Color(0xFFFFDAD6),
        background = Color(0xFF16110E),
        onBackground = Color(0xFFEFE3DA),
        surface = Color(0xFF1F1814),
        onSurface = Color(0xFFEFE3DA),
        surfaceVariant = Color(0xFF2A211C),
        onSurfaceVariant = Color(0xFFC3B0A3),
        outline = Color(0xFF5E4B3F),
        outlineVariant = Color(0xFF3B2E26)
    ).withOwnContainers()

    // 6. Pristine Paper (Editorial warm off-white book paper + deep ink & stone accents)
    val PristinePaperScheme = lightColorScheme(
        primary = Color(0xFF232220),
        onPrimary = Color(0xFFFFFFFF),
        primaryContainer = Color(0xFFE3E0D8),
        onPrimaryContainer = Color(0xFF181715),
        secondary = Color(0xFF415459),
        onSecondary = Color(0xFFFFFFFF),
        secondaryContainer = Color(0xFFDCE4E6),
        onSecondaryContainer = Color(0xFF1A282B),
        tertiary = Color(0xFF7A4B2A),
        onTertiary = Color(0xFFFFFFFF),
        tertiaryContainer = Color(0xFFF3E0D2),
        onTertiaryContainer = Color(0xFF331B0A),
        error = Color(0xFFB3261E),
        onError = Color(0xFFFFFFFF),
        errorContainer = Color(0xFFF9DEDC),
        onErrorContainer = Color(0xFF410E0B),
        background = Color(0xFFFCFBF8),
        onBackground = Color(0xFF181715),
        surface = Color(0xFFF5F3EE),
        onSurface = Color(0xFF181715),
        surfaceVariant = Color(0xFFEAE7DF),
        onSurfaceVariant = Color(0xFF4D4A43),
        outline = Color(0xFF7B766C),
        outlineVariant = Color(0xFFD2CEC4)
    ).withOwnContainers()

    // 7. Classic Light (Clean modern light + cobalt blue & deep teal accents)
    val ClassicLightScheme = lightColorScheme(
        primary = Color(0xFF0058A8),
        onPrimary = Color(0xFFFFFFFF),
        primaryContainer = Color(0xFFD6E7FF),
        onPrimaryContainer = Color(0xFF001C3B),
        secondary = Color(0xFF006663),
        onSecondary = Color(0xFFFFFFFF),
        secondaryContainer = Color(0xFFCBEBE9),
        onSecondaryContainer = Color(0xFF00201F),
        tertiary = Color(0xFF855200),
        onTertiary = Color(0xFFFFFFFF),
        tertiaryContainer = Color(0xFFFFE2B8),
        onTertiaryContainer = Color(0xFF2B1700),
        error = Color(0xFFB3261E),
        onError = Color(0xFFFFFFFF),
        errorContainer = Color(0xFFF9DEDC),
        onErrorContainer = Color(0xFF410E0B),
        background = Color(0xFFFAFBFD),
        onBackground = Color(0xFF1A1C20),
        surface = Color(0xFFFFFFFF),
        onSurface = Color(0xFF1A1C20),
        surfaceVariant = Color(0xFFEEF1F7),
        onSurfaceVariant = Color(0xFF464B55),
        outline = Color(0xFF747A86),
        outlineVariant = Color(0xFFD5DAE4)
    ).withOwnContainers()

    fun getColorScheme(theme: AppTheme): ColorScheme {
        return when (theme) {
            AppTheme.IMMERSIVE_UI -> ImmersiveUiScheme
            AppTheme.COSMIC_SLATE -> CosmicSlateScheme
            AppTheme.CYBERPUNK -> CyberpunkScheme
            AppTheme.SAKURA_TWILIGHT -> SakuraTwilightScheme
            AppTheme.OBSIDIAN_ABYSS -> ObsidianAbyssScheme
            AppTheme.WARM_SEPIA -> WarmSepiaScheme
            AppTheme.PRISTINE_PAPER -> PristinePaperScheme
            AppTheme.CLASSIC_LIGHT -> ClassicLightScheme
        }
    }
}
