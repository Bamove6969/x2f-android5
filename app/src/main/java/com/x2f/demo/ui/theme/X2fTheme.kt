package com.x2f.demo.ui.theme

import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp

/**
 * 1:1 token mapping from X2F `apps/web/src/theme/tokens.css` (Night default + Day theme).
 */
@Immutable
data class X2fColors(
    val ground: Color,
    val surface: Color,
    val surfaceRaised: Color,
    val line: Color,
    val ink: Color,
    val inkMuted: Color,
    val monero: Color,
    val moneroInk: Color,
    val onMonero: Color,
    val escrow: Color,
    val good: Color,
    val caution: Color,
    val danger: Color,
    val mod: Color,
    val privateInk: Color,
    val privateBg: Color,
    val team: Color,
    val isNight: Boolean,
    /**
     * The funding QR code's light and dark modules (web trade.css `.x2f-fund-qr__light` / `__dark`): black on white in
     * both themes, so every wallet scanner reads it.
     */
    val qrLight: Color = Color(0xFFFFFFFF),
    val qrDark: Color = Color(0xFF000000),
)

val X2fNightColors = X2fColors(
    ground = Color(0xFF0E1116),
    surface = Color(0xFF171B22),
    surfaceRaised = Color(0xFF20262F),
    line = Color(0xFF6B7584),
    ink = Color(0xFFEEF1F5),
    inkMuted = Color(0xFF9AA4B2),
    monero = Color(0xFFFF6600),
    moneroInk = Color(0xFFFF6600),
    onMonero = Color(0xFF1A0E05),
    escrow = Color(0xFF4CC3D9),
    good = Color(0xFF4ADE80),
    caution = Color(0xFFF2C14E),
    danger = Color(0xFFFF6B8A),
    mod = Color(0xFFB69CFF),
    privateInk = Color(0xFFE59BF5),
    privateBg = Color(0xFF2B1F33),
    team = Color(0xFF7AA2FF),
    isNight = true,
)

val X2fDayColors = X2fColors(
    ground = Color(0xFFF5F6F8),
    surface = Color(0xFFFFFFFF),
    surfaceRaised = Color(0xFFECEEF2),
    line = Color(0xFF7A8494),
    ink = Color(0xFF12161C),
    inkMuted = Color(0xFF566070),
    monero = Color(0xFFFF6600),
    moneroInk = Color(0xFFB34800),
    onMonero = Color(0xFF1A0E05),
    escrow = Color(0xFF0A6677),
    good = Color(0xFF166534),
    caution = Color(0xFF815400),
    danger = Color(0xFFAE2152),
    mod = Color(0xFF623ECE),
    privateInk = Color(0xFF8A2A9C),
    privateBg = Color(0xFFF7EDF9),
    team = Color(0xFF2C55C5),
    isNight = false,
)

val LocalX2fColors = staticCompositionLocalOf { X2fNightColors }

val X2fTypography = Typography(
    displaySmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Bold,
        fontSize = 34.sp,
        lineHeight = 40.sp,
        letterSpacing = (-0.34).sp,
    ),
    headlineMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Bold,
        fontSize = 28.sp,
        lineHeight = 34.sp,
        letterSpacing = (-0.28).sp,
    ),
    titleMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 20.sp,
        lineHeight = 26.sp,
    ),
    bodyLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Normal,
        fontSize = 16.sp,
        lineHeight = 24.sp,
    ),
    labelMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 13.sp,
        lineHeight = 17.sp,
        letterSpacing = 0.5.sp,
    ),
)

val X2fShapes = Shapes(
    small = RoundedCornerShape(6.dp),
    medium = RoundedCornerShape(12.dp),
    large = RoundedCornerShape(16.dp),
)

@Composable
fun X2fTheme(
    night: Boolean = true,
    content: @Composable () -> Unit,
) {
    val colors = if (night) X2fNightColors else X2fDayColors
    val m3Scheme = if (night) {
        darkColorScheme(
            primary = colors.monero,
            onPrimary = colors.onMonero,
            secondary = colors.escrow,
            background = colors.ground,
            onBackground = colors.ink,
            surface = colors.surface,
            onSurface = colors.ink,
            surfaceVariant = colors.surfaceRaised,
            onSurfaceVariant = colors.inkMuted,
            outline = colors.line,
            error = colors.danger,
        )
    } else {
        lightColorScheme(
            primary = colors.monero,
            onPrimary = colors.onMonero,
            secondary = colors.escrow,
            background = colors.ground,
            onBackground = colors.ink,
            surface = colors.surface,
            onSurface = colors.ink,
            surfaceVariant = colors.surfaceRaised,
            onSurfaceVariant = colors.inkMuted,
            outline = colors.line,
            error = colors.danger,
        )
    }

    CompositionLocalProvider(LocalX2fColors provides colors) {
        MaterialTheme(
            colorScheme = m3Scheme,
            typography = X2fTypography,
            shapes = X2fShapes,
            content = content,
        )
    }
}
