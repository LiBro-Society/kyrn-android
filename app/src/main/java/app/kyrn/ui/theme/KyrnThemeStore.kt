package app.kyrn.ui.theme

import android.content.Context
import app.kyrn.services.KyrnPrefs
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

enum class ThemePreference {
    System,
    Dark,
    Light;

    val isSystem: Boolean get() = this == System
    val isDark: Boolean get() = this == Dark
    val isLight: Boolean get() = this == Light

    companion object {
        val Default: ThemePreference = System

        fun fromStored(saved: String?): ThemePreference =
            entries.firstOrNull { it.name == saved } ?: Default
    }
}

object KyrnThemeStore {
    private const val KEY_THEME = "theme_preference"

    private val _themeFlow = MutableStateFlow(ThemePreference.Default)
    val themeFlow: StateFlow<ThemePreference> = _themeFlow.asStateFlow()

    fun init(context: Context) {
        val saved = runCatching { KyrnPrefs.shell(context).getString(KEY_THEME, null) }.getOrNull()
        _themeFlow.value = ThemePreference.fromStored(saved)
    }

    fun set(context: Context, preference: ThemePreference) {
        _themeFlow.value = preference
        runCatching {
            KyrnPrefs.shell(context).edit().putString(KEY_THEME, preference.name).apply()
        }
    }
}
