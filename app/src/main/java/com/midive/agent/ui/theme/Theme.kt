package com.midive.agent.ui.theme

import android.app.Activity
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat

data class MiDivePalette(
    val canvas: Color,
    val surface: Color,
    val border: Color,
    val ink: Color,
    val muted: Color,
    val primaryBg: Color,
    val primaryFg: Color,
    val accentBlueBg: Color,
    val accentBlueFg: Color,
    val accentGreenBg: Color,
    val accentGreenFg: Color,
    val accentAmberBg: Color,
    val accentAmberFg: Color,
    val accentRedBg: Color,
    val accentRedFg: Color
)

private val LightPalette = MiDivePalette(
    canvas = Color(0xFFF8F7F4),
    surface = Color(0xFFFFFFFF),
    border = Color(0xFFE8E6E1),
    ink = Color(0xFF141413),
    muted = Color(0xFF73726E),
    primaryBg = Color(0xFF141413),
    primaryFg = Color(0xFFF8F7F4),
    accentBlueBg = Color(0xFFE4F0FA),
    accentBlueFg = Color(0xFF1C5D8C),
    accentGreenBg = Color(0xFFEBF3EA),
    accentGreenFg = Color(0xFF2E6132),
    accentAmberBg = Color(0xFFFBF2DA),
    accentAmberFg = Color(0xFF8A5E00),
    accentRedBg = Color(0xFFFCEBEC),
    accentRedFg = Color(0xFF9E2F2D)
)

private val DarkPalette = MiDivePalette(
    canvas = Color(0xFF121211),
    surface = Color(0xFF1B1B19),
    border = Color(0xFF2A2A27),
    ink = Color(0xFFF3F2EE),
    muted = Color(0xFF9A9891),
    primaryBg = Color(0xFFF3F2EE),
    primaryFg = Color(0xFF141413),
    accentBlueBg = Color(0xFF182A38),
    accentBlueFg = Color(0xFF8CC3ED),
    accentGreenBg = Color(0xFF19291B),
    accentGreenFg = Color(0xFF8CC991),
    accentAmberBg = Color(0xFF2D2512),
    accentAmberFg = Color(0xFFE4BC62),
    accentRedBg = Color(0xFF331B1B),
    accentRedFg = Color(0xFFE58C8A)
)

val LocalMiDivePalette = staticCompositionLocalOf { LightPalette }

private val MiDiveTypography = Typography(
    headlineLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 30.sp,
        lineHeight = 36.sp,
        letterSpacing = (-0.6).sp
    ),
    titleLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 20.sp,
        lineHeight = 26.sp,
        letterSpacing = (-0.3).sp
    ),
    titleMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Medium,
        fontSize = 16.sp,
        lineHeight = 22.sp,
        letterSpacing = (-0.1).sp
    ),
    bodyLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Normal,
        fontSize = 16.sp,
        lineHeight = 24.sp
    ),
    bodyMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Normal,
        fontSize = 14.sp,
        lineHeight = 20.sp
    ),
    labelLarge = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Medium,
        fontSize = 14.sp,
        lineHeight = 20.sp
    ),
    labelMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Medium,
        fontSize = 12.sp,
        lineHeight = 16.sp,
        letterSpacing = 0.2.sp
    )
)

@Composable
fun MiDiveTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    content: @Composable () -> Unit
) {
    val palette = if (darkTheme) DarkPalette else LightPalette
    val colorScheme = if (darkTheme) {
        darkColorScheme(
            primary = palette.primaryBg,
            onPrimary = palette.primaryFg,
            background = palette.canvas,
            onBackground = palette.ink,
            surface = palette.surface,
            onSurface = palette.ink,
            surfaceVariant = palette.surface,
            onSurfaceVariant = palette.muted,
            outline = palette.border
        )
    } else {
        lightColorScheme(
            primary = palette.primaryBg,
            onPrimary = palette.primaryFg,
            background = palette.canvas,
            onBackground = palette.ink,
            surface = palette.surface,
            onSurface = palette.ink,
            surfaceVariant = palette.surface,
            onSurfaceVariant = palette.muted,
            outline = palette.border
        )
    }

    val view = LocalView.current
    if (!view.isInEditMode) {
        SideEffect {
            val window = (view.context as? Activity)?.window ?: return@SideEffect
            val controller = WindowCompat.getInsetsController(window, view)
            controller.isAppearanceLightStatusBars = !darkTheme
            controller.isAppearanceLightNavigationBars = !darkTheme
        }
    }

    CompositionLocalProvider(LocalMiDivePalette provides palette) {
        MaterialTheme(
            colorScheme = colorScheme,
            typography = MiDiveTypography,
            content = content
        )
    }
}
