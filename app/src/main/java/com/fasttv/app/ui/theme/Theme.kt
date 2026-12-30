package com.fasttv.app.ui.theme

import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalLayoutDirection
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.LayoutDirection
import androidx.compose.ui.unit.sp
import androidx.tv.material3.ExperimentalTvMaterial3Api
import androidx.tv.material3.MaterialTheme
import androidx.tv.material3.Typography
import androidx.tv.material3.darkColorScheme

object ObsidianColors {
    val Background = Color(0xFF05070A)
    val Surface = Color(0xFF0E131A)
    val ElevatedCard = Color(0xFF151C26)
    val CardFocused = Color(0xFF1B2432)
    val BorderSubtle = Color(0xFF232E3E)
    val PrimaryEmerald = Color(0xFF10B981)
    val SecondaryCyan = Color(0xFF0EA5E9)
    val Warning = Color(0xFFF59E0B)
    val Danger = Color(0xFFEF4444)
    val TextPrimary = Color(0xFFF8FAFC)
    val TextMuted = Color(0xFF94A3B8)
    val FocusRing = Color(0xFF34D399)
}

@OptIn(ExperimentalTvMaterial3Api::class)
private val ObsidianColorScheme = darkColorScheme(
    primary = ObsidianColors.PrimaryEmerald,
    onPrimary = Color(0xFF03140E),
    primaryContainer = Color(0xFF064E3B),
    onPrimaryContainer = ObsidianColors.TextPrimary,
    secondary = ObsidianColors.SecondaryCyan,
    onSecondary = Color(0xFF031118),
    background = ObsidianColors.Background,
    onBackground = ObsidianColors.TextPrimary,
    surface = ObsidianColors.Surface,
    onSurface = ObsidianColors.TextPrimary,
    surfaceVariant = ObsidianColors.ElevatedCard,
    onSurfaceVariant = ObsidianColors.TextMuted,
    error = ObsidianColors.Danger,
    onError = Color.White,
    border = ObsidianColors.BorderSubtle
)

private val FastTvTypography = Typography(
    headlineLarge = TextStyle(
        fontSize = 26.sp,
        fontWeight = FontWeight.Bold,
        color = ObsidianColors.TextPrimary
    ),
    headlineMedium = TextStyle(
        fontSize = 21.sp,
        fontWeight = FontWeight.Bold,
        color = ObsidianColors.TextPrimary
    ),
    titleLarge = TextStyle(
        fontSize = 18.sp,
        fontWeight = FontWeight.SemiBold,
        color = ObsidianColors.TextPrimary
    ),
    titleMedium = TextStyle(
        fontSize = 16.sp,
        fontWeight = FontWeight.SemiBold,
        color = ObsidianColors.TextPrimary
    ),
    bodyLarge = TextStyle(
        fontSize = 14.sp,
        fontWeight = FontWeight.Normal,
        color = ObsidianColors.TextPrimary
    ),
    bodyMedium = TextStyle(
        fontSize = 13.sp,
        fontWeight = FontWeight.Normal,
        color = ObsidianColors.TextMuted
    ),
    labelMedium = TextStyle(
        fontSize = 12.sp,
        fontWeight = FontWeight.SemiBold,
        color = ObsidianColors.TextPrimary
    )
)

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
fun FastTvTheme(content: @Composable () -> Unit) {
    CompositionLocalProvider(LocalLayoutDirection provides LayoutDirection.Rtl) {
        MaterialTheme(
            colorScheme = ObsidianColorScheme,
            typography = FastTvTypography,
            content = content
        )
    }
}
