package app.kyrn.update

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import app.kyrn.net.HttpClientProvider
import app.kyrn.services.KyrnPrefs
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class UpdateCheckerTest {
    private val trackedClients = mutableListOf<OkHttpClient>()

    @After
    fun tearDown() {
        trackedClients.forEach { client ->
            runCatching { client.dispatcher.cancelAll() }
            runCatching { client.dispatcher.executorService.shutdown() }
            runCatching { client.connectionPool.evictAll() }
        }
        trackedClients.clear()
        runCatching { HttpClientProvider.reset() }
        val context = ApplicationProvider.getApplicationContext<Context>()
        runCatching {
            context.getSharedPreferences(KyrnPrefs.SHELL, Context.MODE_PRIVATE).edit().clear().commit()
        }
    }

    private fun newClient(): OkHttpClient = OkHttpClient().also { trackedClients += it }

    private fun jsonResponse(code: Int, body: String): MockResponse =
        MockResponse.Builder()
            .code(code)
            .addHeader("Connection", "close")
            .body(body)
            .build()

    private fun releaseJson(
        tag: String,
        htmlUrl: String = "https://github.com/LiBro-Society/kyrn-android/releases/tag/$tag",
        body: String = "Release notes",
        draft: Boolean = false,
        prerelease: Boolean = false
    ): String {
        val escapedBody = body
            .replace("\\", "\\\\")
            .replace("\"", "\\\"")
            .replace("\r", "\\r")
            .replace("\n", "\\n")
        return """{"tag_name":"$tag","html_url":"$htmlUrl","body":"$escapedBody","draft":$draft,"prerelease":$prerelease}"""
    }

    @Test
    fun newerReleaseBuildsBannerAndSendsNoExtraHeaders() = runTest {
        val server = MockWebServer()
        server.start()
        try {
            val url = "https://github.com/LiBro-Society/kyrn-android/releases/tag/v1.1.0"
            server.enqueue(jsonResponse(200, releaseJson("v1.1.0", htmlUrl = url)))

            val checker = UpdateChecker(
                store = InMemoryUpdateStore(),
                currentVersionName = "1.0.0",
                clientProvider = { newClient() },
                clock = { 10_000_000L },
                ioDispatcher = Dispatchers.IO,
                releaseUrl = server.url("/repos/LiBro-Society/kyrn-android/releases/latest").toString()
            )

            val banner = checker.checkIfDue()
            assertNotNull(banner)
            assertEquals("Update available: Kyrn v1.1.0", banner!!.title)
            assertNull(banner.subtitle)
            assertEquals(url, banner.htmlUrl)
            assertFalse(banner.isSecurityImportant)
            assertEquals(banner, checker.banner.value)
            assertEquals(1, server.requestCount)

            val recorded = server.takeRequest(5, TimeUnit.SECONDS)
            assertNotNull(recorded)
            assertNull("Must not add custom Accept header", recorded!!.headers["Accept"])
            assertNull("Must not add Authorization header", recorded.headers["Authorization"])
            assertNull("Must not add X-GitHub-Api-Version header", recorded.headers["X-GitHub-Api-Version"])
            assertFalse(
                "GitHub request must not send Kyrn User-Agent",
                recorded.headers["User-Agent"].orEmpty().startsWith("Kyrn/")
            )
        } finally {
            server.close()
        }
    }

    @Test
    fun securityImportantReleaseProducesSecurityTitleAndVersionLine() = runTest {
        val server = MockWebServer()
        server.start()
        try {
            server.enqueue(
                jsonResponse(
                    200,
                    releaseJson(
                        tag = "v1.2.0",
                        body = "Fixes.\r\n  Security: Important  \r\nUpgrade soon."
                    )
                )
            )
            val checker = UpdateChecker(
                store = InMemoryUpdateStore(),
                currentVersionName = "1.1.0",
                clientProvider = { newClient() },
                clock = { 20_000_000L },
                ioDispatcher = Dispatchers.IO,
                releaseUrl = server.url("/latest").toString()
            )

            val banner = checker.checkIfDue()
            assertNotNull(banner)
            assertTrue(banner!!.isSecurityImportant)
            assertEquals("Important security update", banner.title)
            assertEquals("Update available: Kyrn v1.2.0", banner.subtitle)
        } finally {
            server.close()
        }
    }

    @Test
    fun throttlePreventsSecondRequestInside24HoursAndAllowsOneAfter() = runTest {
        val server = MockWebServer()
        server.start()
        try {
            var now = 100_000_000L
            server.enqueue(jsonResponse(200, releaseJson("v1.1.0")))
            server.enqueue(jsonResponse(200, releaseJson("v1.2.0")))

            val client = newClient()
            val checker = UpdateChecker(
                store = InMemoryUpdateStore(),
                currentVersionName = "1.0.0",
                clientProvider = { client },
                clock = { now },
                ioDispatcher = Dispatchers.IO,
                releaseUrl = server.url("/latest").toString()
            )

            val first = checker.checkIfDue()
            assertEquals("Update available: Kyrn v1.1.0", first?.title)
            assertEquals(1, server.requestCount)

            now += UpdateCheck.CHECK_INTERVAL_MS - 1L
            val throttled = checker.checkIfDue()
            assertEquals("Update available: Kyrn v1.1.0", throttled?.title)
            assertEquals(1, server.requestCount)

            now += 1L
            val second = checker.checkIfDue()
            assertEquals("Update available: Kyrn v1.2.0", second?.title)
            assertEquals(2, server.requestCount)
        } finally {
            server.close()
        }
    }

    @Test
    fun failedHttpRequestAlsoCountsToward24HourThrottle() = runTest {
        val server = MockWebServer()
        server.start()
        try {
            var now = 200_000_000L
            server.enqueue(jsonResponse(500, "internal error"))
            server.enqueue(jsonResponse(200, releaseJson("v1.1.0")))

            val client = newClient()
            val checker = UpdateChecker(
                store = InMemoryUpdateStore(),
                currentVersionName = "1.0.0",
                clientProvider = { client },
                clock = { now },
                ioDispatcher = Dispatchers.IO,
                releaseUrl = server.url("/latest").toString()
            )

            assertNull(checker.checkIfDue())
            assertNull(checker.banner.value)
            assertEquals(1, server.requestCount)

            now += 12L * 60L * 60L * 1000L
            assertNull(checker.checkIfDue())
            assertEquals(1, server.requestCount)

            now += 12L * 60L * 60L * 1000L
            val recovered = checker.checkIfDue()
            assertEquals("Update available: Kyrn v1.1.0", recovered?.title)
            assertEquals(2, server.requestCount)
        } finally {
            server.close()
        }
    }

    @Test
    fun toggleOffMakesNoRequestAndHidesBanner() = runTest {
        val server = MockWebServer()
        server.start()
        try {
            var now = 300_000_000L
            server.enqueue(jsonResponse(200, releaseJson("v1.1.0")))

            val client = newClient()
            val store = InMemoryUpdateStore(enabled = false)
            val checker = UpdateChecker(
                store = store,
                currentVersionName = "1.0.0",
                clientProvider = { client },
                clock = { now },
                ioDispatcher = Dispatchers.IO,
                releaseUrl = server.url("/latest").toString()
            )

            assertNull(checker.checkIfDue())
            assertEquals(0, server.requestCount)
            assertFalse(checker.enabled.value)

            checker.setEnabled(true)
            assertTrue(checker.enabled.value)
            val banner = checker.checkIfDue()
            assertEquals("Update available: Kyrn v1.1.0", banner?.title)
            assertEquals(1, server.requestCount)

            checker.setEnabled(false)
            assertNull(checker.banner.value)
            now += UpdateCheck.CHECK_INTERVAL_MS * 2
            assertNull(checker.checkIfDue())
            assertEquals(1, server.requestCount)
        } finally {
            server.close()
        }
    }

    @Test
    fun parseFailuresAndErrorResponsesAreSilentWithNoBanner() = runTest {
        val server = MockWebServer()
        server.start()
        try {
            var now = 400_000_000L
            val responses = listOf(
                jsonResponse(200, "{bad json"),
                jsonResponse(200, """{"html_url":"https://github.com/LiBro-Society/kyrn-android/releases/tag/v1.1.0"}"""),
                jsonResponse(200, """{"tag_name":"v1.1.0"}"""),
                jsonResponse(200, releaseJson("v1.1.0", htmlUrl = "https://evil.example/v1.1.0")),
                jsonResponse(200, releaseJson("v1.1.0", draft = true)),
                jsonResponse(200, releaseJson("v1.1.0", prerelease = true)),
                jsonResponse(200, releaseJson("v1.2.0-rc1")),
                jsonResponse(500, "server error")
            )
            responses.forEach(server::enqueue)

            val client = newClient()
            val checker = UpdateChecker(
                store = InMemoryUpdateStore(),
                currentVersionName = "1.0.0",
                clientProvider = { client },
                clock = { now },
                ioDispatcher = Dispatchers.IO,
                releaseUrl = server.url("/latest").toString()
            )

            for (i in responses.indices) {
                val result = checker.checkIfDue()
                assertNull("Expected null banner for case $i", result)
                assertNull("Expected null banner StateFlow for case $i", checker.banner.value)
                now += UpdateCheck.CHECK_INTERVAL_MS
            }
            assertEquals(responses.size, server.requestCount)
        } finally {
            server.close()
        }
    }

    @Test
    fun dismissedVersionStaysHiddenWhileNewerVersionShowsAgain() = runTest {
        val server = MockWebServer()
        server.start()
        try {
            var now = 500_000_000L
            server.enqueue(jsonResponse(200, releaseJson("v1.1.0")))
            server.enqueue(jsonResponse(200, releaseJson("v1.1.0")))
            server.enqueue(jsonResponse(200, releaseJson("v1.2.0")))

            val client = newClient()
            val store = InMemoryUpdateStore()
            val checker = UpdateChecker(
                store = store,
                currentVersionName = "1.0.0",
                clientProvider = { client },
                clock = { now },
                ioDispatcher = Dispatchers.IO,
                releaseUrl = server.url("/latest").toString()
            )

            val shown = checker.checkIfDue()
            assertEquals("Update available: Kyrn v1.1.0", shown?.title)

            checker.dismiss(AppVersion(1, 1, 0))
            assertNull(checker.banner.value)
            assertEquals("v1.1.0", store.dismissedVersion())

            now += UpdateCheck.CHECK_INTERVAL_MS
            assertNull(checker.checkIfDue())
            assertNull(checker.banner.value)

            now += UpdateCheck.CHECK_INTERVAL_MS
            val newer = checker.checkIfDue()
            assertNotNull(newer)
            assertEquals("Update available: Kyrn v1.2.0", newer!!.title)
            assertEquals(newer, checker.banner.value)
        } finally {
            server.close()
        }
    }

    @Test
    fun sharedPreferencesStorePersistsInKyrnShellAndDefaultsEnabled() {
        val context = ApplicationProvider.getApplicationContext<Context>()
        val store = SharedPreferencesUpdateStore(context)

        assertTrue("Check for updates must be on by default", store.isEnabled())
        assertEquals(0L, store.lastCheckedAtMs())
        assertNull(store.dismissedVersion())
        assertNull(store.cachedRelease())

        val release = LatestRelease(
            version = AppVersion(1, 3, 0),
            htmlUrl = "https://github.com/LiBro-Society/kyrn-android/releases/tag/v1.3.0",
            isSecurityImportant = true
        )
        store.setEnabled(false)
        store.setLastCheckedAtMs(1_234_567L)
        store.setDismissedVersion("v1.2.0")
        store.setCachedRelease(release)

        val reloaded = SharedPreferencesUpdateStore(context)
        assertFalse(reloaded.isEnabled())
        assertEquals(1_234_567L, reloaded.lastCheckedAtMs())
        assertEquals("v1.2.0", reloaded.dismissedVersion())
        assertEquals(release, reloaded.cachedRelease())

        val rawShell = context.getSharedPreferences(KyrnPrefs.SHELL, Context.MODE_PRIVATE)
        assertFalse(rawShell.getBoolean(SharedPreferencesUpdateStore.KEY_ENABLED, true))
        assertEquals(1_234_567L, rawShell.getLong(SharedPreferencesUpdateStore.KEY_LAST_CHECKED_AT_MS, 0L))
        assertEquals("v1.2.0", rawShell.getString(SharedPreferencesUpdateStore.KEY_DISMISSED_VERSION, null))
    }

    @Test
    fun redirectsAreNotFollowedAndOversizedResponsesAreRejected() = runTest {
        val server = MockWebServer()
        server.start()
        try {
            var now = 600_000_000L
            server.enqueue(
                MockResponse.Builder()
                    .code(301)
                    .addHeader("Location", server.url("/redirected").toString())
                    .addHeader("Connection", "close")
                    .build()
            )
            server.enqueue(
                MockResponse.Builder()
                    .code(302)
                    .addHeader("Location", server.url("/redirected").toString())
                    .addHeader("Connection", "close")
                    .build()
            )
            val oversizedPadding = "a".repeat(UpdateCheck.MAX_RESPONSE_BYTES + 128)
            server.enqueue(
                jsonResponse(200, releaseJson("v1.5.0", body = oversizedPadding))
            )

            val client = newClient()
            val checker = UpdateChecker(
                store = InMemoryUpdateStore(),
                currentVersionName = "1.0.0",
                clientProvider = { client },
                clock = { now },
                ioDispatcher = Dispatchers.IO,
                releaseUrl = server.url("/latest").toString()
            )

            repeat(3) {
                assertNull(checker.checkIfDue())
                assertNull(checker.banner.value)
                now += UpdateCheck.CHECK_INTERVAL_MS
            }
            assertEquals(3, server.requestCount)
        } finally {
            server.close()
        }
    }
}
