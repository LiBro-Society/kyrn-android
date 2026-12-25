package app.kyrn.shell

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
import app.kyrn.R
import app.kyrn.ui.theme.KyrnThemeStore
import app.kyrn.ui.theme.ThemePreference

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
    bg = Color(0xFF0A0D12),
    surface = Color(0xFF121720),
    surface2 = Color(0xFF1A222E),
    line = Color(0xFF1E2634),
    line2 = Color(0xFF2D384B),
    text = Color(0xFFEEF3F9),
    muted = Color(0xFF8E9CB0),
    accent = Color(0xFF4C9AFF),
    onAccent = Color(0xFF061529),
    accentSoft = Color(0x244C9AFF),
    like = Color(0xFFF472B6),
    warn = Color(0xFFFBBF24),
    danger = Color(0xFFF87171),
    scrim = Color(0x9E000000),
    bubble = Color(0xFF1A222E),
    isDark = true
)

val LightAppColors = AppColors(
    bg = Color(0xFFFFFFFF),
    surface = Color(0xFFF4F7FB),
    surface2 = Color(0xFFE7EEF7),
    line = Color(0xFFDFE6F0),
    line2 = Color(0xFFC5D0E0),
    text = Color(0xFF0D1420),
    muted = Color(0xFF56657A),
    accent = Color(0xFF1D6CE0),
    onAccent = Color(0xFFFFFFFF),
    accentSoft = Color(0x1A1D6CE0),
    like = Color(0xFFC0266D),
    warn = Color(0xFF9A5807),
    danger = Color(0xFFB42318),
    scrim = Color(0x6B0D1420),
    bubble = Color(0xFFEDF2F8),
    isDark = false
)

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

@Immutable
class AppType(
    val display: TextStyle = style(42, FontWeight.Bold),
    val headline: TextStyle = style(26, FontWeight.Bold, 32),
    val title1: TextStyle = style(24, FontWeight.Bold, 30),
    val title2: TextStyle = style(20, FontWeight.Bold),
    val title3: TextStyle = style(18, FontWeight.Bold),
    val name: TextStyle = style(17, FontWeight.Bold, 20),
    val menuItem: TextStyle = style(17, FontWeight.SemiBold),
    val button: TextStyle = style(16, FontWeight.Bold),
    val body: TextStyle = style(15, FontWeight.Normal, 21),
    val bodyMedium: TextStyle = style(15, FontWeight.Medium),
    val bodySemi: TextStyle = style(15, FontWeight.SemiBold),
    val bodyBold: TextStyle = style(15, FontWeight.Bold),
    val small: TextStyle = style(14, FontWeight.Normal, 19),
    val smallMedium: TextStyle = style(14, FontWeight.Medium),
    val smallSemi: TextStyle = style(14, FontWeight.SemiBold),
    val smallBold: TextStyle = style(14, FontWeight.Bold),
    val caption: TextStyle = style(13, FontWeight.Normal, 19),
    val captionSemi: TextStyle = style(13, FontWeight.SemiBold),
    val micro: TextStyle = style(12, FontWeight.Normal),
    val microMedium: TextStyle = style(12, FontWeight.Medium),
    val microBold: TextStyle = style(12, FontWeight.Bold),
    val badge: TextStyle = style(11, FontWeight.Bold)
)

private val defaultAppType = AppType()

val LocalAppColors = staticCompositionLocalOf { DarkAppColors }
val LocalAppType = staticCompositionLocalOf { defaultAppType }

object AppTheme {
    val colors: AppColors
        @Composable @ReadOnlyComposable get() = LocalAppColors.current
    val type: AppType
        @Composable @ReadOnlyComposable get() = LocalAppType.current
}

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

@Composable
fun ShellTheme(content: @Composable () -> Unit) {
    val pref by KyrnThemeStore.themeFlow.collectAsState()
    ShellThemeFor(dark = resolveDark(pref, isSystemInDarkTheme()), content = content)
}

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
