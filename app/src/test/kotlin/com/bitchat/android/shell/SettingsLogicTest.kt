package com.bitchat.android.shell

import com.bitchat.android.ui.theme.ThemePreference
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class SettingsLogicTest {

    @Test
    fun themeIndexMapsSystemZeroDarkOneLightTwo() {
        assertEquals(0, SettingsLogic.themeToIndex(ThemePreference.System))
        assertEquals(1, SettingsLogic.themeToIndex(ThemePreference.Dark))
        assertEquals(2, SettingsLogic.themeToIndex(ThemePreference.Light))

        assertEquals(ThemePreference.System, SettingsLogic.indexToTheme(0))
        assertEquals(ThemePreference.Dark, SettingsLogic.indexToTheme(1))
        assertEquals(ThemePreference.Light, SettingsLogic.indexToTheme(2))
        assertEquals(ThemePreference.System, SettingsLogic.indexToTheme(99))
    }

    @Test
    fun removeAccountCopyPreservesUnreadableAndZeroBalanceGuardWarnings() {
        // Unreadable wallet always shows explicit unreadable warning even if guardMessage is null
        val (unreadableBal, unreadableWarn) = SettingsLogic.removeAccountCopy(
            walletUnreadable = true,
            balanceSompi = 0L,
            hasActivePayments = false,
            guardMessage = null,
            unreadableMessage = "Wallet unreadable.",
            unreadableSuffix = "Removing deletes it."
        )
        assertEquals("", unreadableBal)
        assertEquals("Wallet unreadable. Removing deletes it.", unreadableWarn)

        // Zero-balance wallet that previously received KAS with no backup -> preserves guardMessage
        val receivedWarning = "This wallet has received KAS and has no backup."
        val (zeroBal, zeroWarn) = SettingsLogic.removeAccountCopy(
            walletUnreadable = false,
            balanceSompi = 0L,
            hasActivePayments = false,
            guardMessage = receivedWarning,
            unreadableMessage = "Wallet unreadable.",
            unreadableSuffix = "Removing deletes it."
        )
        assertEquals("", zeroBal)
        assertEquals(receivedWarning, zeroWarn)

        // Active payments with positive balance -> preserves explicit active-payment guardMessage
        val activeWarning = "You have unconfirmed payments."
        val (activeBal, activeWarn) = SettingsLogic.removeAccountCopy(
            walletUnreadable = false,
            balanceSompi = 250_000_000L,
            hasActivePayments = true,
            guardMessage = activeWarning,
            unreadableMessage = "Wallet unreadable.",
            unreadableSuffix = "Removing deletes it."
        )
        assertEquals("", activeBal)
        assertEquals(activeWarning, activeWarn)

        // Positive balance with no active payments -> uses bold-balance design copy
        val (posBal, posWarn) = SettingsLogic.removeAccountCopy(
            walletUnreadable = false,
            balanceSompi = 250_000_000L,
            hasActivePayments = false,
            guardMessage = "Balance warning",
            unreadableMessage = "Wallet unreadable.",
            unreadableSuffix = "Removing deletes it."
        )
        assertTrue(posBal.isNotBlank())
        assertNull(posWarn)

        // Sub-0.01 KAS balance keeps precision instead of truncating to "0.00"
        val (tinyBal, tinyWarn) = SettingsLogic.removeAccountCopy(
            walletUnreadable = false,
            balanceSompi = 500_000L,
            hasActivePayments = false,
            guardMessage = "Balance warning",
            unreadableMessage = "Wallet unreadable.",
            unreadableSuffix = "Removing deletes it."
        )
        assertEquals("0.005", tinyBal)
        assertNull(tinyWarn)

        // Clean zero balance with no warning -> default no-balance copy
        val (cleanBal, cleanWarn) = SettingsLogic.removeAccountCopy(
            walletUnreadable = false,
            balanceSompi = 0L,
            hasActivePayments = false,
            guardMessage = null,
            unreadableMessage = "Wallet unreadable.",
            unreadableSuffix = "Removing deletes it."
        )
        assertEquals("", cleanBal)
        assertNull(cleanWarn)
    }
}
