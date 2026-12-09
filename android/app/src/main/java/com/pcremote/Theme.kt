package com.pcremote

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SliderColors
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

// Palet Obsidian Monokrom v17.3 (dioptimalkan untuk layar OLED 120Hz):
// Lapisan kedalaman halus Bg -> Surf -> Surf2 + hairline CardBorder; aksen warna hanya Good (aktif) & Danger (bahaya).
val Bg = Color(0xFF131417)
val Surf = Color(0xFF1C1E23)
val Surf2 = Color(0xFF272A31)
val CardBorder = Color(0xFF2D3038)
val Line = Color(0xFF3C404A)
val Ink = Color(0xFFF3F4F6)
val Muted = Color(0xFF9499A4)
val Danger = Color(0xFFE5736B)
val Good = Color(0xFF7BD389)

private val scheme = darkColorScheme(
    primary = Ink, onPrimary = Bg,
    secondary = Surf2, onSecondary = Ink,
    background = Bg, onBackground = Ink,
    surface = Surf, onSurface = Ink,
    surfaceVariant = Surf2, onSurfaceVariant = Muted,
    surfaceContainer = Surf, surfaceContainerHigh = Surf2, surfaceContainerHighest = Surf2,
    primaryContainer = Surf2, onPrimaryContainer = Ink,
    secondaryContainer = Surf2, onSecondaryContainer = Ink,
    outline = Line, outlineVariant = CardBorder,
    error = Danger, onError = Bg,
    inverseSurface = Ink, inverseOnSurface = Bg,
)

@Composable
fun AppTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = scheme, typography = Typography(), content = content)
}

@Composable
fun sliderColors(): SliderColors = SliderDefaults.colors(
    thumbColor = Ink, activeTrackColor = Ink, inactiveTrackColor = Line,
    disabledThumbColor = Line, disabledActiveTrackColor = Line, disabledInactiveTrackColor = Surf2,
)
