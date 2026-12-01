package com.bitchat.android.onboarding

import com.bitchat.android.R
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class OnboardingScreensContractTest {

    private val onboardingDir = File("src/main/java/com/bitchat/android/onboarding")
    private val screenFiles = listOf(
        "PermissionExplanationScreen.kt",
        "BluetoothCheckScreen.kt",
        "BatteryOptimizationScreen.kt",
        "LocationCheckScreen.kt",
        "BackgroundLocationPermissionScreen.kt",
        "InitializingScreen.kt"
    )

    private fun configuredAppName(): String {
        val defaultStrings = File("src/main/res/values/strings.xml").readText()
        val match = Regex("""<string name="app_name">([^<]+)</string>""").find(defaultStrings)
        return requireNotNull(match) { "app_name missing from strings.xml" }.groupValues[1]
    }

    @Test
    fun allOnboardingScreensUseCalmLayoutWithoutLegacyFontOrAppName() {
        val appName = configuredAppName()
        val allUiFiles = screenFiles + "OnboardingStepLayout.kt"
        allUiFiles.forEach { name ->
            val file = File(onboardingDir, name)
            assertTrue("missing ${file.path}", file.exists())
            val src = file.readText()
            assertFalse("$name must not use BitchatFontFamily", src.contains("BitchatFontFamily"))
            assertFalse("$name must not use FontFamily.Monospace", src.contains("FontFamily.Monospace"))
            assertFalse("$name must not render R.string.app_name", src.contains("R.string.app_name"))
            assertFalse("$name must not hardcode app name", src.contains(appName, ignoreCase = true))
        }

        screenFiles.forEach { name ->
            val src = File(onboardingDir, name).readText()
            assertTrue("$name should use OnboardingStepLayout", src.contains("OnboardingStepLayout("))
            assertTrue("$name should include light preview", src.contains("ShellThemeFor(dark = false"))
            assertTrue("$name should include dark preview", src.contains("ShellThemeFor(dark = true"))
        }
    }

    @Test
    fun mainActivityWrapsOnboardingInShellTheme() {
        val src = File("src/main/java/com/bitchat/android/MainActivity.kt").readText()
        assertTrue("MainActivity must wrap setContent in ShellTheme", src.contains("ShellTheme {"))
        assertTrue("MainActivity Scaffold should use AppTheme.colors.bg", src.contains("containerColor = AppTheme.colors.bg"))
        assertFalse("MainActivity must not wrap onboarding in legacy BitchatTheme", src.contains("BitchatTheme"))
    }

    @Test
    fun onboardingStringsMatchCopyAndXmlRules() {
        val xmlFile = File("src/main/res/values/strings_p5_onboarding.xml")
        assertTrue("missing ${xmlFile.path}", xmlFile.exists())
        val xml = xmlFile.readText()

        val entryRegex = Regex("""<string name="([^"]+)">([^<]*)</string>""")
        val rawEntries = entryRegex.findAll(xml).associate { it.groupValues[1] to it.groupValues[2] }
        assertTrue("strings_p5_onboarding.xml must define onboarding keys", rawEntries.isNotEmpty())

        val appName = configuredAppName()
        val unescapedApostrophe = Regex("""(?<!\\)'""")
        val forbiddenPayment = Regex("""\bpay(ment)?s?\b""", RegexOption.IGNORE_CASE)
        rawEntries.forEach { (key, rawValue) ->
            assertFalse("Unescaped apostrophe in $key", unescapedApostrophe.containsMatchIn(rawValue))
            val text = rawValue.replace("\\'", "'")
            assertFalse("$key must not mention app name", text.contains(appName, ignoreCase = true))
            assertFalse("$key must not mention legacy app name", text.contains("bitchat", ignoreCase = true))
            assertFalse("$key must not mention mesh mechanics", text.contains("mesh", ignoreCase = true))
            assertFalse("$key must not mention pay/payment", forbiddenPayment.containsMatchIn(text))
        }

        val entries = rawEntries.mapValues { (_, raw) -> raw.replace("\\'", "'") }

        val refRegex = Regex("""R\.string\.(p5_onboarding_[a-z0-9_]+)""")
        screenFiles.forEach { name ->
            val src = File(onboardingDir, name).readText()
            val refs = refRegex.findAll(src).map { it.groupValues[1] }.toList()
            assertTrue("$name should reference p5_onboarding_* strings", refs.isNotEmpty())
            refs.forEach { key ->
                assertTrue("$key referenced in $name is missing from strings_p5_onboarding.xml", key in entries)
            }
        }

        assertEquals("A few permissions", entries["p5_onboarding_permissions_title"])
        assertEquals(
            "So you can stay connected without internet and get message alerts.",
            entries["p5_onboarding_permissions_body"]
        )
        assertEquals(
            "Android will ask for each one. Your location is never used.",
            entries["p5_onboarding_permissions_note"]
        )
        assertEquals("Turn on Bluetooth", entries["p5_onboarding_bluetooth_title"])
        assertEquals(
            "Bluetooth keeps you connected when there's no internet.",
            entries["p5_onboarding_bluetooth_body"]
        )
        assertEquals("Turn on Bluetooth", entries["p5_onboarding_bluetooth_cta"])
        assertEquals("Stay connected in the background", entries["p5_onboarding_battery_title"])
        assertEquals(
            "Let the app run in the background so messages still arrive when there's no internet.",
            entries["p5_onboarding_battery_body"]
        )
        assertEquals("Allow", entries["p5_onboarding_battery_cta"])
        assertEquals("One more step", entries["p5_onboarding_location_title"])
        assertEquals(
            "Older Android versions call Bluetooth scanning 'location'. Your location is never used.",
            entries["p5_onboarding_location_body"]
        )
        assertEquals("Continue", entries["p5_onboarding_continue"])
        assertEquals("Not now", entries["p5_onboarding_not_now"])
    }

    @Test
    fun batteryScreenPreservesSkipPreferenceBehavior() {
        val src = File(onboardingDir, "BatteryOptimizationScreen.kt").readText()
        assertTrue(src.contains("BatteryOptimizationPreferenceManager.init(context)"))
        assertTrue(src.contains("BatteryOptimizationPreferenceManager.setSkipped(context, true)"))
    }

    @Test
    fun errorScreenMapsLegacyErrorMessagesToCalmCopy() {
        assertEquals(
            R.string.p5_onboarding_bluetooth_unsupported_body,
            onboardingErrorBodyRes("This device doesn't support Bluetooth, which is required for bitchat to function.")
        )
        assertEquals(
            R.string.p5_onboarding_location_unavailable_body,
            onboardingErrorBodyRes("Location services are not available on this device.")
        )
        assertEquals(
            R.string.p5_onboarding_error_body,
            onboardingErrorBodyRes("Critical permissions were denied. bitchat requires these permissions to function")
        )
        assertEquals(
            R.string.p5_onboarding_error_body,
            onboardingErrorBodyRes("")
        )
    }
}
