package com.example.otgfastbootflasher.ui

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext

// Built-in palette (blue with a cyan accent): used on Android 11 and older, and whenever "Use wallpaper colours" is switched off.
// The container roles are set explicitly so selected chips and drawer items match this palette instead of the
// Material baseline purple.
private val LightColors = lightColorScheme(
    primary = Color(0xFF1F3A8A),
    onPrimary = Color(0xFFFFFFFF),
    primaryContainer = Color(0xFFDCE6FF),
    onPrimaryContainer = Color(0xFF0B1B4D),
    secondary = Color(0xFF475569),
    tertiary = Color(0xFF0E7490),
    onTertiary = Color(0xFFFFFFFF),
    tertiaryContainer = Color(0xFFCFF3FA),
    onTertiaryContainer = Color(0xFF083344),
    secondaryContainer = Color(0xFFE2E8F0),
    onSecondaryContainer = Color(0xFF1E293B),
    background = Color(0xFFF8FAFC),
    surface = Color(0xFFFFFFFF),
    surfaceVariant = Color(0xFFEEF2F7),
    onSurface = Color(0xFF0F172A),
    onSurfaceVariant = Color(0xFF334155),
    error = Color(0xFFB91C1C),
)

private val DarkColors = darkColorScheme(
    primary = Color(0xFF9DB4FF),
    onPrimary = Color(0xFF0B1B4D),
    primaryContainer = Color(0xFF22397A),
    onPrimaryContainer = Color(0xFFDCE6FF),
    secondary = Color(0xFFB6C2D2),
    tertiary = Color(0xFF67E8F9),
    onTertiary = Color(0xFF083344),
    tertiaryContainer = Color(0xFF0E4A5C),
    onTertiaryContainer = Color(0xFFCFF3FA),
    secondaryContainer = Color(0xFF243044),
    onSecondaryContainer = Color(0xFFD5DEEC),
    background = Color(0xFF070B14),
    surface = Color(0xFF0D1424),
    surfaceVariant = Color(0xFF141D31),
    onSurface = Color(0xFFE5EAF3),
    onSurfaceVariant = Color(0xFFC3CEDD),
    error = Color(0xFFFFA3A3),
)

/**
 * [dynamicColor] = Material You: on Android 12 (API 31) and newer the colours come from the wallpaper. Below that, or when
 * switched off, the built-in palette above is used. The status colours in [toneColors] never follow the wallpaper.
 */
@Composable
fun OtgTheme(dynamicColor: Boolean = true, content: @Composable () -> Unit) {
    val dark = isSystemInDarkTheme()
    val colorScheme = when {
        dynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
            val context = LocalContext.current
            if (dark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        }
        dark -> DarkColors
        else -> LightColors
    }
    MaterialTheme(colorScheme = colorScheme, content = content)
}

enum class Tone { OK, WARN, BAD, NEUTRAL }

/**
 * (container, content) colours for a status tone. Status is always also written out in words, never colour alone.
 * OK, WARN and BAD are fixed on purpose: a wallpaper-derived "warning" colour could look like a success colour.
 * NEUTRAL follows the theme.
 */
@Composable
fun toneColors(tone: Tone): Pair<Color, Color> {
    val dark = isSystemInDarkTheme()
    return when (tone) {
        Tone.OK -> if (dark) Color(0xFF12351F) to Color(0xFF9BE7B1) else Color(0xFFDDF5E5) to Color(0xFF14532D)
        Tone.WARN -> if (dark) Color(0xFF3D2E0B) to Color(0xFFF8D88A) else Color(0xFFFFF1CC) to Color(0xFF6B4A00)
        Tone.BAD -> if (dark) Color(0xFF4A1616) to Color(0xFFFFB4B4) else Color(0xFFFDE2E2) to Color(0xFF7F1D1D)
        Tone.NEUTRAL -> MaterialTheme.colorScheme.secondaryContainer to MaterialTheme.colorScheme.onSecondaryContainer
    }
}
