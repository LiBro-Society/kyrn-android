package app.kyrn.shell

import app.kyrn.ui.theme.ThemePreference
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

        val (baseBal, baseWarn) = SettingsLogic.removeAccountCopy(
            walletUnreadable = false,
            balanceSompi = 0L,
            hasActivePayments = false,
            guardMessage = null,
            unreadableMessage = "Wallet unreadable.",
            unreadableSuffix = "Removing deletes it.",
            hasBaseFunds = true,
            baseFundsMessage = "This phone’s wallet holds funds on Base."
        )
        assertEquals("", baseBal)
        assertEquals("This phone’s wallet holds funds on Base.", baseWarn)

        val (bothBal, bothWarn) = SettingsLogic.removeAccountCopy(
            walletUnreadable = false,
            balanceSompi = 200_000_000L,
            hasActivePayments = false,
            guardMessage = "This phone's wallet holds 2 KAS and 500.00 USDC. Save its backup first, or the money is lost.",
            unreadableMessage = "Wallet unreadable.",
            unreadableSuffix = "Removing deletes it.",
            hasBaseFunds = true,
            baseFundsMessage = "This phone’s wallet holds funds on Base."
        )
        assertEquals("", bothBal)
        assertEquals(
            "This phone's wallet holds 2 KAS and 500.00 USDC. Save its backup first, or the money is lost.",
            bothWarn
        )
    }
}
