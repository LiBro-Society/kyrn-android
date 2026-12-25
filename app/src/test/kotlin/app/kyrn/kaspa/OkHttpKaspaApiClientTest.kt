package app.kyrn.kaspa

import app.kyrn.feed.ConnectionAdvisor
import app.kyrn.kaspa.core.RawTransaction
import app.kyrn.kaspa.core.UtxoEntry
import app.kyrn.kaspa.core.UtxoMath
import com.google.gson.GsonBuilder
import com.google.gson.JsonParseException
import com.google.gson.reflect.TypeToken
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
import java.io.IOException
import java.util.Random
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class OkHttpKaspaApiClientTest {
    private companion object {
        const val TEST_ADDR = "kaspa:qq0000000000000000000000000000000000000000000000000000000000"
        const val TEST_TX_ID = "0123456789abcdef0123456789abcdef0123456789abcdef0123456789abcdef"
        const val TEST_SPK = "200000000000000000000000000000000000000000000000000000000000000000ac"
    }

    private val trackedClients = mutableListOf<OkHttpClient>()

    @After
    fun tearDown() {
        trackedClients.forEach { client ->
            runCatching { client.dispatcher.cancelAll() }
            runCatching { client.dispatcher.executorService.shutdown() }
            runCatching { client.connectionPool.evictAll() }
        }
        trackedClients.clear()
        ConnectionAdvisor.reset()
    }

    private fun newClient(configure: OkHttpClient.Builder.() -> Unit = {}): OkHttpClient =
        OkHttpClient.Builder().apply(configure).build().also { trackedClients += it }

    private fun testClient(
        baseUrl: String,
        clientProvider: () -> OkHttpClient = { newClient() },
        trackConnectionAdvisor: Boolean = false,
        fallbackBaseUrl: String? = null,
        maxResponseBytes: Int = OkHttpKaspaApiClient.MAX_RESPONSE_BYTES
    ): OkHttpKaspaApiClient = OkHttpKaspaApiClient(
        baseUrl = baseUrl,
        clientProvider = clientProvider,
        trackConnectionAdvisor = trackConnectionAdvisor,
        fallbackBaseUrl = fallbackBaseUrl,
        maxResponseBytes = maxResponseBytes
    )

    private fun jsonResponse(code: Int, body: String): MockResponse =
        MockResponse.Builder()
            .code(code)
            .addHeader("Connection", "close")
            .body(body)
            .build()

    @Test
    fun defaultConstantsKeepApiKaspaOrgPrimaryAndKyrnFallback() {
        assertEquals("https://api.kaspa.org", OkHttpKaspaApiClient.DEFAULT_BASE_URL)
        assertEquals("https://kaspa-api.kyrn.app", OkHttpKaspaApiClient.DEFAULT_FALLBACK_BASE_URL)
    }

    @Test
    fun publicConstructorValidatesHttpsBaseAndFallbackUrls() {
        val sharedClient = newClient()
        assertNotNull(OkHttpKaspaApiClient(clientProvider = { sharedClient }))
        assertNotNull(
            OkHttpKaspaApiClient(
                baseUrl = "  https://api.kaspa.org/  ",
                clientProvider = { sharedClient }
            )
        )
        assertNotNull(
            OkHttpKaspaApiClient(
                baseUrl = "https://api.kaspa.org",
                clientProvider = { sharedClient },
                fallbackBaseUrl = null
            )
        )

        val badUrls = listOf(
            "http://api.kaspa.org",
            "http://127.0.0.1:8080",
            "https://user:pass@api.kaspa.org",
            "https://api.kaspa.org?x=1",
            "https://api.kaspa.org?",
            "https://api.kaspa.org#frag",
            "https://api.kaspa.org\nfoo",
            "https://api.kaspa.org/path with space",
            "not-a-url",
            "",
            "   "
        )
        for (bad in badUrls) {
            var baseThrew = false
            try {
                OkHttpKaspaApiClient(baseUrl = bad, clientProvider = { sharedClient })
            } catch (_: IllegalArgumentException) {
                baseThrew = true
            }
            assertTrue("Expected IllegalArgumentException for baseUrl='$bad'", baseThrew)

            var fallbackThrew = false
            try {
                OkHttpKaspaApiClient(
                    baseUrl = "https://api.kaspa.org",
                    clientProvider = { sharedClient },
                    fallbackBaseUrl = bad
                )
            } catch (_: IllegalArgumentException) {
                fallbackThrew = true
            }
            assertTrue("Expected IllegalArgumentException for fallbackBaseUrl='$bad'", fallbackThrew)
        }
    }

    @Test
    fun primarySuccessNeverTouchesFallback() = runTest {
        val primary = MockWebServer()
        val fallback = MockWebServer()
        primary.start()
        fallback.start()
        try {
            primary.enqueue(jsonResponse(200, """{"address":"$TEST_ADDR","balance":420000000}"""))
            val api = testClient(
                baseUrl = primary.url("").toString(),
                fallbackBaseUrl = fallback.url("").toString()
            )
            val bal = api.getBalance(TEST_ADDR)
            assertEquals(420_000_000L, bal.balance)
            assertEquals(1, primary.requestCount)
            assertEquals(0, fallback.requestCount)
        } finally {
            primary.close()
            fallback.close()
        }
    }

    @Test
    fun primary5xx429And403FallBackToSecondary() = runTest {
        val primary = MockWebServer()
        val fallback = MockWebServer()
        primary.start()
        fallback.start()
        try {
            val api = testClient(
                baseUrl = primary.url("").toString(),
                fallbackBaseUrl = fallback.url("").toString()
            )
            for (code in listOf(503, 500, 429, 403)) {
                primary.enqueue(jsonResponse(code, """{"detail":"blocked"}"""))
                fallback.enqueue(jsonResponse(200, """{"address":"$TEST_ADDR","balance":$code}"""))
                val bal = api.getBalance(TEST_ADDR)
                assertEquals(code.toLong(), bal.balance)
            }
            assertEquals(4, primary.requestCount)
            assertEquals(4, fallback.requestCount)
        } finally {
            primary.close()
            fallback.close()
        }
    }

    @Test
    fun primaryTransportErrorFallsBackToSecondary() = runTest {
        val primary = MockWebServer()
        val fallback = MockWebServer()
        primary.start()
        val deadPrimaryUrl = primary.url("").toString()
        primary.close()
        fallback.start()
        try {
            fallback.enqueue(jsonResponse(200, """{"address":"$TEST_ADDR","balance":777}"""))
            val api = testClient(
                baseUrl = deadPrimaryUrl,
                fallbackBaseUrl = fallback.url("").toString()
            )
            val bal = api.getBalance(TEST_ADDR)
            assertEquals(777L, bal.balance)
            assertEquals(1, fallback.requestCount)
        } finally {
            fallback.close()
        }
    }

    @Test
    fun primary400AndAllowed404DoNotFallBack() = runTest {
        val primary = MockWebServer()
        val fallback = MockWebServer()
        primary.start()
        fallback.start()
        try {
            val api = testClient(
                baseUrl = primary.url("").toString(),
                fallbackBaseUrl = fallback.url("").toString()
            )

            primary.enqueue(jsonResponse(400, """{"detail":"double spend"}"""))
            var got400 = false
            try {
                api.postTransaction(RawTransaction(inputs = emptyList(), outputs = emptyList()))
            } catch (e: KaspaHttpException) {
                got400 = e.code == 400
            }
            assertTrue("Expected KaspaHttpException(400)", got400)
            assertEquals(0, fallback.requestCount)

            primary.enqueue(jsonResponse(404, """{"detail":"not found"}"""))
            val tx = api.getTransaction(TEST_TX_ID)
            assertNull(tx)
            assertEquals(0, fallback.requestCount)
        } finally {
            primary.close()
            fallback.close()
        }
    }

    @Test
    fun postTransactionFallsBackOnlyOnNeverConnectedOr403_429_503() = runTest {
        val primary = MockWebServer()
        val fallback = MockWebServer()
        primary.start()
        fallback.start()
        try {
            val shortReadClient = newClient {
                readTimeout(150, TimeUnit.MILLISECONDS)
                connectTimeout(2, TimeUnit.SECONDS)
            }
            val api = testClient(
                baseUrl = primary.url("").toString(),
                clientProvider = { shortReadClient },
                fallbackBaseUrl = fallback.url("").toString()
            )

            for (code in listOf(403, 429, 503)) {
                primary.enqueue(jsonResponse(code, "blocked-$code"))
                fallback.enqueue(jsonResponse(200, """{"transactionId":"$TEST_TX_ID"}"""))
                val res = api.postTransaction(RawTransaction(inputs = emptyList(), outputs = emptyList()))
                assertEquals(TEST_TX_ID, res.transactionId)
            }
            assertEquals(3, primary.requestCount)
            assertEquals(3, fallback.requestCount)

            for (code in listOf(500, 502, 504)) {
                primary.enqueue(jsonResponse(code, "ambiguous-$code"))
                var thrown: Throwable? = null
                try {
                    api.postTransaction(RawTransaction(inputs = emptyList(), outputs = emptyList()))
                } catch (e: Throwable) {
                    thrown = e
                }
                assertTrue("Expected KaspaHttpException($code) but got $thrown", thrown is KaspaHttpException && thrown.code == code)
                assertTrue(SubmitConfirmation.isLostAnswer(thrown!!))
                assertFalse(SubmitConfirmation.neverConnected(thrown))
            }
            assertEquals("Ambiguous 500/502/504 must not invoke fallback", 3, fallback.requestCount)

            primary.enqueue(
                MockResponse.Builder()
                    .code(200)
                    .headersDelay(600, TimeUnit.MILLISECONDS)
                    .body("""{"transactionId":"$TEST_TX_ID"}""")
                    .build()
            )
            var timeoutErr: Throwable? = null
            try {
                api.postTransaction(RawTransaction(inputs = emptyList(), outputs = emptyList()))
            } catch (e: Throwable) {
                timeoutErr = e
            }
            assertTrue("Expected IOException on read timeout but got $timeoutErr", timeoutErr is IOException)
            assertTrue(SubmitConfirmation.isLostAnswer(timeoutErr!!))
            assertFalse(SubmitConfirmation.neverConnected(timeoutErr))
            assertEquals("Post-connect timeout on POST must not invoke fallback", 3, fallback.requestCount)
        } finally {
            primary.close()
            fallback.close()
        }
    }

    @Test
    fun fallbackFailurePreservesPrimaryErrorViaAddSuppressedAndSubmitConfirmation() = runTest {
        val primary = MockWebServer()
        val fallback = MockWebServer()
        primary.start()
        fallback.start()
        try {
            val api = testClient(
                baseUrl = primary.url("").toString(),
                fallbackBaseUrl = fallback.url("").toString()
            )

            primary.enqueue(jsonResponse(503, """{"detail":"service unavailable"}"""))
            fallback.enqueue(jsonResponse(400, """{"detail":"MissingOutpoint"}"""))
            var err503Then400: Throwable? = null
            try {
                api.postTransaction(RawTransaction(inputs = emptyList(), outputs = emptyList()))
            } catch (e: Throwable) {
                err503Then400 = e
            }
            assertTrue(err503Then400 is KaspaHttpException && err503Then400.code == 400)
            assertTrue(err503Then400!!.suppressed.any { it is KaspaHttpException && it.code == 503 })
            assertTrue(SubmitConfirmation.isLostAnswer(err503Then400))
            assertTrue(KaspaWalletEngine.isApiReachabilityError(err503Then400))

            primary.enqueue(jsonResponse(503, "down"))
            fallback.enqueue(jsonResponse(502, "bad gw"))
            var getErr: Throwable? = null
            try {
                api.getBalance(TEST_ADDR)
            } catch (e: Throwable) {
                getErr = e
            }
            assertTrue(getErr is KaspaHttpException && getErr.code == 502)
            assertTrue(getErr!!.suppressed.any { it is KaspaHttpException && it.code == 503 })
        } finally {
            primary.close()
            fallback.close()
        }

        val primary2 = MockWebServer()
        val deadFallback = MockWebServer()
        primary2.start()
        deadFallback.start()
        val deadFallbackUrl = deadFallback.url("").toString()
        deadFallback.close()
        try {
            primary2.enqueue(jsonResponse(503, "unavailable"))
            val api = testClient(
                baseUrl = primary2.url("").toString(),
                fallbackBaseUrl = deadFallbackUrl
            )
            var err503ThenConn: Throwable? = null
            try {
                api.postTransaction(RawTransaction(inputs = emptyList(), outputs = emptyList()))
            } catch (e: Throwable) {
                err503ThenConn = e
            }
            assertNotNull(err503ThenConn)
            assertTrue(err503ThenConn!!.suppressed.any { it is KaspaHttpException && it.code == 503 })
            assertTrue(SubmitConfirmation.isLostAnswer(err503ThenConn))
            assertFalse(SubmitConfirmation.neverConnected(err503ThenConn) && !SubmitConfirmation.isLostAnswer(err503ThenConn))
        } finally {
            primary2.close()
        }

        val deadPrimary = MockWebServer()
        deadPrimary.start()
        val deadPrimaryUrl = deadPrimary.url("").toString()
        deadPrimary.close()
        val apiBothDead = testClient(
            baseUrl = deadPrimaryUrl,
            fallbackBaseUrl = deadFallbackUrl
        )
        var errBothConn: Throwable? = null
        try {
            apiBothDead.postTransaction(RawTransaction(inputs = emptyList(), outputs = emptyList()))
        } catch (e: Throwable) {
            errBothConn = e
        }
        assertNotNull(errBothConn)
        assertTrue(errBothConn!!.suppressed.isNotEmpty())
        assertTrue(SubmitConfirmation.neverConnected(errBothConn))
        assertFalse(SubmitConfirmation.isLostAnswer(errBothConn))
    }

    @Test
    fun torToggleDuringPrimaryFetchesFreshClientForFallback() = runTest {
        val fallback = MockWebServer()
        fallback.start()
        try {
            val directCalls = AtomicInteger(0)
            val torCalls = AtomicInteger(0)
            val activeClient = AtomicReference<OkHttpClient>()

            val torClient = newClient {
                addInterceptor { chain ->
                    torCalls.incrementAndGet()
                    chain.proceed(chain.request())
                }
            }
            val directClient = newClient {
                addInterceptor {
                    directCalls.incrementAndGet()
                    activeClient.set(torClient)
                    throw IOException("Canceled")
                }
            }
            activeClient.set(directClient)

            fallback.enqueue(jsonResponse(200, """{"address":"$TEST_ADDR","balance":987654}"""))
            val api = testClient(
                baseUrl = "http://127.0.0.1:1",
                clientProvider = { activeClient.get() },
                fallbackBaseUrl = fallback.url("").toString()
            )
            val bal = api.getBalance(TEST_ADDR)
            assertEquals(987_654L, bal.balance)
            assertEquals("Direct client should only have been used for primary", 1, directCalls.get())
            assertEquals("Fallback must use freshly swapped Tor client", 1, torCalls.get())
        } finally {
            fallback.close()
        }
    }

    @Test
    fun http403And3xxAnd429RecordConnectionAdvisorFailureAndReachability() = runTest {
        assertTrue(KaspaWalletEngine.isApiReachabilityError(KaspaHttpException(403, "cf block")))
        assertTrue(KaspaWalletEngine.isApiReachabilityError(KaspaHttpException(429, "rate limit")))
        assertTrue(KaspaWalletEngine.isApiReachabilityError(KaspaHttpException(307, "redirect")))
        assertTrue(KaspaWalletEngine.isApiReachabilityError(KaspaHttpException(503, "down")))
        assertFalse(KaspaWalletEngine.isApiReachabilityError(KaspaHttpException(400, "bad tx")))
        assertFalse(KaspaWalletEngine.isApiReachabilityError(KaspaHttpException(404, "not found")))
        assertFalse(KaspaWalletEngine.isApiReachabilityError(KaspaHttpException(422, "unprocessable")))

        val server = MockWebServer()
        server.start()
        try {
            for (code in listOf(403, 429, 307)) {
                ConnectionAdvisor.reset()
                val api = testClient(
                    baseUrl = server.url("").toString(),
                    trackConnectionAdvisor = true,
                    fallbackBaseUrl = null
                )
                repeat(ConnectionAdvisor.FAILURE_THRESHOLD) {
                    server.enqueue(jsonResponse(code, """{"detail":"err-$code"}"""))
                    try {
                        api.getBalance(TEST_ADDR)
                    } catch (_: KaspaHttpException) {
                    }
                }
                val banner = ConnectionAdvisor.banner.value
                assertNotNull("Expected ConnectionAdvisor banner after $code burst", banner)
                assertEquals(ConnectionAdvisor.Lane.WALLET, banner!!.lane)
            }
        } finally {
            ConnectionAdvisor.reset()
            server.close()
        }
    }

    @Test
    fun errorMessageAndRawBodyAreBoundedAndHandleNonStringDetail() = runTest {
        val server = MockWebServer()
        server.start()
        try {
            val api = testClient(baseUrl = server.url("").toString())

            server.enqueue(jsonResponse(400, """{"detail":null,"error":"real error"}"""))
            var err1: KaspaHttpException? = null
            try {
                api.getBalance(TEST_ADDR)
            } catch (e: KaspaHttpException) {
                err1 = e
            }
            assertEquals("real error", err1?.message)

            server.enqueue(jsonResponse(400, """{"detail":{"code":1},"message":"fallback msg"}"""))
            var err2: KaspaHttpException? = null
            try {
                api.getBalance(TEST_ADDR)
            } catch (e: KaspaHttpException) {
                err2 = e
            }
            assertEquals("fallback msg", err2?.message)

            val huge = "x".repeat(50_000)
            server.enqueue(jsonResponse(400, """{"detail":"$huge"}"""))
            var err3: KaspaHttpException? = null
            try {
                api.getBalance(TEST_ADDR)
            } catch (e: KaspaHttpException) {
                err3 = e
            }
            assertNotNull(err3)
            assertEquals(300, err3!!.message.length)
            assertEquals(1024, err3.rawBody.length)
        } finally {
            server.close()
        }
    }

    @Test
    fun redirectsAreNotFollowedAndOversizedResponsesAreRejected() = runTest {
        val primary = MockWebServer()
        val redirectTarget = MockWebServer()
        primary.start()
        redirectTarget.start()
        try {
            redirectTarget.enqueue(jsonResponse(200, """{"address":"$TEST_ADDR","balance":999}"""))
            primary.enqueue(
                MockResponse.Builder()
                    .code(307)
                    .addHeader("Connection", "close")
                    .addHeader("Location", redirectTarget.url("/addresses/$TEST_ADDR/balance").toString())
                    .body("")
                    .build()
            )
            val api = testClient(
                baseUrl = primary.url("").toString(),
                fallbackBaseUrl = null,
                maxResponseBytes = 256
            )
            var got307 = false
            try {
                api.getBalance(TEST_ADDR)
            } catch (e: KaspaHttpException) {
                got307 = e.code == 307
            }
            assertTrue("Expected 307 without following redirect", got307)
            assertEquals(0, redirectTarget.requestCount)

            primary.enqueue(jsonResponse(200, "{" + " ".repeat(300) + "}"))
            var gotIo = false
            try {
                api.getBalance(TEST_ADDR)
            } catch (_: IOException) {
                gotIo = true
            }
            assertTrue("Expected IOException for oversized response", gotIo)
        } finally {
            primary.close()
            redirectTarget.close()
        }
    }

    @Test
    fun malformedInputFixedSeedSuiteAcrossAllEndpoints() = runTest {
        val guardedGson = GsonBuilder().registerTypeAdapterFactory(UtxoMath.RestUtxoGuard).create()
        val utxoListType = object : TypeToken<List<UtxoEntry>>() {}.type
        for (badUtxoJson in listOf(
            "null",
            """[{"outpoint":{"transactionId":"$TEST_TX_ID","index":0},"utxoEntry":{"amount":1000,"scriptPublicKey":{"scriptPublicKey":"$TEST_SPK"},"blockDaaScore":1,"isCoinbase":false}}]""",
            """[{"address":null,"outpoint":{"transactionId":"$TEST_TX_ID","index":0},"utxoEntry":{"amount":1000,"scriptPublicKey":{"scriptPublicKey":"$TEST_SPK"},"blockDaaScore":1,"isCoinbase":false}}]""",
            """[{"address":"","outpoint":{"transactionId":"$TEST_TX_ID","index":0},"utxoEntry":{"amount":1000,"scriptPublicKey":{"scriptPublicKey":"$TEST_SPK"},"blockDaaScore":1,"isCoinbase":false}}]"""
        )) {
            var threwParse = false
            try {
                guardedGson.fromJson<List<UtxoEntry>>(badUtxoJson, utxoListType)
            } catch (_: JsonParseException) {
                threwParse = true
            }
            assertTrue("RestUtxoGuard must reject $badUtxoJson", threwParse)
        }

        val server = MockWebServer()
        server.start()
        try {
            val sharedClient = newClient()
            val api = testClient(
                baseUrl = server.url("").toString(),
                clientProvider = { sharedClient }
            )
            val emptyTx = RawTransaction(inputs = emptyList(), outputs = emptyList())

            val universalBadBodies = listOf(
                "",
                "   ",
                "null",
                "{}",
                """{"name":"Kyrn Relay","status":"ok"}""",
                "<html><body>blocked</body></html>",
                "{truncated",
                "[null]",
                "[{}]",
                "12345",
                "\"string\""
            )
            val endpointCalls: List<Pair<String, suspend () -> Any?>> = listOf(
                "getBalance" to { api.getBalance(TEST_ADDR) },
                "getUtxos" to { api.getUtxos(TEST_ADDR) },
                "getFeeEstimate" to { api.getFeeEstimate() },
                "getVirtualDaaScore" to { api.getVirtualDaaScore() },
                "getTransaction" to { api.getTransaction(TEST_TX_ID) },
                "getTransactionOutputs" to { api.getTransactionOutputs(TEST_TX_ID) },
                "getTransactionAcceptance" to { api.getTransactionAcceptance(TEST_TX_ID) },
                "getTransactions" to { api.getTransactions(TEST_ADDR) },
                "getTransactionsCount" to { api.getTransactionsCount(TEST_ADDR) },
                "postTransaction" to { api.postTransaction(emptyTx) }
            )
            for ((name, call) in endpointCalls) {
                for (bad in universalBadBodies) {
                    server.enqueue(jsonResponse(200, bad))
                    var threwIo = false
                    try {
                        call()
                    } catch (_: IOException) {
                        threwIo = true
                    } catch (other: Throwable) {
                        throw AssertionError("$name threw non-IOException on '$bad': $other", other)
                    }
                    assertTrue("$name must reject '$bad' with IOException", threwIo)
                }
            }

            val specificBad: List<Pair<String, Pair<String, suspend () -> Any?>>> = listOf(
                "getBalance missing balance" to ("""{"address":"$TEST_ADDR"}""" to { api.getBalance(TEST_ADDR) }),
                "getBalance negative balance" to ("""{"address":"$TEST_ADDR","balance":-1}""" to { api.getBalance(TEST_ADDR) }),
                "getBalance string balance" to ("""{"address":"$TEST_ADDR","balance":"100"}""" to { api.getBalance(TEST_ADDR) }),
                "getFeeEstimate null buckets" to ("""{"priorityBucket":{"feerate":1.0,"estimatedSeconds":1.0}}""" to { api.getFeeEstimate() }),
                "getFeeEstimate null bucket item" to ("""{"priorityBucket":{"feerate":1.0,"estimatedSeconds":1.0},"normalBuckets":[null],"lowBuckets":[]}""" to { api.getFeeEstimate() }),
                "getVirtualDaaScore negative" to ("""{"virtualDaaScore":"-5"}""" to { api.getVirtualDaaScore() }),
                "getVirtualDaaScore non-numeric" to ("""{"virtualDaaScore":"abc"}""" to { api.getVirtualDaaScore() }),
                "getTransaction null outputs" to ("""{"transaction_id":"$TEST_TX_ID","inputs":[]}""" to { api.getTransaction(TEST_TX_ID) }),
                "getTransaction null output element" to ("""{"transaction_id":"$TEST_TX_ID","outputs":[null]}""" to { api.getTransaction(TEST_TX_ID) }),
                "getTransactions null output spk" to ("""[{"transaction_id":"$TEST_TX_ID","outputs":[{"amount":100}]}]""" to { api.getTransactions(TEST_ADDR) }),
                "getTransactionsCount negative" to ("""{"total":-1}""" to { api.getTransactionsCount(TEST_ADDR) }),
                "getTransactionsCount missing total" to ("""{"count":5}""" to { api.getTransactionsCount(TEST_ADDR) }),
                "postTransaction null txId" to ("""{"transactionId":null}""" to { api.postTransaction(emptyTx) }),
                "postTransaction non-hex txId" to ("""{"transactionId":"not-a-valid-txid"}""" to { api.postTransaction(emptyTx) })
            )
            for ((label, pair) in specificBad) {
                val (badBody, call) = pair
                server.enqueue(jsonResponse(200, badBody))
                var threwIo = false
                try {
                    call()
                } catch (_: IOException) {
                    threwIo = true
                } catch (other: Throwable) {
                    throw AssertionError("$label threw non-IOException: $other", other)
                }
                assertTrue("$label must reject with IOException", threwIo)
            }

            val rng = Random(0x5A5A_1101L)
            val validSeeds = listOf(
                """{"address":"$TEST_ADDR","balance":123456}""",
                """[{"address":"$TEST_ADDR","outpoint":{"transactionId":"$TEST_TX_ID","index":0},"utxoEntry":{"amount":1000,"scriptPublicKey":{"scriptPublicKey":"$TEST_SPK"},"blockDaaScore":1,"isCoinbase":false}}]""",
                """{"priorityBucket":{"feerate":1.0,"estimatedSeconds":0.5},"normalBuckets":[{"feerate":1.0,"estimatedSeconds":1.0}],"lowBuckets":[]}""",
                """{"virtualDaaScore":"987654321"}""",
                """{"transaction_id":"$TEST_TX_ID","inputs":[],"outputs":[{"amount":1000,"script_public_key":"$TEST_SPK"}],"is_accepted":true}""",
                """{"transaction_id":"$TEST_TX_ID","outputs":[{"amount":1000,"script_public_key":"$TEST_SPK"}]}""",
                """{"transaction_id":"$TEST_TX_ID","is_accepted":true}""",
                """[{"transaction_id":"$TEST_TX_ID","inputs":[],"outputs":[{"amount":1000,"script_public_key":"$TEST_SPK"}]}]""",
                """{"total":7}""",
                """{"transactionId":"$TEST_TX_ID"}"""
            )
            val alphabet = "{}[]\":,0123456789abcdefnulltruefalse- \t\n\u0000"
            repeat(120) { iter ->
                val epIdx = iter % endpointCalls.size
                val (name, call) = endpointCalls[epIdx]
                val seed = validSeeds[epIdx]
                val mutated = when (rng.nextInt(4)) {
                    0 -> seed.substring(0, rng.nextInt(maxOf(1, seed.length - 1)))
                    1 -> {
                        val sb = StringBuilder(seed)
                        repeat(1 + rng.nextInt(4)) {
                            val pos = rng.nextInt(sb.length)
                            sb.setCharAt(pos, alphabet[rng.nextInt(alphabet.length)])
                        }
                        sb.toString()
                    }
                    2 -> {
                        val len = rng.nextInt(64)
                        CharArray(len) { alphabet[rng.nextInt(alphabet.length)] }.concatToString()
                    }
                    else -> seed.replace("\"$TEST_TX_ID\"", "null").replace("1000", "\"bad\"").replace("123456", "-9")
                }
                server.enqueue(jsonResponse(200, mutated))
                try {
                    call()
                } catch (_: IOException) {
                } catch (other: Throwable) {
                    throw AssertionError("Seed iter $iter ($name) threw non-IOException on '$mutated': $other", other)
                }
            }
        } finally {
            server.close()
        }
    }
}
