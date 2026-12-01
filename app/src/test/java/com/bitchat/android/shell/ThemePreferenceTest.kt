package com.bitchat.android.shell

import com.bitchat.android.ui.theme.ThemePreference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class ThemePreferenceTest {
    @Test
    fun defaultIsSystem() {
        assertEquals(ThemePreference.System, ThemePreference.Default)
        assertEquals(ThemePreference.System, ThemePreference.fromStored(null))
    }

    @Test
    fun everyChoiceRoundTripsThroughItsStoredName() {
        ThemePreference.entries.forEach {
            assertEquals(it, ThemePreference.fromStored(it.name))
        }
    }

    @Test
    fun unknownStoredValueMeansSystem() {
        assertEquals(ThemePreference.System, ThemePreference.fromStored("Sepia"))
        assertEquals(ThemePreference.System, ThemePreference.fromStored(""))
    }

    @Test
    fun choiceDecidesDarkOrLight() {
        assertTrue(resolveDark(ThemePreference.Dark, systemDark = false))
        assertFalse(resolveDark(ThemePreference.Light, systemDark = true))
        assertTrue(resolveDark(ThemePreference.System, systemDark = true))
        assertFalse(resolveDark(ThemePreference.System, systemDark = false))
    }

    @Test
    fun darkAndLightTokensDiffer() {
        assertTrue(DarkAppColors.isDark)
        assertFalse(LightAppColors.isDark)
        assertTrue(DarkAppColors.bg != LightAppColors.bg)
    }
}
