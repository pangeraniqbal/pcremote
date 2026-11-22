package com.pcremote

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.SliderColors
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

// Palet: abu tua + putih. Satu-satunya warna lain: merah lembut (aksi berbahaya) dan hijau (terhubung).
val Bg = Color(0xFF1B1C1F)
val Surf = Color(0xFF26282C)
val Surf2 = Color(0xFF303338)
val Line = Color(0xFF42454B)
val Ink = Color(0xFFF2F2F3)
val Muted = Color(0xFF9A9EA6)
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
    outline = Line, outlineVariant = Line,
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
