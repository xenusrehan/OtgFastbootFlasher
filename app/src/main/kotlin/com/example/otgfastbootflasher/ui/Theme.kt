package com.example.otgfastbootflasher.ui

import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

private val LightColors = lightColorScheme(
    primary = Color(0xFF1F3A8A),
    onPrimary = Color(0xFFFFFFFF),
    secondary = Color(0xFF475569),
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
    secondary = Color(0xFFB6C2D2),
    background = Color(0xFF0B1220),
    surface = Color(0xFF111A2B),
    surfaceVariant = Color(0xFF1B2638),
    onSurface = Color(0xFFE5EAF3),
    onSurfaceVariant = Color(0xFFC3CEDD),
    error = Color(0xFFFFA3A3),
)

@Composable
fun OtgTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = if (isSystemInDarkTheme()) DarkColors else LightColors, content = content)
}

enum class Tone { OK, WARN, BAD, NEUTRAL }

/** (container, content) colours for a status tone. Status is always also written out in words, never colour alone. */
@Composable
fun toneColors(tone: Tone): Pair<Color, Color> {
    val dark = isSystemInDarkTheme()
    return when (tone) {
        Tone.OK -> if (dark) Color(0xFF12351F) to Color(0xFF9BE7B1) else Color(0xFFDDF5E5) to Color(0xFF14532D)
        Tone.WARN -> if (dark) Color(0xFF3D2E0B) to Color(0xFFF8D88A) else Color(0xFFFFF1CC) to Color(0xFF6B4A00)
        Tone.BAD -> if (dark) Color(0xFF4A1616) to Color(0xFFFFB4B4) else Color(0xFFFDE2E2) to Color(0xFF7F1D1D)
        Tone.NEUTRAL -> if (dark) Color(0xFF243044) to Color(0xFFD5DEEC) else Color(0xFFE2E8F0) to Color(0xFF1E293B)
    }
}
