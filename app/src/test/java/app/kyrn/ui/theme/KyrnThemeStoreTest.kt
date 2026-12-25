package app.kyrn.ui.theme

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE)
class KyrnThemeStoreTest {
    @Test
    fun fromStoredFallsBackToSystemOnUnknownOrNull() {
        assertEquals(ThemePreference.System, ThemePreference.fromStored(null))
        assertEquals(ThemePreference.System, ThemePreference.fromStored(""))
        assertEquals(ThemePreference.System, ThemePreference.fromStored("dark"))
        assertEquals(ThemePreference.Dark, ThemePreference.fromStored("Dark"))
        assertEquals(ThemePreference.Light, ThemePreference.fromStored("Light"))
        assertEquals(ThemePreference.System, ThemePreference.fromStored("System"))
    }

    @Test
    fun setAndInitRoundTripThroughShellPrefs() {
        val ctx = RuntimeEnvironment.getApplication()
        KyrnThemeStore.set(ctx, ThemePreference.Dark)
        assertTrue(KyrnThemeStore.themeFlow.value.isDark)

        KyrnThemeStore.set(ctx, ThemePreference.Light)
        KyrnThemeStore.init(ctx)
        assertEquals(ThemePreference.Light, KyrnThemeStore.themeFlow.value)

        KyrnThemeStore.set(ctx, ThemePreference.System)
        KyrnThemeStore.init(ctx)
        assertEquals(ThemePreference.System, KyrnThemeStore.themeFlow.value)
    }
}
