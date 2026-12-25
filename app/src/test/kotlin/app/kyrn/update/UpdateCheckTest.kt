package app.kyrn.update

import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

class UpdateCheckTest {
    @Test
    fun versionCompareTableHandlesNewerEqualOlderMultiDigitMissingPrefixAndSuffixes() {
        assertTrue(UpdateCheck.isNewerVersion("v1.1.0", "1.0.0"))
        assertTrue(UpdateCheck.isNewerVersion("v1.0.1", "v1.0.0"))
        assertTrue(UpdateCheck.isNewerVersion("v2.0.0", "1.9.9"))
        assertTrue(UpdateCheck.isNewerVersion("1.2.0", "1.1.9"))

        assertTrue(UpdateCheck.isNewerVersion("v1.10.0", "v1.9.9"))
        assertTrue(UpdateCheck.isNewerVersion("1.10.0", "1.9.9"))
        assertFalse(UpdateCheck.isNewerVersion("1.9.9", "1.10.0"))
        assertTrue(UpdateCheck.isNewerVersion("v10.0.0", "v2.99.99"))
        assertTrue(UpdateCheck.isNewerVersion("v1.2.10", "v1.2.9"))

        assertEquals(0, UpdateCheck.compareVersions("v1.1.0", "1.1.0"))
        assertEquals(0, UpdateCheck.compareVersions("1.0.0", "v1.0.0"))
        assertEquals(0, UpdateCheck.compareVersions("V1.2.3", "v1.2.3"))
        assertFalse(UpdateCheck.isNewerVersion("v1.1.0", "1.1.0"))
        assertFalse(UpdateCheck.isNewerVersion("1.0.0", "1.0.0"))

        assertTrue(UpdateCheck.compareVersions("v0.9.9", "1.0.0")!! < 0)
        assertTrue(UpdateCheck.compareVersions("v1.0.0", "1.0.1")!! < 0)
        assertFalse(UpdateCheck.isNewerVersion("v0.9.9", "1.0.0"))
        assertFalse(UpdateCheck.isNewerVersion("v1.0.0", "1.1.0"))

        assertEquals(AppVersion(1, 2, 3), UpdateCheck.parseVersion("1.2.3"))
        assertEquals("v1.2.3", UpdateCheck.parseVersion("1.2.3")?.displayTag)

        val invalid = listOf(
            null,
            "",
            "   ",
            "v1.2.0-rc1",
            "v1.2.0-beta.1",
            "1.2.0-alpha",
            "v1.2.0+build1",
            "v1.2.0a",
            "v1.2",
            "v1.2.3.4",
            "vv1.2.3",
            "v01.2.3",
            "v1.02.3",
            "-1.2.3",
            "latest",
            "v999999999999999.0.0"
        )
        for (raw in invalid) {
            assertNull("Expected null parse for '$raw'", UpdateCheck.parseVersion(raw))
            assertFalse("Expected isNewerVersion=false for '$raw'", UpdateCheck.isNewerVersion(raw, "1.0.0"))
        }
    }

    @Test
    fun parseReleaseJsonAcceptsValidStableAndRejectsDraftPrereleaseSuffixAndBadUrls() {
        val validUrl = "https://github.com/LiBro-Society/kyrn-android/releases/tag/v1.1.0"
        val validJson = """
            {
                "tag_name": "v1.1.0",
                "html_url": "$validUrl",
                "body": "Bug fixes and improvements.",
                "draft": false,
                "prerelease": false
            }
        """.trimIndent()
        val parsed = UpdateCheck.parseReleaseJson(validJson)
        assertNotNull(parsed)
        assertEquals(AppVersion(1, 1, 0), parsed!!.version)
        assertEquals(validUrl, parsed.htmlUrl)
        assertFalse(parsed.isSecurityImportant)

        val nullBody = UpdateCheck.parseReleaseJson(
            """{"tag_name":"1.1.0","html_url":"$validUrl","body":null,"draft":false,"prerelease":false}"""
        )
        assertEquals(LatestRelease(AppVersion(1, 1, 0), validUrl, false), nullBody)

        val rejected = listOf(
            "",
            "not json",
            "[]",
            "null",
            "{}",
            """{"tag_name":"v1.1.0","html_url":"$validUrl","draft":true,"prerelease":false}""",
            """{"tag_name":"v1.1.0","html_url":"$validUrl","draft":false,"prerelease":true}""",
            """{"tag_name":"v1.2.0-rc1","html_url":"$validUrl","draft":false,"prerelease":false}""",
            """{"html_url":"$validUrl","draft":false,"prerelease":false}""",
            """{"tag_name":"v1.1.0","draft":false,"prerelease":false}""",
            """{"tag_name":110,"html_url":"$validUrl","draft":false,"prerelease":false}""",
            """{"tag_name":"v1.1.0","html_url":"$validUrl","draft":"false","prerelease":false}""",
            """{"tag_name":"v1.1.0","html_url":"$validUrl","draft":false,"prerelease":0}""",
            """{"tag_name":"v1.1.0","html_url":"$validUrl","body":{},"draft":false,"prerelease":false}""",
            """{"tag_name":"v1.1.0","html_url":"http://github.com/LiBro-Society/kyrn-android/releases/tag/v1.1.0"}""",
            """{"tag_name":"v1.1.0","html_url":"https://evil.example/LiBro-Society/kyrn-android/releases/tag/v1.1.0"}""",
            """{"tag_name":"v1.1.0","html_url":"https://github.com.evil.example/releases/tag/v1.1.0"}""",
            """{"tag_name":"v1.1.0","html_url":"https://user:pass@github.com/LiBro-Society/kyrn-android/releases/tag/v1.1.0"}""",
            """{"tag_name":"v1.1.0","html_url":"https://github.com:8443/LiBro-Society/kyrn-android/releases/tag/v1.1.0"}""",
            """{"tag_name":"v1.1.0","html_url":"https://github.com/"}""",
            """{"tag_name":"v1.1.0","html_url":"javascript:alert(1)"}"""
        )
        for (payload in rejected) {
            assertNull("Expected null for payload: $payload", UpdateCheck.parseReleaseJson(payload))
        }
    }

    @Test
    fun securityLineDetectionMatchesTrimmedExactLineCaseInsensitively() {
        assertTrue(UpdateCheck.hasImportantSecurityLine("security: important"))
        assertTrue(UpdateCheck.hasImportantSecurityLine("  Security: Important  "))
        assertTrue(UpdateCheck.hasImportantSecurityLine("Release notes\r\n\tSECURITY: IMPORTANT \r\nDetails"))
        assertTrue(UpdateCheck.hasImportantSecurityLine("First line\nsecurity: important"))

        assertFalse(UpdateCheck.hasImportantSecurityLine(null))
        assertFalse(UpdateCheck.hasImportantSecurityLine(""))
        assertFalse(UpdateCheck.hasImportantSecurityLine("Note: security: important"))
        assertFalse(UpdateCheck.hasImportantSecurityLine("security: important fix"))
        assertFalse(UpdateCheck.hasImportantSecurityLine("security:important"))
        assertFalse(UpdateCheck.hasImportantSecurityLine("security: low"))
    }

    @Test
    fun bannerForFormatsExactTextAndHonorsDismissedVersionRule() {
        val url = "https://github.com/LiBro-Society/kyrn-android/releases/tag/v1.1.0"
        val normalRelease = LatestRelease(AppVersion(1, 1, 0), url, isSecurityImportant = false)
        val normalBanner = UpdateCheck.bannerFor(normalRelease, currentVersionName = "1.0.0", dismissedVersion = null)
        assertNotNull(normalBanner)
        assertEquals("Update available: Kyrn v1.1.0", normalBanner!!.title)
        assertNull(normalBanner.subtitle)
        assertFalse(normalBanner.isSecurityImportant)

        val securityRelease = LatestRelease(AppVersion(1, 1, 0), url, isSecurityImportant = true)
        val securityBanner = UpdateCheck.bannerFor(securityRelease, currentVersionName = "1.0.0", dismissedVersion = null)
        assertNotNull(securityBanner)
        assertEquals("Important security update", securityBanner!!.title)
        assertEquals("Update available: Kyrn v1.1.0", securityBanner.subtitle)
        assertTrue(securityBanner.isSecurityImportant)

        assertNull(UpdateCheck.bannerFor(normalRelease, currentVersionName = "1.1.0", dismissedVersion = null))
        assertNull(UpdateCheck.bannerFor(normalRelease, currentVersionName = "1.2.0", dismissedVersion = null))

        assertNull(UpdateCheck.bannerFor(normalRelease, currentVersionName = "1.0.0", dismissedVersion = "v1.1.0"))
        assertNull(UpdateCheck.bannerFor(normalRelease, currentVersionName = "1.0.0", dismissedVersion = "1.1.0"))
        val newerRelease = LatestRelease(
            AppVersion(1, 1, 1),
            "https://github.com/LiBro-Society/kyrn-android/releases/tag/v1.1.1",
            isSecurityImportant = false
        )
        val newerBanner = UpdateCheck.bannerFor(newerRelease, currentVersionName = "1.0.0", dismissedVersion = "v1.1.0")
        assertNotNull(newerBanner)
        assertEquals("Update available: Kyrn v1.1.1", newerBanner!!.title)
    }

    @Test
    fun shouldCheckEnforcesToggleAndTwentyFourHourThrottle() {
        val t0 = 1_000_000_000L
        assertFalse(UpdateCheck.shouldCheck(enabled = false, lastCheckedAtMs = 0L, nowMs = t0))
        assertFalse(UpdateCheck.shouldCheck(enabled = false, lastCheckedAtMs = t0, nowMs = t0 + UpdateCheck.CHECK_INTERVAL_MS))

        assertTrue(UpdateCheck.shouldCheck(enabled = true, lastCheckedAtMs = 0L, nowMs = t0))
        assertFalse(
            UpdateCheck.shouldCheck(
                enabled = true,
                lastCheckedAtMs = t0,
                nowMs = t0 + UpdateCheck.CHECK_INTERVAL_MS - 1L
            )
        )
        assertTrue(
            UpdateCheck.shouldCheck(
                enabled = true,
                lastCheckedAtMs = t0,
                nowMs = t0 + UpdateCheck.CHECK_INTERVAL_MS
            )
        )
    }
}
