package com.fasttv.app.ui.theme

import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxScope
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Brush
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
import com.fasttv.app.data.model.AppThemeId
import kotlin.math.max

/**
 * Shared Anti-DSE Cinematic Theme Palette (see `docs/THEME_SYSTEM.md`).
 * Background is ALWAYS pure `#000000` across all themes to eliminate Mini LED Dirty Screen Effect.
 */
data class FastTvPalette(
    val id: AppThemeId,
    val displayNameAr: String,
    val background: Color,
    val surface: Color,
    val elevatedCard: Color,
    val cardFocused: Color,
    val borderSubtle: Color,
    val buttonFill: Color,
    val onButtonFill: Color,
    val focusFill: Color,
    val onFocusFill: Color,
    val accent: Color,
    val glowStops: List<Color>,
    val textPrimary: Color = Color(0xFFE6E6EA), // Anti-blooming soft off-white
    val textMuted: Color = Color(0xFF8A8F98),
    val success: Color = Color(0xFF2EB886),
    val warning: Color = Color(0xFFD99B26),
    val danger: Color = Color(0xFFD94848)
)

object FastTvThemes {
    val NOIR = FastTvPalette(
        id = AppThemeId.NOIR,
        displayNameAr = "تيتانيوم سينمائي",
        background = Color(0xFF000000),
        surface = Color(0xFF09090B),
        elevatedCard = Color(0xFF0D0D10),
        cardFocused = Color(0xFF17171B),
        borderSubtle = Color(0xFF1F1F24),
        buttonFill = Color(0xFFD4A359),
        onButtonFill = Color(0xFF050505),
        focusFill = Color(0xFFF0F0F2),
        onFocusFill = Color(0xFF050505),
        accent = Color(0xFFD4A359), // Warm Champagne Gold
        glowStops = listOf(
            Color(0xFF1C1B19),
            Color(0xFF0E0D0C),
            Color(0xFF050505),
            Color(0xFF000000)
        )
    )

    val EMBER = FastTvPalette(
        id = AppThemeId.EMBER,
        displayNameAr = "كهرمان دافئ",
        background = Color(0xFF000000),
        surface = Color(0xFF0C0907),
        elevatedCard = Color(0xFF120D0A),
        cardFocused = Color(0xFF1B130E),
        borderSubtle = Color(0xFF261C14),
        buttonFill = Color(0xFFE08E2B),
        onButtonFill = Color(0xFF050505),
        focusFill = Color(0xFFF5A623),
        onFocusFill = Color(0xFF050505),
        accent = Color(0xFFE08E2B),
        glowStops = listOf(
            Color(0xFF2B1605),
            Color(0xFF160B02),
            Color(0xFF080401),
            Color(0xFF000000)
        ),
        textMuted = Color(0xFFB5A89A)
    )

    val COBALT = FastTvPalette(
        id = AppThemeId.COBALT,
        displayNameAr = "ياقوت ليلي",
        background = Color(0xFF000000),
        surface = Color(0xFF070A10),
        elevatedCard = Color(0xFF0B101A),
        cardFocused = Color(0xFF121A29),
        borderSubtle = Color(0xFF162033),
        buttonFill = Color(0xFF2563EB),
        onButtonFill = Color(0xFFF8FAFC),
        focusFill = Color(0xFFEDF2F7),
        onFocusFill = Color(0xFF050505),
        accent = Color(0xFF4F8BFF),
        glowStops = listOf(
            Color(0xFF0A1F47),
            Color(0xFF051026),
            Color(0xFF020612),
            Color(0xFF000000)
        )
    )

    val VELVET = FastTvPalette(
        id = AppThemeId.VELVET,
        displayNameAr = "مخملي قرمزي",
        background = Color(0xFF000000),
        surface = Color(0xFF0B0708),
        elevatedCard = Color(0xFF120B0D),
        cardFocused = Color(0xFF1D1114),
        borderSubtle = Color(0xFF29151B),
        buttonFill = Color(0xFFB82233),
        onButtonFill = Color(0xFFF8FAFC),
        focusFill = Color(0xFFC92A3B),
        onFocusFill = Color(0xFFF8FAFC),
        accent = Color(0xFFD93848),
        glowStops = listOf(
            Color(0xFF2E0813),
            Color(0xFF17040A),
            Color(0xFF090104),
            Color(0xFF000000)
        )
    )

    val all: List<FastTvPalette> = listOf(NOIR, EMBER, COBALT, VELVET)

    fun fromId(id: AppThemeId): FastTvPalette = when (id) {
        AppThemeId.NOIR -> NOIR
        AppThemeId.EMBER -> EMBER
        AppThemeId.COBALT -> COBALT
        AppThemeId.VELVET -> VELVET
    }
}

val LocalFastTvPalette = staticCompositionLocalOf { FastTvThemes.NOIR }
val LocalAmbientGlow = staticCompositionLocalOf { true }

/**
 * Pure `#000000` anti-DSE background with an optional smooth 4-stop top-corner Ambient Glow (~35% radius).
 */
@Composable
fun CinematicBackground(
    modifier: Modifier = Modifier,
    content: @Composable BoxScope.() -> Unit
) {
    val palette = LocalFastTvPalette.current
    val glowEnabled = LocalAmbientGlow.current

    Box(
        modifier = modifier
            .fillMaxSize()
            .background(palette.background)
            .drawBehind {
                if (glowEnabled) {
                    val radius = max(size.width, size.height) * 0.42f
                    val center = Offset(size.width * 0.92f, size.height * 0.04f)
                    drawRect(
                        brush = Brush.radialGradient(
                            colorStops = arrayOf(
                                0.00f to palette.glowStops[0],
                                0.35f to palette.glowStops[1],
                                0.68f to palette.glowStops[2],
                                1.00f to palette.glowStops[3]
                            ),
                            center = center,
                            radius = radius
                        )
                    )
                }
            },
        content = content
    )
}

@OptIn(ExperimentalTvMaterial3Api::class)
@Composable
fun FastTvTheme(
    themeId: AppThemeId = AppThemeId.NOIR,
    ambientGlowEnabled: Boolean = true,
    content: @Composable () -> Unit
) {
    val palette = FastTvThemes.fromId(themeId)
    val colorScheme = darkColorScheme(
        primary = palette.buttonFill,
        onPrimary = palette.onButtonFill,
        primaryContainer = palette.elevatedCard,
        onPrimaryContainer = palette.textPrimary,
        secondary = palette.accent,
        onSecondary = palette.onButtonFill,
        background = palette.background,
        onBackground = palette.textPrimary,
        surface = palette.surface,
        onSurface = palette.textPrimary,
        surfaceVariant = palette.elevatedCard,
        onSurfaceVariant = palette.textMuted,
        error = palette.danger,
        onError = Color(0xFFF8FAFC),
        border = palette.borderSubtle
    )

    // Leave TextStyle color unspecified so LocalContentColor flows properly inside
    // focused/resting buttons, tabs, and surfaces (avoids light-on-light contrast bugs).
    val typography = Typography(
        headlineLarge = TextStyle(
            fontSize = 26.sp,
            fontWeight = FontWeight.Bold
        ),
        headlineMedium = TextStyle(
            fontSize = 21.sp,
            fontWeight = FontWeight.Bold
        ),
        titleLarge = TextStyle(
            fontSize = 18.sp,
            fontWeight = FontWeight.SemiBold
        ),
        titleMedium = TextStyle(
            fontSize = 16.sp,
            fontWeight = FontWeight.SemiBold
        ),
        bodyLarge = TextStyle(
            fontSize = 14.sp,
            fontWeight = FontWeight.Normal
        ),
        bodyMedium = TextStyle(
            fontSize = 13.sp,
            fontWeight = FontWeight.Normal
        ),
        labelMedium = TextStyle(
            fontSize = 12.sp,
            fontWeight = FontWeight.SemiBold
        )
    )

    CompositionLocalProvider(
        LocalLayoutDirection provides LayoutDirection.Rtl,
        LocalFastTvPalette provides palette,
        LocalAmbientGlow provides ambientGlowEnabled
    ) {
        MaterialTheme(
            colorScheme = colorScheme,
            typography = typography,
            content = content
        )
    }
}
