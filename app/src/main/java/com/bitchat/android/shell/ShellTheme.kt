package com.bitchat.android.shell

import android.app.Activity
import androidx.compose.foundation.isSystemInDarkTheme
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Typography
import androidx.compose.material3.darkColorScheme
import androidx.compose.material3.lightColorScheme
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.Immutable
import androidx.compose.runtime.ReadOnlyComposable
import androidx.compose.runtime.SideEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.staticCompositionLocalOf
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.toArgb
import androidx.compose.ui.platform.LocalView
import androidx.compose.ui.text.TextStyle
import androidx.compose.ui.text.font.Font
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.TextUnit
import androidx.compose.ui.unit.sp
import androidx.core.view.WindowCompat
import com.bitchat.android.R
import com.bitchat.android.ui.theme.ThemePreference
import com.bitchat.android.ui.theme.ThemePreferenceManager

/** Application color tokens for dark and light themes. */
@Immutable
class AppColors(
    val bg: Color,
    val surface: Color,
    val surface2: Color,
    val line: Color,
    val line2: Color,
    val text: Color,
    val muted: Color,
    val accent: Color,
    val onAccent: Color,
    val accentSoft: Color,
    val like: Color,
    val warn: Color,
    val danger: Color,
    val scrim: Color,
    val bubble: Color,
    val isDark: Boolean
)

val DarkAppColors = AppColors(
    bg = Color(0xFF0A0E0F),
    surface = Color(0xFF121819),
    surface2 = Color(0xFF1A2224),
    line = Color(0xFF1E282A),
    line2 = Color(0xFF2E3B3E),
    text = Color(0xFFE8EEEF),
    muted = Color(0xFF93A3A6),
    accent = Color(0xFF2DD4BF),
    onAccent = Color(0xFF042521),
    accentSoft = Color(0x242DD4BF), // rgba(45,212,191,0.14)
    like = Color(0xFFF472B6),
    warn = Color(0xFFFBBF24),
    danger = Color(0xFFF87171),
    scrim = Color(0x9E000000), // rgba(0,0,0,0.62)
    bubble = Color(0xFF1A2224),
    isDark = true
)

val LightAppColors = AppColors(
    bg = Color(0xFFFFFFFF),
    surface = Color(0xFFF3F6F6),
    surface2 = Color(0xFFE8EEEE),
    line = Color(0xFFE1E8E9),
    line2 = Color(0xFFC9D3D5),
    text = Color(0xFF0D1314),
    muted = Color(0xFF56666A),
    accent = Color(0xFF0B7F73),
    onAccent = Color(0xFFFFFFFF),
    accentSoft = Color(0x1A0B7F73), // rgba(11,127,115,0.10)
    like = Color(0xFFC0266D),
    warn = Color(0xFF9A5807),
    danger = Color(0xFFB42318),
    scrim = Color(0x6B0D1314), // rgba(13,19,20,0.42)
    bubble = Color(0xFFEDF2F2),
    isDark = false
)

/** Inter, bundled under res/font (SIL OFL 1.1, see NOTICE). */
val InterFamily = FontFamily(
    Font(R.font.inter_regular, FontWeight.Normal),
    Font(R.font.inter_medium, FontWeight.Medium),
    Font(R.font.inter_semibold, FontWeight.SemiBold),
    Font(R.font.inter_bold, FontWeight.Bold)
)

private fun style(size: Int, weight: FontWeight, line: Int? = null): TextStyle = TextStyle(
    fontFamily = InterFamily,
    fontSize = size.sp,
    fontWeight = weight,
    lineHeight = if (line != null) line.sp else TextUnit.Unspecified
)

/** Type scale taken from the design's font sizes and weights (size/weight in each comment). */
@Immutable
class AppType(
    /** 42/700: big numbers (balance). */
    val display: TextStyle = style(42, FontWeight.Bold),
    /** 26/700: welcome headline. */
    val headline: TextStyle = style(26, FontWeight.Bold, 32),
    /** 24/700: sheet titles. */
    val title1: TextStyle = style(24, FontWeight.Bold, 30),
    /** 20/700: section titles. */
    val title2: TextStyle = style(20, FontWeight.Bold),
    /** 18/700: screen titles, name in the side menu. */
    val title3: TextStyle = style(18, FontWeight.Bold),
    /** 17/700: names, list titles. */
    val name: TextStyle = style(17, FontWeight.Bold, 20),
    /** 17/600: side menu items. */
    val menuItem: TextStyle = style(17, FontWeight.SemiBold),
    /** 16/700: buttons. */
    val button: TextStyle = style(16, FontWeight.Bold),
    /** 15/400: body text, posts. */
    val body: TextStyle = style(15, FontWeight.Normal, 21),
    /** 15/500. */
    val bodyMedium: TextStyle = style(15, FontWeight.Medium),
    /** 15/600: tabs, secondary buttons, rows. */
    val bodySemi: TextStyle = style(15, FontWeight.SemiBold),
    /** 15/700: selected tab. */
    val bodyBold: TextStyle = style(15, FontWeight.Bold),
    /** 14/400: handles, meta lines. */
    val small: TextStyle = style(14, FontWeight.Normal, 19),
    /** 14/500. */
    val smallMedium: TextStyle = style(14, FontWeight.Medium),
    /** 14/600: segmented control, text buttons. */
    val smallSemi: TextStyle = style(14, FontWeight.SemiBold),
    /** 14/700: toast action. */
    val smallBold: TextStyle = style(14, FontWeight.Bold),
    /** 13/400: help text under fields. */
    val caption: TextStyle = style(13, FontWeight.Normal, 19),
    /** 13/600: field labels, section headers. */
    val captionSemi: TextStyle = style(13, FontWeight.SemiBold),
    /** 12/400: counts, timestamps. */
    val micro: TextStyle = style(12, FontWeight.Normal),
    /** 12/500: status pill. */
    val microMedium: TextStyle = style(12, FontWeight.Medium),
    /** 12/700: avatar initials (small). */
    val microBold: TextStyle = style(12, FontWeight.Bold),
    /** 11/700: badges. */
    val badge: TextStyle = style(11, FontWeight.Bold)
)

private val defaultAppType = AppType()

val LocalAppColors = staticCompositionLocalOf { DarkAppColors }
val LocalAppType = staticCompositionLocalOf { defaultAppType }

/** Access point for the design tokens: `AppTheme.colors.accent`, `AppTheme.type.body`. */
object AppTheme {
    val colors: AppColors
        @Composable @ReadOnlyComposable get() = LocalAppColors.current
    val type: AppType
        @Composable @ReadOnlyComposable get() = LocalAppType.current
}

/** True when the theme preference resolves to dark, given whether the system is dark. */
internal fun resolveDark(pref: ThemePreference, systemDark: Boolean): Boolean = when (pref) {
    ThemePreference.Dark -> true
    ThemePreference.Light -> false
    ThemePreference.System -> systemDark
}

private fun AppColors.toMaterial() = if (isDark) {
    darkColorScheme(
        primary = accent, onPrimary = onAccent, primaryContainer = accentSoft, onPrimaryContainer = text,
        secondary = accent, background = bg, onBackground = text, surface = surface, onSurface = text,
        surfaceVariant = surface2, onSurfaceVariant = muted, outline = line2, outlineVariant = line,
        error = danger, onError = bg, scrim = scrim
    )
} else {
    lightColorScheme(
        primary = accent, onPrimary = onAccent, primaryContainer = accentSoft, onPrimaryContainer = text,
        secondary = accent, background = bg, onBackground = text, surface = surface, onSurface = text,
        surfaceVariant = surface2, onSurfaceVariant = muted, outline = line2, outlineVariant = line,
        error = danger, onError = bg, scrim = scrim
    )
}

private fun AppType.toMaterial() = Typography(
    displayLarge = display, displayMedium = headline, displaySmall = title1,
    headlineLarge = title1, headlineMedium = title2, headlineSmall = title3,
    titleLarge = title3, titleMedium = name, titleSmall = bodySemi,
    bodyLarge = body, bodyMedium = small, bodySmall = caption,
    labelLarge = smallSemi, labelMedium = captionSemi, labelSmall = micro
)

/**
 * The app's look: design tokens (dark and light), Inter, and a Material scheme mapped from the same
 * tokens so older screens that still use Material components pick up the new colours and font.
 */
@Composable
fun ShellTheme(content: @Composable () -> Unit) {
    val pref by ThemePreferenceManager.themeFlow.collectAsState()
    ShellThemeFor(dark = resolveDark(pref, isSystemInDarkTheme()), content = content)
}

/** Theme for an explicit dark/light choice (used by previews and by [ShellTheme]). */
@Composable
fun ShellThemeFor(dark: Boolean, applyToWindow: Boolean = true, content: @Composable () -> Unit) {
    val colors = if (dark) DarkAppColors else LightAppColors
    val view = LocalView.current
    if (applyToWindow && !view.isInEditMode) {
        SideEffect {
            val window = (view.context as? Activity)?.window
            if (window != null) {
                val controller = WindowCompat.getInsetsController(window, view)
                controller.isAppearanceLightStatusBars = !dark
                controller.isAppearanceLightNavigationBars = !dark
                @Suppress("DEPRECATION")
                window.navigationBarColor = colors.bg.toArgb()
            }
        }
    }
    CompositionLocalProvider(LocalAppColors provides colors, LocalAppType provides defaultAppType) {
        MaterialTheme(colorScheme = colors.toMaterial(), typography = defaultAppType.toMaterial(), content = content)
    }
}
