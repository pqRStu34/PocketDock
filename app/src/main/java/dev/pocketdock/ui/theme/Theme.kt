package dev.pocketdock.ui.theme

import android.os.Build
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import dev.pocketdock.data.model.ThemePalette

val AmoledBlack = Color(0xFF000000)
val RunningGreen = Color(0xFF3FB950)
val StartingAmber = Color(0xFFD29922)
val ErrorRed = Color(0xFFF85149)
val LanOrange = Color(0xFFFB923C)
val TermBg = Color(0xFF0D1117)
val TermCyan = Color(0xFF58A6FF)
val TermPurple = Color(0xFFBC8CFF)
val TermMuted = Color(0xFF8B949E)
val TermText = Color(0xFFE6EDF3)

fun paletteSwatch(palette: ThemePalette): Color = when (palette) {
    ThemePalette.OCEAN -> Color(0xFF38BDF8)
    ThemePalette.EMERALD -> Color(0xFF3FB950)
    ThemePalette.AMBER -> Color(0xFFFBBF24)
    ThemePalette.VIOLET -> Color(0xFFA78BFA)
}

private fun accentFor(palette: ThemePalette): Pair<Color, Color> = when (palette) {
    ThemePalette.OCEAN -> Color(0xFF38BDF8) to Color(0xFF0284C7)
    ThemePalette.EMERALD -> Color(0xFF3FB950) to Color(0xFF059669)
    ThemePalette.AMBER -> Color(0xFFFBBF24) to Color(0xFFD97706)
    ThemePalette.VIOLET -> Color(0xFFA78BFA) to Color(0xFF7C3AED)
}

// Crisp developer geometry: slightly curved square corners everywhere (no full pills/circles).
val PocketDockShapes = Shapes(
    extraSmall = RoundedCornerShape(4.dp),
    small = RoundedCornerShape(4.dp),
    medium = RoundedCornerShape(6.dp),
    large = RoundedCornerShape(8.dp),
    extraLarge = RoundedCornerShape(8.dp)
)

private val PocketDockTypography = Typography(
    titleLarge = TextStyle(fontWeight = FontWeight.SemiBold, fontSize = 17.sp, lineHeight = 22.sp, letterSpacing = (-0.2).sp),
    titleMedium = TextStyle(fontWeight = FontWeight.SemiBold, fontSize = 14.sp, lineHeight = 18.sp),
    titleSmall = TextStyle(fontWeight = FontWeight.Medium, fontSize = 12.5.sp, lineHeight = 16.sp),
    bodyMedium = TextStyle(fontSize = 12.5.sp, lineHeight = 17.sp),
    bodySmall = TextStyle(fontSize = 11.sp, lineHeight = 15.sp),
    labelMedium = TextStyle(fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Medium, fontSize = 10.sp, lineHeight = 13.sp),
    labelSmall = TextStyle(fontFamily = FontFamily.Monospace, fontWeight = FontWeight.Medium, fontSize = 9.sp, lineHeight = 12.sp)
)

@Composable
fun PocketDockTheme(
    darkTheme: Boolean = isSystemInDarkTheme(),
    dynamicColor: Boolean = false,
    amoledDark: Boolean = false,
    palette: ThemePalette = ThemePalette.OCEAN,
    content: @Composable () -> Unit
) {
    val context = LocalContext.current
    val (accentDark, accentLight) = accentFor(palette)

    val baseScheme = when {
        dynamicColor && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S -> {
            if (darkTheme) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
        }
        darkTheme -> darkColorScheme(
            primary = accentDark,
            onPrimary = Color(0xFF061522),
            primaryContainer = accentDark.copy(alpha = 0.18f),
            onPrimaryContainer = accentDark,
            secondary = Color(0xFF94A3B8),
            background = Color(0xFF0D1117),
            surface = Color(0xFF161B22),
            surfaceVariant = Color(0xFF21262D),
            onBackground = Color(0xFFE6EDF3),
            onSurface = Color(0xFFE6EDF3),
            onSurfaceVariant = Color(0xFF8B949E),
            outlineVariant = Color(0xFF30363D)
        )
        else -> lightColorScheme(
            primary = accentLight,
            onPrimary = Color.White,
            secondary = Color(0xFF475569),
            background = Color(0xFFF4F7FA),
            surface = Color.White,
            surfaceVariant = Color(0xFFE9EFF6),
            onBackground = Color(0xFF0F172A),
            onSurface = Color(0xFF0F172A),
            onSurfaceVariant = Color(0xFF475569),
            outlineVariant = Color(0xFFD0D7DE)
        )
    }

    val colorScheme = if (darkTheme && amoledDark) {
        baseScheme.copy(
            background = AmoledBlack,
            surface = Color(0xFF0A0D12),
            surfaceVariant = Color(0xFF14181F),
            outlineVariant = Color(0xFF262C36)
        )
    } else {
        baseScheme
    }

    MaterialTheme(
        colorScheme = colorScheme,
        shapes = PocketDockShapes,
        typography = PocketDockTypography,
        content = content
    )
}
