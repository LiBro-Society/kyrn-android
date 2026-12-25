package app.kyrn.feed

import app.kyrn.net.HttpClientProvider
import kotlinx.coroutines.runBlocking
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Random

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class Nip05VerifierTest {
    private val validPubkey = "34df74b6822225600bb5ced1e8d3de685a27ec96f7c8a7dad8315b003b30646c"
    private val otherPubkey = "1111111111111111111111111111111111111111111111111111111111111111"

    @Before
    fun setUp() {
        Nip05Verifier.clearCache()
    }

    @After
    fun tearDown() {
        Nip05Verifier.clearCache()
    }

    @Test
    fun parseAcceptsValidIdentifiersAndNormalizes() {
        val normal = Nip05Verifier.parse("  Krypto.Anarch@KYRN.APP  ")
        assertNotNull(normal)
        assertEquals("krypto.anarch", normal!!.localPart)
        assertEquals("kyrn.app", normal.domain)
        assertEquals("krypto.anarch@kyrn.app", normal.canonical)
        assertEquals("krypto.anarch@kyrn.app", normal.displayLabel)

        val root = Nip05Verifier.parse("_@kyrn.app")
        assertNotNull(root)
        assertEquals("_", root!!.localPart)
        assertEquals("kyrn.app", root.domain)
        assertEquals("kyrn.app", root.displayLabel)

        val sub = Nip05Verifier.parse("alice_1-2@sub.example.co.uk")
        assertNotNull(sub)
        assertEquals("alice_1-2@sub.example.co.uk", sub!!.displayLabel)
    }

    @Test
    fun parseRejectsMalformedAndUnsafeIdentifiers() {
        val bad = listOf(
            null,
            "",
            "   ",
            "no-at-sign.com",
            "@kyrn.app",
            "alice@",
            "a@b@kyrn.app",
            "alice@localhost",
            "alice@host.local",
            "alice@printer.internal",
            "alice@127.0.0.1",
            "alice@10.0.0.1",
            "alice@[::1]",
            "alice@kyrn.app:8443",
            "alice@kyrn.app/path",
            "alice@kyrn..app",
            "alice@-kyrn.app",
            "alice@kyrn-.app",
            "alice@singlelabel",
            "alice@kyrn.123",
            "alice@kyrn.a",
            "ali ce@kyrn.app",
            "alice\n@kyrn.app",
            "${"a".repeat(65)}@kyrn.app",
            "alice@${"a".repeat(64)}.com",
            "alice@${"a.".repeat(130)}com",
            "alice/bob@kyrn.app",
            "alice?x=1@kyrn.app"
        )
        for (input in bad) {
            assertNull("expected rejection for: $input", Nip05Verifier.parse(input))
        }
    }

    @Test
    fun parseResponseValidatesExactPubkeyAndRejectsBadPayloads() {
        assertTrue(
            Nip05Verifier.parseResponse(
                """{"names":{"krypto.anarch":"$validPubkey"}}""",
                "krypto.anarch",
                validPubkey
            )
        )
        assertTrue(
            Nip05Verifier.parseResponse(
                """{"names":{"Krypto.Anarch":"${validPubkey.uppercase()}"}}""",
                "krypto.anarch",
                validPubkey
            )
        )
        assertFalse(
            Nip05Verifier.parseResponse(
                """{"names":{"krypto.anarch":"$otherPubkey"}}""",
                "krypto.anarch",
                validPubkey
            )
        )
        assertFalse(
            Nip05Verifier.parseResponse(
                """{"names":{"alice":"$validPubkey","Alice":"$otherPubkey"}}""",
                "alice",
                validPubkey
            )
        )
        assertFalse(Nip05Verifier.parseResponse("""{"names":{"alice":"npub1qqqq"}}""", "alice", validPubkey))
        assertFalse(Nip05Verifier.parseResponse("""{"names":{"alice":123}}""", "alice", validPubkey))
        assertFalse(Nip05Verifier.parseResponse("""{"names":["$validPubkey"]}""", "alice", validPubkey))
        assertFalse(Nip05Verifier.parseResponse("""[]""", "alice", validPubkey))
        assertFalse(Nip05Verifier.parseResponse("""not json""", "alice", validPubkey))
        assertFalse(Nip05Verifier.parseResponse("", "alice", validPubkey))
    }

    private fun resp(code: Int, body: String, location: String? = null): MockResponse {
        val b = MockResponse.Builder().code(code).addHeader("Connection", "close")
        if (location != null) b.addHeader("Location", location)
        return b.body(body).build()
    }

    @Test
    fun verifyHttpSuccessRedirectRejectOversizeAndCacheTtl() = runBlocking {
        val server = MockWebServer()
        server.start()
        try {
            val baseUrl = server.url("/.well-known/nostr.json")
            val client = OkHttpClient.Builder()
                .followRedirects(false)
                .followSslRedirects(false)
                .build()
            var clockMs = 10_000L
            val provider = { client to HttpClientProvider.Route.DIRECT }

            server.enqueue(resp(200, """{"names":{"krypto.anarch":"$validPubkey"}}"""))
            val label = Nip05Verifier.verifyInternal(
                pubkeyHex = validPubkey,
                rawNip05 = "krypto.anarch@kyrn.app",
                urlBuilder = { parsed -> baseUrl.newBuilder().addQueryParameter("name", parsed.localPart).build() },
                routedClientProvider = provider,
                nowMsProvider = { clockMs }
            )
            assertEquals("krypto.anarch@kyrn.app", label)
            assertEquals(1, server.requestCount)
            assertEquals("/.well-known/nostr.json?name=krypto.anarch", server.takeRequest().target)

            val cached = Nip05Verifier.verifyInternal(
                pubkeyHex = validPubkey,
                rawNip05 = "krypto.anarch@kyrn.app",
                urlBuilder = { baseUrl },
                routedClientProvider = provider,
                nowMsProvider = { clockMs + 60_000L }
            )
            assertEquals("krypto.anarch@kyrn.app", cached)
            assertEquals(1, server.requestCount)

            clockMs += Nip05Verifier.POSITIVE_TTL_MS + 1L
            server.enqueue(resp(302, "", server.url("/redirected").toString()))
            val redirected = Nip05Verifier.verifyInternal(
                pubkeyHex = validPubkey,
                rawNip05 = "krypto.anarch@kyrn.app",
                urlBuilder = { baseUrl },
                routedClientProvider = provider,
                nowMsProvider = { clockMs }
            )
            assertNull(redirected)
            assertEquals(2, server.requestCount)

            clockMs += Nip05Verifier.NEGATIVE_TTL_MS + 1L
            val pad = " ".repeat(Nip05Verifier.MAX_RESPONSE_BYTES + 1024)
            server.enqueue(resp(200, """{"names":{"krypto.anarch":"$validPubkey"},"pad":"$pad"}"""))
            val oversized = Nip05Verifier.verifyInternal(
                pubkeyHex = validPubkey,
                rawNip05 = "krypto.anarch@kyrn.app",
                urlBuilder = { baseUrl },
                routedClientProvider = provider,
                nowMsProvider = { clockMs }
            )
            assertNull(oversized)
            assertEquals(3, server.requestCount)
        } finally {
            server.close()
        }
    }
    @Test
    fun malformedInputFuzzSuiteNeverCrashesOrAcceptsGarbage() {
        val rng = Random(0x5EED_0505L)
        val alphabet = "abcdefghijklmnopqrstuvwxyzABCDEFGHIJKLMNOPQRSTUVWXYZ0123456789@._-:/?&#[]{}()\"'\\\u0000\r\n\t "

        repeat(400) {
            val len = rng.nextInt(320)
            val sb = StringBuilder(len)
            repeat(len) { sb.append(alphabet[rng.nextInt(alphabet.length)]) }
            val result = Nip05Verifier.parse(sb.toString())
            if (result != null) {
                assertTrue(result.localPart.length in 1..Nip05Verifier.MAX_LOCAL_CHARS)
                assertTrue(result.domain.length in 3..Nip05Verifier.MAX_DOMAIN_CHARS)
                assertTrue(result.domain.contains('.'))
            }
        }

        val baseValid = """{"names":{"krypto.anarch":"$validPubkey","other":"$otherPubkey"}}"""
        for (i in 0 until baseValid.length) {
            assertFalse(Nip05Verifier.parseResponse(baseValid.substring(0, i), "krypto.anarch", validPubkey))
        }
        val huge = "x".repeat(Nip05Verifier.MAX_RESPONSE_BYTES + 10)
        assertFalse(Nip05Verifier.parseResponse(huge, "krypto.anarch", validPubkey))

        repeat(400) {
            val mutated = if (rng.nextBoolean()) {
                val chars = baseValid.toCharArray()
                val flips = 1 + rng.nextInt(6)
                repeat(flips) {
                    val idx = rng.nextInt(chars.size)
                    chars[idx] = alphabet[rng.nextInt(alphabet.length)]
                }
                String(chars)
            } else {
                val len = rng.nextInt(256)
                buildString(len) { repeat(len) { append(alphabet[rng.nextInt(alphabet.length)]) } }
            }
            Nip05Verifier.parseResponse(mutated, "krypto.anarch", validPubkey)
        }
    }

    @Test
    fun parseResponseRejectsDuplicateExactKeysAndLenientJson() {
        val dupNames = """{"names":{"alice":"$otherPubkey","alice":"$validPubkey"}}"""
        assertFalse(Nip05Verifier.parseResponse(dupNames, "alice", validPubkey))

        val dupTop = """{"names":{"alice":"$otherPubkey"},"names":{"alice":"$validPubkey"}}"""
        assertFalse(Nip05Verifier.parseResponse(dupTop, "alice", validPubkey))

        val lenient = """/*comment*/{names:{alice:'$validPubkey',}}"""
        assertFalse(Nip05Verifier.parseResponse(lenient, "alice", validPubkey))

        assertNull(Nip05Verifier.parse("alice@127.0x1"))
        assertNull(Nip05Verifier.parse("alice@0x7f.0.0.1"))
    }

    @Test
    fun onionSkippedOnDirectAndTransient503NotNegativelyCached() = runBlocking {
        val server = MockWebServer()
        server.enqueue(resp(503, "busy"))
        server.enqueue(resp(200, """{"names":{"alice":"$validPubkey"}}"""))
        server.start()
        try {
            val baseClient = OkHttpClient.Builder().build()
            val directProvider: () -> Pair<OkHttpClient, HttpClientProvider.Route> = {
                baseClient to HttpClientProvider.Route.DIRECT
            }
            val onionRes = Nip05Verifier.verifyInternal(
                pubkeyHex = validPubkey,
                rawNip05 = "alice@example.onion",
                urlBuilder = { server.url("/.well-known/nostr.json?name=${it.localPart}") },
                routedClientProvider = directProvider,
                nowMsProvider = { 10_000L }
            )
            assertNull(onionRes)
            assertEquals(0, server.requestCount)

            val first = Nip05Verifier.verifyInternal(
                pubkeyHex = validPubkey,
                rawNip05 = "alice@retry.example",
                urlBuilder = { server.url("/.well-known/nostr.json?name=${it.localPart}") },
                routedClientProvider = directProvider,
                nowMsProvider = { 10_000L }
            )
            assertNull(first)
            val second = Nip05Verifier.verifyInternal(
                pubkeyHex = validPubkey,
                rawNip05 = "alice@retry.example",
                urlBuilder = { server.url("/.well-known/nostr.json?name=${it.localPart}") },
                routedClientProvider = directProvider,
                nowMsProvider = { 11_000L }
            )
            assertEquals("alice@retry.example", second)
            assertEquals(2, server.requestCount)
        } finally {
            server.close()
        }
    }

    @Test
    fun clearCacheDuringInFlightVerifyPreventsPostWipeWriteBack() = runBlocking {
        val server = MockWebServer()
        server.enqueue(resp(200, """{"names":{"alice":"$validPubkey"}}"""))
        server.start()
        try {
            val baseClient = OkHttpClient.Builder().build()
            val provider: () -> Pair<OkHttpClient, HttpClientProvider.Route> = {
                baseClient to HttpClientProvider.Route.DIRECT
            }
            var clockMs = 1_000_000L
            val label = Nip05Verifier.verifyInternal(
                pubkeyHex = validPubkey,
                rawNip05 = "alice@example.com",
                urlBuilder = {
                    Nip05Verifier.clearCache()
                    server.url("/.well-known/nostr.json?name=${it.localPart}")
                },
                routedClientProvider = provider,
                nowMsProvider = { clockMs }
            )
            assertEquals("alice@example.com", label)
            server.enqueue(resp(200, """{"names":{"alice":"$validPubkey"}}"""))
            clockMs += 1_000L
            val second = Nip05Verifier.verifyInternal(
                pubkeyHex = validPubkey,
                rawNip05 = "alice@example.com",
                urlBuilder = { server.url("/.well-known/nostr.json?name=${it.localPart}") },
                routedClientProvider = provider,
                nowMsProvider = { clockMs }
            )
            assertEquals("alice@example.com", second)
            assertEquals(2, server.requestCount)
        } finally {
            server.close()
        }
    }
}
