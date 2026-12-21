package com.pcremote

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.SliderColors
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color

// Palet PC Remote UI V2 — iOS-Inspired OLED Dark + System Blue (#0A6CDB)
val Bg = Color(0xFF000000)                // Pure OLED black canvas
val NavBg = Color(0xFF121214)             // Bottom Tab Bar, Left SideNavRail, Fullscreen KB Dock
val Surf = Color(0xFF1C1C1E)              // Primary borderless cards, tiles, circular top buttons
val SurfClick = Color(0xFF242426)         // Trackpad clicks, Bottom Sheet & Alert Dialog surface
val ScrollStripBg = Color(0xFF262628)     // Integrated trackpad scroll strip
val Surf2 = Color(0xFF2C2C2E)             // Secondary buttons, inset 1dp dividers, mixer circle
val CardBorder = Color(0xFF2C2C2E)        // Hairline divider / subtle border
val Line = Color(0xFF3A3A3C)              // Inactive slider track, subtle chip/tile border
val SegActive = Color(0xFF48484A)         // Active segmented control pill, sheet grabber

val Accent = Color(0xFF0A6CDB)            // System Blue primary CTA & active fills
val AccentTint = Color(0xFF4DA3FF)        // Active nav icon/label, clickable blue links
val AccentBg = Color(0x3D0A6CDB)          // 24% blue pill behind active nav icon
val DeckBannerBg = Color(0xFF141A24)      // Subtle blue-tinted Deck auto-detection banner
val DeckBannerBorder = Color(0x470A6CDB)  // 28% blue border for Deck banner
val PlayingCardBg = Color(0xFF142338)     // Active soundboard tile fill
val PlayingCardBorder = Color(0xE60A6CDB) // Active soundboard tile border
val SoundBarBorder = Color(0x590A6CDB)    // 35% blue border for active soundboard bar

val Ink = Color(0xFFF5F5F7)               // Primary text & active icons
val Muted = Color(0xFF98989F)             // Secondary text, section headers, inactive nav
val ChipText = Color(0xFFD1D1D6)          // Unselected filter chip text

val Good = Color(0xFF30D158)              // StatusLED Online, iOS Switch ON, Terhubung
val Warn = Color(0xFFFF9F0A)              // Restart amber accent
val Danger = Color(0xFFFF6961)            // Destructive text/icon (Shutdown, Hapus, Keluar)
val DangerFill = Color(0xFFC4302B)        // Solid red CTA inside destructive alerts

private val scheme = darkColorScheme(
    primary = Accent, onPrimary = Ink,
    secondary = Surf2, onSecondary = Ink,
    background = Bg, onBackground = Ink,
    surface = Surf, onSurface = Ink,
    surfaceVariant = Surf2, onSurfaceVariant = Muted,
    surfaceContainer = Surf,
    surfaceContainerHigh = SurfClick,
    surfaceContainerHighest = Surf2,
    primaryContainer = Accent, onPrimaryContainer = Ink,
    secondaryContainer = Surf2, onSecondaryContainer = Ink,
    outline = Line, outlineVariant = CardBorder,
    error = Danger, onError = Ink,
    inverseSurface = Ink, inverseOnSurface = Bg,
)

@Composable
fun AppTheme(content: @Composable () -> Unit) {
    MaterialTheme(colorScheme = scheme, typography = Typography(), content = content)
}

@Composable
fun sliderColors(): SliderColors = SliderDefaults.colors(
    thumbColor = Accent, activeTrackColor = Accent, inactiveTrackColor = Line,
    disabledThumbColor = Line, disabledActiveTrackColor = Line, disabledInactiveTrackColor = Surf2,
)
