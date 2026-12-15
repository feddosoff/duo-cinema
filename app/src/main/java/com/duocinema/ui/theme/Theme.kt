package com.duocinema.ui.theme

import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.sp

val CinemaObsidian = Color(0xFF090B10)
val ProjectorRoomSurface = Color(0xFF131722)
val ControlSurfaceAlt = Color(0xFF1C2232)
val BorderSubtle = Color(0xFF283044)
val TungstenAmber = Color(0xFFF5B942)
val LensTeal = Color(0xFF56C2C9)
val IvoryDialogue = Color(0xFFF6F7FA)
val MutedSlateText = Color(0xFF9AA3B8)
val AlertCoral = Color(0xFFE96A64)
val SubtitleAmber = Color(0xFFFFE082)

private val DuoColorScheme = darkColorScheme(
    primary = TungstenAmber,
    onPrimary = Color(0xFF161103),
    primaryContainer = Color(0xFF3E2E0B),
    onPrimaryContainer = Color(0xFFFFDF99),
    secondary = LensTeal,
    onSecondary = Color(0xFF041C1E),
    secondaryContainer = Color(0xFF12363A),
    onSecondaryContainer = Color(0xFFA7EFF3),
    background = CinemaObsidian,
    onBackground = IvoryDialogue,
    surface = ProjectorRoomSurface,
    onSurface = IvoryDialogue,
    surfaceVariant = ControlSurfaceAlt,
    onSurfaceVariant = MutedSlateText,
    outline = BorderSubtle,
    error = AlertCoral,
    onError = Color(0xFF1F0706)
)

private val DuoTypography = Typography(
    headlineSmall = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 22.sp,
        lineHeight = 28.sp,
        letterSpacing = (-0.2).sp
    ),
    titleMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.SemiBold,
        fontSize = 16.sp,
        lineHeight = 22.sp
    ),
    bodyMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Normal,
        fontSize = 14.sp,
        lineHeight = 20.sp
    ),
    labelMedium = TextStyle(
        fontFamily = FontFamily.SansSerif,
        fontWeight = FontWeight.Medium,
        fontSize = 12.sp,
        lineHeight = 16.sp
    )
)

@Composable
fun DuoCinemaTheme(content: @Composable () -> Unit) {
    MaterialTheme(
        colorScheme = DuoColorScheme,
        typography = DuoTypography,
        content = content
    )
}
