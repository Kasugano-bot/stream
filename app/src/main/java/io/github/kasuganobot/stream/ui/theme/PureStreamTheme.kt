package io.github.kasuganobot.stream.ui.theme

import android.app.Activity
import android.content.Context
import android.content.ContextWrapper
import android.os.Build
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.spring
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ColorScheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.MotionScheme
import androidx.compose.material3.Shapes
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.dynamicDarkColorScheme
import androidx.compose.material3.dynamicLightColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.luminance
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import io.github.kasuganobot.stream.core.model.Platform
import io.github.kasuganobot.stream.core.model.ThemeModePreference

// Expressive Indigo-Cyan ("流光青紫") Default Brand Palette
private val IndigoPrimaryLight = Color(0xFF3E4ADE)
private val OnIndigoPrimaryLight = Color(0xFFFFFFFF)
private val IndigoPrimaryContainerLight = Color(0xFFE0E2FF)
private val OnIndigoPrimaryContainerLight = Color(0xFF050F5C)

private val CyanSecondaryLight = Color(0xFF006879)
private val OnCyanSecondaryLight = Color(0xFFFFFFFF)
private val CyanSecondaryContainerLight = Color(0xFFA9EDFF)
private val OnCyanSecondaryContainerLight = Color(0xFF001F26)

private val CoralTertiaryLight = Color(0xFF984061)
private val OnCoralTertiaryLight = Color(0xFFFFFFFF)
private val CoralTertiaryContainerLight = Color(0xFFFFD9E2)
private val OnCoralTertiaryContainerLight = Color(0xFF3E001D)

private val IndigoPrimaryDark = Color(0xFFBAC3FF)
private val OnIndigoPrimaryDark = Color(0xFF0D1B9B)
private val IndigoPrimaryContainerDark = Color(0xFF2734BE)
private val OnIndigoPrimaryContainerDark = Color(0xFFE0E2FF)

private val CyanSecondaryDark = Color(0xFF55D6F3)
private val OnCyanSecondaryDark = Color(0xFF003640)
private val CyanSecondaryContainerDark = Color(0xFF004E5C)
private val OnCyanSecondaryContainerDark = Color(0xFFA9EDFF)

private val CoralTertiaryDark = Color(0xFFFFB0C8)
private val OnCoralTertiaryDark = Color(0xFF5E1133)
private val CoralTertiaryContainerDark = Color(0xFF7B2949)
private val OnCoralTertiaryContainerDark = Color(0xFFFFD9E2)

val PureStreamLightColorScheme: ColorScheme = lightColorScheme(
    primary = IndigoPrimaryLight,
    onPrimary = OnIndigoPrimaryLight,
    primaryContainer = IndigoPrimaryContainerLight,
    onPrimaryContainer = OnIndigoPrimaryContainerLight,
    secondary = CyanSecondaryLight,
    onSecondary = OnCyanSecondaryLight,
    secondaryContainer = CyanSecondaryContainerLight,
    onSecondaryContainer = OnCyanSecondaryContainerLight,
    tertiary = CoralTertiaryLight,
    onTertiary = OnCoralTertiaryLight,
    tertiaryContainer = CoralTertiaryContainerLight,
    onTertiaryContainer = OnCoralTertiaryContainerLight,
    background = Color(0xFFF8F9FF),
    onBackground = Color(0xFF171B26),
    surface = Color(0xFFF8F9FF),
    onSurface = Color(0xFF171B26),
    surfaceVariant = Color(0xFFE2E4F3),
    onSurfaceVariant = Color(0xFF444756),
    surfaceContainerLowest = Color(0xFFFFFFFF),
    surfaceContainerLow = Color(0xFFF2F3FD),
    surfaceContainer = Color(0xFFECEDF8),
    surfaceContainerHigh = Color(0xFFE6E7F2),
    surfaceContainerHighest = Color(0xFFE0E2ED),
    outline = Color(0xFF747788),
    outlineVariant = Color(0xFFC5C6D7)
)

val PureStreamDarkColorScheme: ColorScheme = darkColorScheme(
    primary = IndigoPrimaryDark,
    onPrimary = OnIndigoPrimaryDark,
    primaryContainer = IndigoPrimaryContainerDark,
    onPrimaryContainer = OnIndigoPrimaryContainerDark,
    secondary = CyanSecondaryDark,
    onSecondary = OnCyanSecondaryDark,
    secondaryContainer = CyanSecondaryContainerDark,
    onSecondaryContainer = OnCyanSecondaryContainerDark,
    tertiary = CoralTertiaryDark,
    onTertiary = OnCoralTertiaryDark,
    tertiaryContainer = CoralTertiaryContainerDark,
    onTertiaryContainer = OnCoralTertiaryContainerDark,
    background = Color(0xFF0E111A),
    onBackground = Color(0xFFE3E5F2),
    surface = Color(0xFF0E111A),
    onSurface = Color(0xFFE3E5F2),
    surfaceVariant = Color(0xFF444756),
    onSurfaceVariant = Color(0xFFC5C6D7),
    surfaceContainerLowest = Color(0xFF090B12),
    surfaceContainerLow = Color(0xFF161924),
    surfaceContainer = Color(0xFF1A1E2B),
    surfaceContainerHigh = Color(0xFF242938),
    surfaceContainerHighest = Color(0xFF2F3446),
    outline = Color(0xFF8E90A1),
    outlineVariant = Color(0xFF444756)
)

/**
 * Applies AMOLED Pure Black (#000000) surfaces onto any dark [ColorScheme] (default or Material You dynamic)
 * so OLED pixels turn completely off on backgrounds and navigation surfaces for maximum battery efficiency.
 */
fun ColorScheme.toAmoledPureBlack(): ColorScheme = copy(
    background = Color.Black,
    surface = Color.Black,
    surfaceDim = Color.Black,
    surfaceContainerLowest = Color.Black,
    surfaceContainerLow = Color(0xFF090B10),
    surfaceContainer = Color(0xFF10131B),
    surfaceContainerHigh = Color(0xFF171B26),
    surfaceContainerHighest = Color(0xFF202534),
    onBackground = Color(0xFFF2F4FC),
    onSurface = Color(0xFFF2F4FC),
    outlineVariant = Color(0xFF292E3E)
)

val PureStreamExpressiveShapes = Shapes(
    extraSmall = RoundedCornerShape(8.dp),
    small = RoundedCornerShape(12.dp),
    medium = RoundedCornerShape(18.dp),
    large = RoundedCornerShape(24.dp),
    extraLarge = RoundedCornerShape(32.dp)
)

val PureStreamTypography = Typography(
    headlineMedium = TextStyle(
        fontSize = 26.sp,
        lineHeight = 32.sp,
        fontWeight = FontWeight.Bold,
        letterSpacing = (-0.2).sp
    ),
    headlineSmall = TextStyle(
        fontSize = 22.sp,
        lineHeight = 28.sp,
        fontWeight = FontWeight.Bold
    ),
    titleLarge = TextStyle(
        fontSize = 19.sp,
        lineHeight = 25.sp,
        fontWeight = FontWeight.SemiBold
    ),
    titleMedium = TextStyle(
        fontSize = 15.sp,
        lineHeight = 21.sp,
        fontWeight = FontWeight.SemiBold,
        letterSpacing = 0.1.sp
    ),
    titleSmall = TextStyle(
        fontSize = 13.sp,
        lineHeight = 18.sp,
        fontWeight = FontWeight.SemiBold,
        letterSpacing = 0.1.sp
    ),
    bodyLarge = TextStyle(
        fontSize = 15.sp,
        lineHeight = 22.sp,
        fontWeight = FontWeight.Normal
    ),
    bodyMedium = TextStyle(
        fontSize = 13.5.sp,
        lineHeight = 19.sp,
        fontWeight = FontWeight.Normal
    ),
    bodySmall = TextStyle(
        fontSize = 12.sp,
        lineHeight = 16.sp,
        fontWeight = FontWeight.Normal
    ),
    labelLarge = TextStyle(
        fontSize = 13.sp,
        lineHeight = 18.sp,
        fontWeight = FontWeight.SemiBold
    ),
    labelMedium = TextStyle(
        fontSize = 11.5.sp,
        lineHeight = 15.sp,
        fontWeight = FontWeight.Medium
    ),
    labelSmall = TextStyle(
        fontSize = 10.5.sp,
        lineHeight = 14.sp,
        fontWeight = FontWeight.Medium
    )
)

/**
 * Shared spring physics presets aligned with Android 17 Material 3 Expressive motion language.
 */
object ExpressiveMotionSpecs {
    fun <T> bouncySpatialSpring() = spring<T>(
        dampingRatio = Spring.DampingRatioLowBouncy,
        stiffness = Spring.StiffnessMediumLow
    )

    fun <T> snappySpatialSpring() = spring<T>(
        dampingRatio = Spring.DampingRatioLowBouncy,
        stiffness = Spring.StiffnessMedium
    )

    fun <T> smoothEffectsSpring() = spring<T>(
        dampingRatio = Spring.DampingRatioNoBouncy,
        stiffness = Spring.StiffnessMediumLow
    )
}

val LocalIsAmoledTheme = staticCompositionLocalOf { false }
val LocalIsDarkTheme = staticCompositionLocalOf { false }

fun Platform.brandColor(): Color = Color(brandColorArgb)

/**
 * Resolves a theme-adaptive brand accent color so ultra-bright neon brands (e.g. Kick `#53FC18`)
 * maintain >= 4.7:1 legibility on light surfaces while shining at full vibrancy on dark/AMOLED surfaces,
 * and Twitch purple (`#9146FF` -> `#A970FF`) stays crisp against dark cards.
 */
fun Platform.adaptiveBrandColorForTheme(isDark: Boolean): Color = when {
    isDark && this == Platform.KICK -> Color(0xFF53FC18)
    isDark && this == Platform.TWITCH -> Color(0xFFA970FF)
    !isDark && this == Platform.KICK -> Color(0xFF158800)
    else -> brandColor()
}

@Composable
fun Platform.adaptiveBrandColor(isDark: Boolean = LocalIsDarkTheme.current): Color =
    adaptiveBrandColorForTheme(isDark)

/**
 * Selects high-contrast foreground icon/text color on top of a solid brand fill
 * (e.g. deep forest black `0xFF071A04` on Kick neon green `#53FC18`, pure white on dark/saturated brands).
 */
fun Color.onBrandContentColor(): Color =
    if (luminance() > 0.45f) Color(0xFF071A04) else Color.White

/**
 * Resolves the effective [ColorScheme] for unit tests & runtime given [themeMode], [dynamicColor], and system dark flag.
 */
fun resolvePureStreamColorScheme(
    context: Context?,
    themeMode: ThemeModePreference,
    dynamicColor: Boolean,
    systemInDarkTheme: Boolean
): ColorScheme {
    val useDark = when (themeMode) {
        ThemeModePreference.SYSTEM -> systemInDarkTheme
        ThemeModePreference.LIGHT -> false
        ThemeModePreference.DARK, ThemeModePreference.AMOLED -> true
    }

    val baseScheme = if (dynamicColor && context != null && Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
        if (useDark) dynamicDarkColorScheme(context) else dynamicLightColorScheme(context)
    } else {
        if (useDark) PureStreamDarkColorScheme else PureStreamLightColorScheme
    }

    return if (themeMode == ThemeModePreference.AMOLED) {
        baseScheme.toAmoledPureBlack()
    } else {
        baseScheme
    }
}

fun Context.findActivity(): Activity? {
    var cur: Context? = this
    while (cur is ContextWrapper) {
        if (cur is Activity) return cur
        cur = cur.baseContext
    }
    return null
}

@Composable
fun PureStreamExpressiveTheme(
    themeMode: ThemeModePreference = ThemeModePreference.SYSTEM,
    dynamicColor: Boolean = true,
    forceDarkStatusBarIcons: Boolean? = null,
    forceDarkNavigationBarIcons: Boolean? = null,
    content: @Composable () -> Unit
) {
    val context = LocalContext.current
    val systemDark = isSystemInDarkTheme()
    val isDark = when (themeMode) {
        ThemeModePreference.SYSTEM -> systemDark
        ThemeModePreference.LIGHT -> false
        ThemeModePreference.DARK, ThemeModePreference.AMOLED -> true
    }
    val isAmoled = themeMode == ThemeModePreference.AMOLED

    val colorScheme = resolvePureStreamColorScheme(
        context = context,
        themeMode = themeMode,
        dynamicColor = dynamicColor,
        systemInDarkTheme = systemDark
    )

    val view = LocalView.current
    if (!view.isInEditMode) {
        SideEffect {
            val window = context.findActivity()?.window ?: return@SideEffect
            val controller = WindowCompat.getInsetsController(window, view)
            // In AndroidX WindowInsets, `isAppearanceLightStatusBars = true` renders dark system icons.
            controller.isAppearanceLightStatusBars = forceDarkStatusBarIcons ?: !isDark
            controller.isAppearanceLightNavigationBars = forceDarkNavigationBarIcons ?: !isDark
        }
    }

    CompositionLocalProvider(
        LocalIsAmoledTheme provides isAmoled,
        LocalIsDarkTheme provides isDark
    ) {
        MaterialTheme(
            colorScheme = colorScheme,
            motionScheme = MotionScheme.expressive(),
            shapes = PureStreamExpressiveShapes,
            typography = PureStreamTypography,
            content = content
        )
    }
}
