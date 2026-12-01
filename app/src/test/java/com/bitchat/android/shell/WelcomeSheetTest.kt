package com.bitchat.android.shell

import java.io.File
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class WelcomeSheetTest {
    @After
    fun tearDown() {
        ShellNavigator.reset()
    }

    @Test
    fun sheetShowsOnlyWhenThereIsNoAccount() {
        assertTrue(WelcomeLogic.visible(accountLoaded = true, hasAccount = false, forced = false))
        assertFalse(WelcomeLogic.visible(accountLoaded = true, hasAccount = true, forced = false))
    }

    @Test
    fun sheetWaitsForTheAccountStateToLoad() {
        assertFalse(WelcomeLogic.visible(accountLoaded = false, hasAccount = false, forced = false))
    }

    @Test
    fun sheetCanBeAskedForExplicitlyEvenWithAnAccount() {
        assertTrue(WelcomeLogic.visible(accountLoaded = true, hasAccount = true, forced = true))
    }

    @Test
    fun backGoesToTheFirstStepThenLeavesTheSheetAlone() {
        assertEquals(WelcomeStep.INTRO, WelcomeLogic.back(WelcomeStep.NAME))
        assertEquals(WelcomeStep.INTRO, WelcomeLogic.back(WelcomeStep.IMPORT))
        assertNull(WelcomeLogic.back(WelcomeStep.INTRO))
    }

    @Test
    fun navigatorBackClosesTheSheetBeforeTheMenuAndScreens() {
        ShellNavigator.open(Overlay.WALLET)
        ShellNavigator.openWelcome(WelcomeStep.IMPORT)
        ShellNavigator.drawerOpen = true
        ShellNavigator.welcomeVisible = true

        assertTrue(ShellNavigator.handleBack { false })
        assertEquals(WelcomeStep.INTRO, ShellNavigator.welcomeStep)
        assertTrue(ShellNavigator.drawerOpen)

        assertTrue(ShellNavigator.handleBack { false }) // forced sheet closes
        assertFalse(ShellNavigator.welcomeForced)
        assertTrue(ShellNavigator.drawerOpen)
        assertEquals(Overlay.WALLET, ShellNavigator.overlay)

        ShellNavigator.welcomeVisible = false
        assertTrue(ShellNavigator.handleBack { false }) // menu
        assertFalse(ShellNavigator.drawerOpen)
        assertEquals(Overlay.WALLET, ShellNavigator.overlay)
        assertTrue(ShellNavigator.handleBack { false }) // screen
        assertNull(ShellNavigator.overlay)
    }

    @Test
    fun freshInstallSheetOnItsFirstStepDoesNotTakeBack() {
        ShellNavigator.welcomeVisible = true
        assertFalse(ShellNavigator.handleBack { false })
    }

    @Test
    fun welcomeSheetSourceNeverAsksForAPermission() {
        val src = listOf("WelcomeSheet.kt", "ShellChrome.kt")
            .map { File("src/main/java/com/bitchat/android/shell/$it") }
        src.forEach { assertTrue("missing ${it.path}", it.exists()) }
        val forbidden = listOf(
            "RequestPermission", "requestPermissions", "Manifest.permission", "BLUETOOTH", "ACCESS_FINE_LOCATION",
            "POST_NOTIFICATIONS", "PermissionManager", "OnboardingCoordinator"
        )
        src.forEach { file ->
            val text = file.readText()
            forbidden.forEach { word ->
                assertFalse("${file.name} mentions $word", text.contains(word))
            }
        }
    }
}
