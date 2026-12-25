package com.omnibud.app.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.em
import androidx.compose.ui.unit.sp

/**
 * OmniBud industrial-minimalist palette (Braun / Teenage Engineering inspired).
 * Strictly derived from the 8 core tokens — zero Material purple/blue defaults.
 */
object OmniColors {
    val BgBlack = Color(0xFF000000)         // Pure OLED black canvas
    val SurfaceDark = Color(0xFF0D1113)     // Tactile module card surface
    val SurfaceElevated = Color(0xFF161D20) // Pressed states, tracks, active rows
    val OmniEmerald = Color(0xFF04724D)     // Active streaming accent & primary action
    val OmniMint = Color(0xFFB8DBD9)        // Slider thumbs, active switches, peaks
    val OmniSlate = Color(0xFF586F7C)       // 1dp borders, inactive switches, idle logo
    val OmniWhite = Color(0xFFF4F4F9)       // Primary text & icons
    val OmniMuted = Color(0xFF9EB0B8)       // Secondary text, MACs, metadata
}

private val OmniDarkColorScheme = darkColorScheme(
    primary = OmniColors.OmniEmerald,
    onPrimary = OmniColors.OmniWhite,
    primaryContainer = OmniColors.OmniEmerald,
    onPrimaryContainer = OmniColors.OmniWhite,
    secondary = OmniColors.OmniMint,
    onSecondary = OmniColors.BgBlack,
    secondaryContainer = OmniColors.SurfaceElevated,
    onSecondaryContainer = OmniColors.OmniMint,
    tertiary = OmniColors.OmniSlate,
    onTertiary = OmniColors.OmniWhite,
    background = OmniColors.BgBlack,
    onBackground = OmniColors.OmniWhite,
    surface = OmniColors.SurfaceDark,
    onSurface = OmniColors.OmniWhite,
    surfaceVariant = OmniColors.SurfaceElevated,
    onSurfaceVariant = OmniColors.OmniMuted,
    outline = OmniColors.OmniSlate,
    outlineVariant = OmniColors.OmniSlate.copy(alpha = 0.5f),
    error = OmniColors.OmniMint,
    onError = OmniColors.BgBlack
)

val OmniMonoFamily: FontFamily = FontFamily.Monospace

val OmniTypography = Typography(
    headlineSmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 22.sp,
        lineHeight = 28.sp,
        letterSpacing = (-0.01).em,
        color = OmniColors.OmniWhite
    ),
    titleMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 15.sp,
        lineHeight = 20.sp,
        letterSpacing = (-0.01).em,
        color = OmniColors.OmniWhite
    ),
    bodyMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Normal,
        fontSize = 13.sp,
        lineHeight = 18.sp,
        letterSpacing = (-0.01).em,
        color = OmniColors.OmniWhite
    ),
    bodySmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Normal,
        fontSize = 12.sp,
        lineHeight = 16.sp,
        letterSpacing = (-0.01).em,
        color = OmniColors.OmniMuted
    ),
    labelSmall = TextStyle(
        fontFamily = OmniMonoFamily,
        fontWeight = FontWeight.Medium,
        fontSize = 11.sp,
        lineHeight = 14.sp,
        letterSpacing = 0.06.em,
        color = OmniColors.OmniMuted
    )
)

@Composable
fun OmniBudTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = OmniDarkColorScheme,
        typography = OmniTypography,
        content = content
    )
}
