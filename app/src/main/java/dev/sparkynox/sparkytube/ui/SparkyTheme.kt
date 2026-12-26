/*
 * Ported from LunoMusic's theme, which follows the ArchiveTune approach (GPL-3.0, (c) Rukamori,
 * github.com/rukamori): Material You colors, expressive motion scheme and Poppins typography.
 * Extended with 4 live-switchable SparkyTube UI theme presets (Obsidian, Glass Pro, Minimal, Pastel Anime).
 */
package dev.sparkynox.sparkytube.ui

import android.os.Build
import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.ExperimentalMaterial3ExpressiveApi
import androidx.compose.material3.MaterialExpressiveTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MotionScheme
import androidx.compose.material3.Surface
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.unit.dp
import dev.sparkynox.sparkytube.settings.SettingsPrefs
import dev.sparkynox.sparkytube.settings.UiPrefs
import dev.sparkynox.sparkytube.ui.at.AppTypography

object UiStyleIds {
    const val THEME_OBSIDIAN = "OBSIDIAN"
    const val THEME_GLASS = "GLASS"
    const val THEME_MINIMAL = "MINIMAL"
    const val THEME_PASTEL = "PASTEL_ANIME"

    const val CARD_ROUNDED = "ROUNDED_CARD"
    const val CARD_COMPACT = "COMPACT_LIST"
    const val CARD_EDGE = "EDGE_TO_EDGE"

    const val NAV_FLOATING = "FLOATING_PILL"
    const val NAV_CLASSIC = "CLASSIC_BAR"

    val themeOptions = listOf(
        THEME_OBSIDIAN to "Obsidian M3",
        THEME_GLASS to "Glass Pro",
        THEME_MINIMAL to "Minimal YT",
        THEME_PASTEL to "Pastel Anime",
    )

    val cardOptions = listOf(
        CARD_ROUNDED to "Rounded cards",
        CARD_COMPACT to "Compact list",
        CARD_EDGE to "Edge-to-edge",
    )

    val navOptions = listOf(
        NAV_FLOATING to "Floating pill",
        NAV_CLASSIC to "Classic bar",
    )
}

// 1. Sleek Obsidian & Expressive M3 (default)
private val ObsidianDark = darkColorScheme(
    primary = Color(0xFFFF3B3B),
    onPrimary = Color(0xFF3A0000),
    primaryContainer = Color(0xFF7A1F1F),
    onPrimaryContainer = Color(0xFFFFDAD6),
    secondary = Color(0xFFE7BDB8),
    onSecondary = Color(0xFF442926),
    secondaryContainer = Color(0xFF5D3F3B),
    onSecondaryContainer = Color(0xFFFFDAD6),
    tertiary = Color(0xFFFFB74D),
    onTertiary = Color(0xFF3A2300),
    tertiaryContainer = Color(0xFF54350A),
    onTertiaryContainer = Color(0xFFFFE0B2),
    background = Color(0xFF0A0A0A),
    onBackground = Color(0xFFF5F5F5),
    surface = Color(0xFF0A0A0A),
    onSurface = Color(0xFFF5F5F5),
    surfaceVariant = Color(0xFF262626),
    onSurfaceVariant = Color(0xFFA0A0A6),
    surfaceContainerLowest = Color(0xFF050505),
    surfaceContainerLow = Color(0xFF101012),
    surfaceContainer = Color(0xFF151518),
    surfaceContainerHigh = Color(0xFF1E1E22),
    surfaceContainerHighest = Color(0xFF28282E),
    outline = Color(0xFF6E6E75),
    outlineVariant = Color(0xFF2E2E35),
    error = Color(0xFFFFB4AB),
)

private val ObsidianLight = lightColorScheme(
    primary = Color(0xFFD92626),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFF7CECE),
    onPrimaryContainer = Color(0xFF410002),
    secondary = Color(0xFF775652),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFFFDAD6),
    onSecondaryContainer = Color(0xFF2C1512),
    background = Color(0xFFF3F4F8),
    onBackground = Color(0xFF121216),
    surface = Color(0xFFF3F4F8),
    onSurface = Color(0xFF121216),
    surfaceVariant = Color(0xFFE7E9F0),
    onSurfaceVariant = Color(0xFF555964),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFF8F9FC),
    surfaceContainer = Color(0xFFFFFFFF),
    surfaceContainerHigh = Color(0xFFECEEF4),
    surfaceContainerHighest = Color(0xFFE0E3EC),
    outline = Color(0xFF7B8089),
    outlineVariant = Color(0xFFD6DAE3),
    error = Color(0xFFBA1A1A),
)

// 2. Glassmorphism / Luno Glass Pro (cool midnight + cyan/indigo glow)
private val GlassDark = darkColorScheme(
    primary = Color(0xFF5CE1E6),
    onPrimary = Color(0xFF003236),
    primaryContainer = Color(0xFF114B52),
    onPrimaryContainer = Color(0xFFBEF6F9),
    secondary = Color(0xFFA5B4FC),
    onSecondary = Color(0xFF172052),
    secondaryContainer = Color(0xFF273163),
    onSecondaryContainer = Color(0xFFDDE3FF),
    tertiary = Color(0xFFF472B6),
    onTertiary = Color(0xFF450B29),
    tertiaryContainer = Color(0xFF601B40),
    onTertiaryContainer = Color(0xFFFFD8EC),
    background = Color(0xFF070B12),
    onBackground = Color(0xFFEEF4FF),
    surface = Color(0xFF070B12),
    onSurface = Color(0xFFEEF4FF),
    surfaceVariant = Color(0xFF1B2436),
    onSurfaceVariant = Color(0xFF99AAC4),
    surfaceContainerLowest = Color(0xFF04070C),
    surfaceContainerLow = Color(0xFF0C121D),
    surfaceContainer = Color(0xFF121A28),
    surfaceContainerHigh = Color(0xFF1A2538),
    surfaceContainerHighest = Color(0xFF23314A),
    outline = Color(0xFF5A6D8A),
    outlineVariant = Color(0xFF2D3C55),
    error = Color(0xFFFFB4AB),
)

private val GlassLight = lightColorScheme(
    primary = Color(0xFF007B83),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFCCF3F6),
    onPrimaryContainer = Color(0xFF002022),
    secondary = Color(0xFF4F46E5),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFE0E7FF),
    onSecondaryContainer = Color(0xFF1E1B4B),
    background = Color(0xFFEDF3FA),
    onBackground = Color(0xFF0F172A),
    surface = Color(0xFFEDF3FA),
    onSurface = Color(0xFF0F172A),
    surfaceVariant = Color(0xFFDCE6F2),
    onSurfaceVariant = Color(0xFF475569),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFF4F8FD),
    surfaceContainer = Color(0xF0FFFFFF),
    surfaceContainerHigh = Color(0xFFE3ECF7),
    surfaceContainerHighest = Color(0xFFD5E1F0),
    outline = Color(0xFF64748B),
    outlineVariant = Color(0xFFCBD5E1),
    error = Color(0xFFBA1A1A),
)

// 3. Ultra-Clean Minimal YT Pro
private val MinimalDark = darkColorScheme(
    primary = Color(0xFFFF4E45),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFF3A1A1A),
    onPrimaryContainer = Color(0xFFFFDAD6),
    secondary = Color(0xFFC8C8C8),
    onSecondary = Color(0xFF1A1A1A),
    secondaryContainer = Color(0xFF2A2A2A),
    onSecondaryContainer = Color(0xFFEDEDED),
    background = Color(0xFF0F0F0F),
    onBackground = Color(0xFFF1F1F1),
    surface = Color(0xFF0F0F0F),
    onSurface = Color(0xFFF1F1F1),
    surfaceVariant = Color(0xFF222222),
    onSurfaceVariant = Color(0xFFAAAAAA),
    surfaceContainerLowest = Color(0xFF090909),
    surfaceContainerLow = Color(0xFF121212),
    surfaceContainer = Color(0xFF161616),
    surfaceContainerHigh = Color(0xFF212121),
    surfaceContainerHighest = Color(0xFF2B2B2B),
    outline = Color(0xFF666666),
    outlineVariant = Color(0xFF292929),
    error = Color(0xFFFFB4AB),
)

private val MinimalLight = lightColorScheme(
    primary = Color(0xFFE62117),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFFFE5E3),
    onPrimaryContainer = Color(0xFF3D0000),
    secondary = Color(0xFF606060),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFF2F2F2),
    onSecondaryContainer = Color(0xFF0F0F0F),
    background = Color(0xFFFFFFFF),
    onBackground = Color(0xFF0F0F0F),
    surface = Color(0xFFFFFFFF),
    onSurface = Color(0xFF0F0F0F),
    surfaceVariant = Color(0xFFF2F2F2),
    onSurfaceVariant = Color(0xFF606060),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFFAFAFA),
    surfaceContainer = Color(0xFFF7F7F7),
    surfaceContainerHigh = Color(0xFFEFEFEF),
    surfaceContainerHighest = Color(0xFFE5E5E5),
    outline = Color(0xFF909090),
    outlineVariant = Color(0xFFE2E2E2),
    error = Color(0xFFBA1A1A),
)

// 4. Soft Pastel Anime (velvety plum + sakura pink + lavender — matches the anime app icons)
private val PastelDark = darkColorScheme(
    primary = Color(0xFFFF7AB6),
    onPrimary = Color(0xFF3D0020),
    primaryContainer = Color(0xFF5A2242),
    onPrimaryContainer = Color(0xFFFFD8EC),
    secondary = Color(0xFFC4A5FF),
    onSecondary = Color(0xFF2B1359),
    secondaryContainer = Color(0xFF372459),
    onSecondaryContainer = Color(0xFFEADBFF),
    tertiary = Color(0xFF9AE6E0),
    onTertiary = Color(0xFF003734),
    tertiaryContainer = Color(0xFF194B48),
    onTertiaryContainer = Color(0xFFC8F7F3),
    background = Color(0xFF100B16),
    onBackground = Color(0xFFF7EEFB),
    surface = Color(0xFF100B16),
    onSurface = Color(0xFFF7EEFB),
    surfaceVariant = Color(0xFF2B2038),
    onSurfaceVariant = Color(0xFFB7A5C7),
    surfaceContainerLowest = Color(0xFF09060D),
    surfaceContainerLow = Color(0xFF150E1E),
    surfaceContainer = Color(0xFF1B1325),
    surfaceContainerHigh = Color(0xFF261C34),
    surfaceContainerHighest = Color(0xFF322543),
    outline = Color(0xFF7B6790),
    outlineVariant = Color(0xFF3B2C4D),
    error = Color(0xFFFFB4AB),
)

private val PastelLight = lightColorScheme(
    primary = Color(0xFFD94B8C),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFFFD9EA),
    onPrimaryContainer = Color(0xFF3D0020),
    secondary = Color(0xFF7B5CD6),
    onSecondary = Color(0xFFFFFFFF),
    secondaryContainer = Color(0xFFEBE2FF),
    onSecondaryContainer = Color(0xFF22005D),
    background = Color(0xFFFBF5FA),
    onBackground = Color(0xFF1F1624),
    surface = Color(0xFFFBF5FA),
    onSurface = Color(0xFF1F1624),
    surfaceVariant = Color(0xFFF0E4F2),
    onSurfaceVariant = Color(0xFF6B5975),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFFFFAFD),
    surfaceContainer = Color(0xFFFFFFFF),
    surfaceContainerHigh = Color(0xFFF4EBF6),
    surfaceContainerHighest = Color(0xFFEADCEE),
    outline = Color(0xFF8C7796),
    outlineVariant = Color(0xFFDFCFE3),
    error = Color(0xFFBA1A1A),
)

private fun ColorScheme.asAmoled(): ColorScheme = copy(
    background = Color.Black,
    surface = Color.Black,
    surfaceContainerLowest = Color.Black,
    surfaceContainerLow = Color(0xFF070707),
    surfaceContainer = Color(0xFF0C0C0E),
    surfaceContainerHigh = Color(0xFF141418),
    surfaceContainerHighest = Color(0xFF1E1E24),
    outlineVariant = Color(0xFF24242A),
)

@Composable
internal fun sparkyCardBorder(): BorderStroke? {
    val cs = MaterialTheme.colorScheme
    return when (UiPrefs.uiThemeStyle) {
        UiStyleIds.THEME_GLASS -> BorderStroke(1.dp, cs.primary.copy(alpha = 0.22f))
        UiStyleIds.THEME_PASTEL -> BorderStroke(1.dp, cs.primary.copy(alpha = 0.16f))
        UiStyleIds.THEME_MINIMAL -> BorderStroke(0.75.dp, cs.outlineVariant.copy(alpha = 0.55f))
        else -> null
    }
}

internal fun sparkySwatchFor(styleId: String): List<Color> = when (styleId) {
    UiStyleIds.THEME_GLASS -> listOf(Color(0xFF070B12), Color(0xFF5CE1E6), Color(0xFFA5B4FC))
    UiStyleIds.THEME_MINIMAL -> listOf(Color(0xFF0F0F0F), Color(0xFFFF4E45), Color(0xFFB0B0B0))
    UiStyleIds.THEME_PASTEL -> listOf(Color(0xFF100B16), Color(0xFFFF7AB6), Color(0xFFC4A5FF))
    else -> listOf(Color(0xFF0A0A0A), Color(0xFFFF3B3B), Color(0xFFE7BDB8))
}

@OptIn(ExperimentalMaterial3ExpressiveApi::class)
@Composable
// background = false: no Surface, so what sits underneath (the video) stays visible. Used by the player controls.
fun SparkyTheme(fill: Boolean = true, background: Boolean = true, content: @Composable () -> Unit) {
    val ctx = LocalContext.current
    androidx.compose.runtime.LaunchedEffect(Unit) { UiPrefs.ensureLoaded(ctx) }
    // Settings > Appearance sets the app's night mode, which isSystemInDarkTheme() follows
    val dark = isSystemInDarkTheme()
    val amoled = dark && UiPrefs.amoled
    // dynamic color only when the user opted in (Android 12+)
    val dynamic = SettingsPrefs.isDynamicColorEnabled(ctx) && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S
    val style = UiPrefs.uiThemeStyle
    val baseScheme = when {
        dynamic && dark -> dynamicDarkColorScheme(ctx)
        dynamic -> dynamicLightColorScheme(ctx)
        dark -> when (style) {
            UiStyleIds.THEME_GLASS -> GlassDark
            UiStyleIds.THEME_MINIMAL -> MinimalDark
            UiStyleIds.THEME_PASTEL -> PastelDark
            else -> ObsidianDark
        }
        else -> when (style) {
            UiStyleIds.THEME_GLASS -> GlassLight
            UiStyleIds.THEME_MINIMAL -> MinimalLight
            UiStyleIds.THEME_PASTEL -> PastelLight
            else -> ObsidianLight
        }
    }
    val scheme = if (amoled) baseScheme.asAmoled() else baseScheme

    MaterialExpressiveTheme(
        colorScheme = scheme,
        motionScheme = MotionScheme.expressive(),
        typography = AppTypography,
    ) {
        if (background) {
            Surface(
                modifier = if (fill) Modifier.fillMaxSize() else Modifier,
                color = MaterialTheme.colorScheme.background,
                contentColor = MaterialTheme.colorScheme.onBackground,
                content = content,
            )
        } else {
            androidx.compose.runtime.CompositionLocalProvider(
                androidx.compose.material3.LocalContentColor provides MaterialTheme.colorScheme.onBackground,
                content = content,
            )
        }
    }
}
