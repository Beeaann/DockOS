package io.github.beeaann.dockos.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.unit.dp
import io.github.beeaann.dockos.settings.ThemeMode

/** Restrained console palette: neutral surfaces, one accent used for focus and highlights. */
@Immutable
data class ConsolePalette(
    val isDark: Boolean,
    val background: Color,
    val surface: Color,
    val surfaceRaised: Color,
    val accent: Color,
    val onAccent: Color,
    val textPrimary: Color,
    val textSecondary: Color,
    val warning: Color,
    val good: Color,
    val scrim: Color,
)

val DarkPalette = ConsolePalette(
    isDark = true,
    background = Color(0xFF0F1418),
    surface = Color(0xFF1B2228),
    surfaceRaised = Color(0xFF263038),
    accent = Color(0xFF5CE1E6),
    onAccent = Color(0xFF0F1418),
    textPrimary = Color(0xFFF2F5F7),
    textSecondary = Color(0xFFA3AEB8),
    warning = Color(0xFFF5B947),
    good = Color(0xFF6BDB7A),
    scrim = Color(0xD90F1418),
)

val LightPalette = ConsolePalette(
    isDark = false,
    background = Color(0xFFEDF0F3),
    surface = Color(0xFFFFFFFF),
    surfaceRaised = Color(0xFFE2E7EC),
    accent = Color(0xFF0E9BA3),
    onAccent = Color(0xFFFFFFFF),
    textPrimary = Color(0xFF151A1F),
    textSecondary = Color(0xFF5B6670),
    warning = Color(0xFFB7791F),
    good = Color(0xFF2E9E46),
    scrim = Color(0xD9EDF0F3),
)

val LocalPalette = staticCompositionLocalOf { DarkPalette }

/** 5% TV safe area on a 960x540dp canvas, so nothing is lost to overscan. */
object ConsoleDimens {
    val SafeHorizontal = 48.dp
    val SafeVertical = 27.dp
    val Tile = 132.dp
    val TileFocused = 196.dp
    val TileGap = 14.dp
}

@Composable
fun DockOsTheme(mode: ThemeMode = ThemeMode.SYSTEM, content: @Composable () -> Unit) {
    val dark = when (mode) {
        ThemeMode.SYSTEM -> isSystemInDarkTheme()
        ThemeMode.LIGHT -> false
        ThemeMode.DARK -> true
    }
    val palette = if (dark) DarkPalette else LightPalette
    val scheme = if (dark) {
        darkColorScheme(primary = palette.accent, background = palette.background, surface = palette.surface,
            onBackground = palette.textPrimary, onSurface = palette.textPrimary)
    } else {
        lightColorScheme(primary = palette.accent, background = palette.background, surface = palette.surface,
            onBackground = palette.textPrimary, onSurface = palette.textPrimary)
    }
    CompositionLocalProvider(LocalPalette provides palette) {
        MaterialTheme(colorScheme = scheme, content = content)
    }
}
