package app.kyrn.base

import app.kyrn.net.HttpClientProvider
import app.kyrn.wallet.AssetAmount
import app.kyrn.wallet.AssetId
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import mockwebserver3.Dispatcher
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import mockwebserver3.RecordedRequest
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
import java.math.BigInteger
import java.time.Instant
import java.util.concurrent.CopyOnWriteArrayList

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class BaseHistoryClientTest {
    private companion object {
        const val OWN_ADDR = "0x1dD9058722aBEE7Eb7c24B7270c5F88D342E2e90"
        const val PEER_ADDR = "0xd8dA6BF26964aF9D7eEd9e03E53415D37aA96045"
        const val FAKE_USDC_CONTRACT = "0x000000000000000000000000000000000000dEaD"
        const val WETH_CONTRACT = "0x4200000000000000000000000000000000000006"

        const val TX_HASH_1 = "0x51338ae1ed45b4e1b0e73d86ec914084e81764fe3aa3b9ad98bc51db8f0c2df6"
        const val TX_HASH_2 = "0xbd05935ed7c10484336de624692467a31abb076d6a74226a0de1354d6770ee1c"
        const val TX_HASH_3 = "0x25810d5b62d070452b8b845dcc4f85e3f96fe9ae22c51813b0633aa62066ce83"
        const val TX_HASH_4 = "0x796e94e9c1d05e926dfb87fd88e13090f8d6fffed73f5b9808e188bd59f01332"
        const val TX_HASH_5 = "0x27dcec55b54012b64e3b472bd1d3e48c70c358cb9632e7ec68b3df56627baa26"
    }

    private fun jsonResponse(code: Int, body: String): MockResponse =
        MockResponse.Builder()
            .code(code)
            .addHeader("Connection", "close")
            .body(body)
            .build()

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
    }

    private fun newClient(): OkHttpClient = OkHttpClient().also { trackedClients += it }

    private fun recordingClient(urls: MutableList<String>): OkHttpClient =
        OkHttpClient.Builder()
            .addInterceptor { chain ->
                urls += chain.request().url.toString()
                chain.proceed(chain.request())
            }
            .build()
            .also { trackedClients += it }

    private fun testClient(
        baseUrl: String,
        okHttpClient: OkHttpClient,
        requestTimeoutMs: Long = 5_000L,
        maxResponseBytes: Int = BaseHistoryClient.MAX_RESPONSE_BYTES
    ): BaseHistoryClient = BaseHistoryClient(
        baseUrl = baseUrl,
        clientProvider = { okHttpClient },
        ioDispatcher = Dispatchers.IO,
        requestTimeoutMs = requestTimeoutMs,
        maxResponseBytes = maxResponseBytes
    )

    @Test
    fun publicConstructorRequiresHttpsBaseUrl() {
        val sharedClient = newClient()
        assertEquals("https://base-history.kyrn.app", BaseHistoryClient.DEFAULT_BASE_URL)
        assertEquals(20_000L, BaseHistoryClient.DEFAULT_REQUEST_TIMEOUT_MS)
        val defaultClient = BaseHistoryClient(clientProvider = { sharedClient })
        assertNotNull(defaultClient)

        for (bad in listOf(
            "http://base.blockscout.com",
            "http://127.0.0.1:8080",
            "https://user:pass@base.blockscout.com",
            "not-a-url",
            ""
        )) {
            var threw = false
            try {
                BaseHistoryClient(baseUrl = bad, clientProvider = { sharedClient })
            } catch (_: IllegalArgumentException) {
                threw = true
            }
            assertTrue("Expected IllegalArgumentException for '$bad'", threw)
        }
    }

    @Test
    fun fetchUsdcTransfersParsesCanonicalUsdcAndFiltersOutOtherTokens() = runTest {
        val server = MockWebServer()
        server.start()
        try {
            val urls = CopyOnWriteArrayList<String>()
            val payload = """{
                "items": [
                    {
                        "transaction_hash": "$TX_HASH_1",
                        "block_number": 20000100,
                        "log_index": 7,
                        "timestamp": "2026-05-01T12:00:00.000000Z",
                        "from": {"hash": "${PEER_ADDR.lowercase()}"},
                        "to": {"hash": "${OWN_ADDR.lowercase()}"},
                        "token": {
                            "address_hash": "${BaseConstants.USDC_CONTRACT}",
                            "decimals": "6",
                            "symbol": "USDC",
                            "type": "ERC-20"
                        },
                        "total": {"decimals": "6", "value": "1500000"}
                    },
                    {
                        "tx_hash": "$TX_HASH_2",
                        "block_number": 20000090,
                        "log_index": 2,
                        "timestamp": "2026-05-01T11:30:00Z",
                        "from": {"hash": "${OWN_ADDR}"},
                        "to": {"hash": "${PEER_ADDR}"},
                        "token": {
                            "address": "${BaseConstants.USDC_CONTRACT.lowercase()}",
                            "decimals": "6",
                            "symbol": "USDC",
                            "type": "ERC-20"
                        },
                        "total": {"decimals": "6", "value": "250000"}
                    },
                    {
                        "transaction_hash": "$TX_HASH_3",
                        "block_number": 20000080,
                        "timestamp": "2026-05-01T11:00:00Z",
                        "from": {"hash": "${OWN_ADDR}"},
                        "to": {"hash": "${OWN_ADDR}"},
                        "token": {
                            "address_hash": "${BaseConstants.USDC_CONTRACT}",
                            "decimals": "6",
                            "type": "ERC-20"
                        },
                        "total": {"decimals": "6", "value": "500000"}
                    },
                    {
                        "transaction_hash": "$TX_HASH_4",
                        "block_number": 20000070,
                        "from": {"hash": "${PEER_ADDR}"},
                        "to": {"hash": "${OWN_ADDR}"},
                        "token": {
                            "address_hash": "$FAKE_USDC_CONTRACT",
                            "decimals": "6",
                            "symbol": "USDC",
                            "type": "ERC-20"
                        },
                        "total": {"decimals": "6", "value": "999999999"}
                    },
                    {
                        "transaction_hash": "$TX_HASH_5",
                        "block_number": 20000060,
                        "from": {"hash": "${PEER_ADDR}"},
                        "to": {"hash": "${OWN_ADDR}"},
                        "token": {
                            "address_hash": "$WETH_CONTRACT",
                            "decimals": "18",
                            "symbol": "WETH",
                            "type": "ERC-20"
                        },
                        "total": {"decimals": "18", "value": "1000000000000000"}
                    },
                    {
                        "transaction_hash": "$TX_HASH_5",
                        "block_number": 20000050,
                        "from": {"hash": "${PEER_ADDR}"},
                        "to": {"hash": "${OWN_ADDR}"},
                        "token": {
                            "address_hash": "${BaseConstants.USDC_CONTRACT}",
                            "decimals": "6",
                            "type": "ERC-20"
                        },
                        "total": {"decimals": "6", "value": "0"}
                    }
                ],
                "next_page_params": null
            }"""
            server.enqueue(jsonResponse(200, payload))

            val client = testClient(server.url("").toString(), recordingClient(urls))
            val result = client.fetchUsdcTransfers(OWN_ADDR.lowercase())

            assertFalse(result.hadError)
            assertNull(result.errorDetail)
            assertEquals(1, urls.size)
            assertTrue(
                urls[0].endsWith("/api/v2/addresses/$OWN_ADDR/token-transfers?type=ERC-20")
            )

            assertEquals(3, result.items.size)
            val first = result.items[0]
            assertEquals(TX_HASH_1, first.txHash)
            assertEquals(AssetId.USDC_BASE, first.asset)
            assertEquals(AssetAmount(AssetId.USDC_BASE, BigInteger.valueOf(1_500_000L)), first.amount)
            assertEquals(PEER_ADDR, first.from)
            assertEquals(OWN_ADDR, first.to)
            assertEquals(BaseHistoryDirection.INCOMING, first.direction)
            assertEquals(BigInteger.valueOf(20_000_100L), first.blockNumber)
            assertEquals(Instant.parse("2026-05-01T12:00:00.000000Z").toEpochMilli(), first.timestampMs)
            assertEquals(7, first.logIndex)

            val second = result.items[1]
            assertEquals(TX_HASH_2, second.txHash)
            assertEquals(AssetAmount(AssetId.USDC_BASE, BigInteger.valueOf(250_000L)), second.amount)
            assertEquals(BaseHistoryDirection.OUTGOING, second.direction)

            val third = result.items[2]
            assertEquals(TX_HASH_3, third.txHash)
            assertEquals(BaseHistoryDirection.SELF, third.direction)
        } finally {
            server.close()
        }
    }

    @Test
    fun fetchEthTransfersParsesPlainEthAndExcludesContractsRevertsAndZeroValue() = runTest {
        val server = MockWebServer()
        server.start()
        try {
            val urls = CopyOnWriteArrayList<String>()
            val payload = """{
                "items": [
                    {
                        "hash": "$TX_HASH_4",
                        "block_number": 20000200,
                        "timestamp": "2026-05-01T12:05:00.000000Z",
                        "from": {"hash": "${PEER_ADDR.lowercase()}"},
                        "to": {"hash": "${OWN_ADDR.lowercase()}"},
                        "value": "330000000000000",
                        "status": "ok",
                        "raw_input": "0x",
                        "method": null,
                        "fee": {"type": "actual", "value": "4200000000000"}
                    },
                    {
                        "hash": "$TX_HASH_5",
                        "block_number": 20000190,
                        "timestamp": "2026-05-01T12:01:00Z",
                        "from": {"hash": "$OWN_ADDR"},
                        "to": {"hash": "$PEER_ADDR"},
                        "value": "1000000000000000",
                        "status": "ok",
                        "raw_input": "0x",
                        "method": null
                    },
                    {
                        "hash": "$TX_HASH_1",
                        "block_number": 20000180,
                        "from": {"hash": "$OWN_ADDR"},
                        "to": {"hash": "${BaseConstants.USDC_CONTRACT}"},
                        "value": "0",
                        "status": "ok",
                        "raw_input": "0xa9059cbb000000000000000000000000d8da6bf26964af9d7eed9e03e53415d37aa9604500000000000000000000000000000000000000000000000000000000000f4240",
                        "method": "transfer"
                    },
                    {
                        "hash": "$TX_HASH_2",
                        "block_number": 20000170,
                        "from": {"hash": "$OWN_ADDR"},
                        "to": {"hash": "$WETH_CONTRACT"},
                        "value": "500000000000000",
                        "status": "ok",
                        "raw_input": "0xd0e30db0",
                        "method": "deposit"
                    },
                    {
                        "hash": "$TX_HASH_3",
                        "block_number": 20000160,
                        "from": {"hash": "$OWN_ADDR"},
                        "to": {"hash": "$PEER_ADDR"},
                        "value": "500000000000000",
                        "status": "error",
                        "raw_input": "0x",
                        "method": null
                    },
                    {
                        "hash": "$TX_HASH_3",
                        "block_number": 20000150,
                        "from": {"hash": "$OWN_ADDR"},
                        "to": null,
                        "value": "500000000000000",
                        "status": "ok",
                        "raw_input": "0x"
                    }
                ],
                "next_page_params": null
            }"""
            server.enqueue(jsonResponse(200, payload))

            val client = testClient(server.url("").toString(), recordingClient(urls))
            val result = client.fetchEthTransfers(OWN_ADDR)

            assertFalse(result.hadError)
            assertEquals(1, urls.size)
            assertTrue(urls[0].endsWith("/api/v2/addresses/$OWN_ADDR/transactions"))

            assertEquals(2, result.items.size)
            val first = result.items[0]
            assertEquals(TX_HASH_4, first.txHash)
            assertEquals(AssetId.ETH_BASE, first.asset)
            assertEquals(
                AssetAmount(AssetId.ETH_BASE, BigInteger.valueOf(330_000_000_000_000L)),
                first.amount
            )
            assertEquals(BaseHistoryDirection.INCOMING, first.direction)
            assertEquals(BigInteger.valueOf(4_200_000_000_000L), first.feeWei)

            val second = result.items[1]
            assertEquals(TX_HASH_5, second.txHash)
            assertEquals(BaseHistoryDirection.OUTGOING, second.direction)
            assertNull(second.feeWei)
        } finally {
            server.close()
        }
    }

    @Test
    fun fetchAllTransfersMergesSortsNewestFirstAndEnforcesItemCaps() = runTest {
        val server = MockWebServer()
        server.start()
        try {
            val usdcBody = """{
                "items": [
                    {
                        "transaction_hash": "$TX_HASH_1",
                        "block_number": 100,
                        "log_index": 1,
                        "timestamp": "2026-05-01T12:00:00Z",
                        "from": {"hash": "$PEER_ADDR"},
                        "to": {"hash": "$OWN_ADDR"},
                        "token": {"address_hash": "${BaseConstants.USDC_CONTRACT}", "decimals": "6", "type": "ERC-20"},
                        "total": {"decimals": "6", "value": "1000000"}
                    },
                    {
                        "transaction_hash": "$TX_HASH_2",
                        "block_number": 90,
                        "log_index": 1,
                        "timestamp": "2026-05-01T10:00:00Z",
                        "from": {"hash": "$OWN_ADDR"},
                        "to": {"hash": "$PEER_ADDR"},
                        "token": {"address_hash": "${BaseConstants.USDC_CONTRACT}", "decimals": "6", "type": "ERC-20"},
                        "total": {"decimals": "6", "value": "2000000"}
                    }
                ]
            }"""
            val ethBody = """{
                "items": [
                    {
                        "hash": "$TX_HASH_4",
                        "block_number": 110,
                        "timestamp": "2026-05-01T13:00:00Z",
                        "from": {"hash": "$PEER_ADDR"},
                        "to": {"hash": "$OWN_ADDR"},
                        "value": "330000000000000",
                        "status": "ok",
                        "raw_input": "0x"
                    },
                    {
                        "hash": "$TX_HASH_5",
                        "block_number": 95,
                        "timestamp": "2026-05-01T11:00:00Z",
                        "from": {"hash": "$OWN_ADDR"},
                        "to": {"hash": "$PEER_ADDR"},
                        "value": "440000000000000",
                        "status": "ok",
                        "raw_input": "0x"
                    }
                ]
            }"""
            server.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    val path = request.target
                    return when {
                        path.contains("/token-transfers") -> jsonResponse(200, usdcBody)
                        path.contains("/transactions") -> jsonResponse(200, ethBody)
                        else -> jsonResponse(404, """{"message":"Not found"}""")
                    }
                }
            }

            val client = testClient(server.url("").toString(), newClient())
            val merged = client.fetchAllTransfers(OWN_ADDR, maxItems = 3)
            assertFalse(merged.hadError)
            assertEquals(3, merged.items.size)
            assertEquals(listOf(TX_HASH_4, TX_HASH_1, TX_HASH_5), merged.items.map { it.txHash })

            val manyItems = (1..130).joinToString(",") { i ->
                val hash = "0x" + i.toString(16).padStart(64, '0')
                """{
                    "hash": "$hash",
                    "block_number": ${1000 + i},
                    "from": {"hash": "$PEER_ADDR"},
                    "to": {"hash": "$OWN_ADDR"},
                    "value": "${1000 + i}",
                    "status": "ok",
                    "raw_input": "0x"
                }"""
            }
            val capped = BaseHistoryClient.parseEthTransfers("""{"items":[$manyItems]}""", OWN_ADDR, maxItems = 500)
            assertFalse(capped.hadError)
            assertEquals(BaseHistoryClient.MAX_ITEMS_CAP, capped.items.size)
        } finally {
            server.close()
        }
    }

    @Test
    fun strictParserSkipsMalformedEntriesAndFlagsError() {
        val badUsdcPayload = """{
            "items": [
                {
                    "transaction_hash": "$TX_HASH_1",
                    "from": {"hash": "$PEER_ADDR"},
                    "to": {"hash": "$OWN_ADDR"},
                    "token": {"address_hash": "${BaseConstants.USDC_CONTRACT}", "decimals": "18", "type": "ERC-20"},
                    "total": {"decimals": "18", "value": "1000000"}
                },
                {
                    "transaction_hash": "$TX_HASH_1",
                    "from": {"hash": "$PEER_ADDR"},
                    "to": {"hash": "$OWN_ADDR"},
                    "token": {"address_hash": "${BaseConstants.USDC_CONTRACT}", "decimals": "6", "type": "ERC-20"},
                    "total": {"decimals": "6", "value": "-100"}
                },
                {
                    "transaction_hash": "$TX_HASH_1",
                    "from": {"hash": "$PEER_ADDR"},
                    "to": {"hash": "$OWN_ADDR"},
                    "token": {"address_hash": "${BaseConstants.USDC_CONTRACT}", "decimals": "6", "type": "ERC-20"},
                    "total": {"decimals": "6", "value": "1.50"}
                },
                {
                    "transaction_hash": "0x1234",
                    "from": {"hash": "$PEER_ADDR"},
                    "to": {"hash": "$OWN_ADDR"},
                    "token": {"address_hash": "${BaseConstants.USDC_CONTRACT}", "decimals": "6", "type": "ERC-20"},
                    "total": {"decimals": "6", "value": "1000000"}
                },
                {
                    "transaction_hash": "$TX_HASH_1",
                    "from": {"hash": "$PEER_ADDR"},
                    "to": {"hash": "$FAKE_USDC_CONTRACT"},
                    "token": {"address_hash": "${BaseConstants.USDC_CONTRACT}", "decimals": "6", "type": "ERC-20"},
                    "total": {"decimals": "6", "value": "1000000"}
                }
            ]
        }"""
        val usdcRes = BaseHistoryClient.parseUsdcTransfers(badUsdcPayload, OWN_ADDR)
        assertTrue(usdcRes.items.isEmpty())
        assertTrue(usdcRes.hadError)

        val badEthPayload = """{
            "items": [
                {
                    "hash": "$TX_HASH_4",
                    "from": {"hash": "$PEER_ADDR"},
                    "to": {"hash": "$OWN_ADDR"},
                    "value": "1000",
                    "status": "ok",
                    "raw_input": "0x1"
                },
                {
                    "hash": "$TX_HASH_4",
                    "from": {"hash": "$PEER_ADDR"},
                    "to": {"hash": "$OWN_ADDR"},
                    "value": "0x1000",
                    "status": "ok",
                    "raw_input": "0x"
                },
                {
                    "hash": "not-a-hash",
                    "from": {"hash": "$PEER_ADDR"},
                    "to": {"hash": "$OWN_ADDR"},
                    "value": "1000",
                    "status": "ok",
                    "raw_input": "0x"
                },
                {
                    "hash": "$TX_HASH_4",
                    "from": {"hash": "$PEER_ADDR"},
                    "to": {"hash": "$OWN_ADDR"},
                    "value": "1000",
                    "status": "ok",
                    "raw_input": "0x",
                    "fee": {"value": "-5"}
                }
            ]
        }"""
        val ethRes = BaseHistoryClient.parseEthTransfers(badEthPayload, OWN_ADDR)
        assertTrue(ethRes.items.isEmpty())
        assertTrue(ethRes.hadError)

        val unconfirmedAndBadTsEth = """{
            "items": [
                {
                    "hash": "$TX_HASH_4",
                    "from": {"hash": "$PEER_ADDR"},
                    "to": {"hash": "$OWN_ADDR"},
                    "value": "1000",
                    "raw_input": "0x",
                    "block_number": "12345"
                },
                {
                    "hash": "$TX_HASH_4",
                    "from": {"hash": "$PEER_ADDR"},
                    "to": {"hash": "$OWN_ADDR"},
                    "value": "1000",
                    "status": "ok",
                    "raw_input": "0x",
                    "block_number": null
                },
                {
                    "hash": "$TX_HASH_4",
                    "from": {"hash": "$PEER_ADDR"},
                    "to": {"hash": "$OWN_ADDR"},
                    "value": "1000",
                    "status": "ok",
                    "block_number": "12345"
                },
                {
                    "hash": "$TX_HASH_4",
                    "from": {"hash": "$PEER_ADDR"},
                    "to": {"hash": "$OWN_ADDR"},
                    "value": "1000",
                    "status": "ok",
                    "raw_input": "0x",
                    "block_number": "12345",
                    "timestamp": "1960-01-01T00:00:00Z"
                },
                {
                    "hash": "$TX_HASH_4",
                    "from": {"hash": "$PEER_ADDR"},
                    "to": {"hash": "$OWN_ADDR"},
                    "value": "1000",
                    "status": "ok",
                    "raw_input": "0x",
                    "block_number": "12345",
                    "timestamp": "2099-01-01T00:00:00Z"
                }
            ]
        }"""
        val ethStrictRes = BaseHistoryClient.parseEthTransfers(unconfirmedAndBadTsEth, OWN_ADDR)
        assertTrue(ethStrictRes.items.isEmpty())
        assertTrue(ethStrictRes.hadError)

        val badUsdcStrict = """{
            "items": [
                {
                    "transaction_hash": "$TX_HASH_1",
                    "from": {"hash": "$PEER_ADDR"},
                    "to": {"hash": "$OWN_ADDR"},
                    "token": {"address_hash": "${BaseConstants.USDC_CONTRACT}", "decimals": "6", "type": "ERC-20"},
                    "total": {"decimals": "6", "value": "1000000"},
                    "block_number": null
                },
                {
                    "transaction_hash": "$TX_HASH_1",
                    "from": {"hash": "$PEER_ADDR"},
                    "to": {"hash": "$OWN_ADDR"},
                    "token": {"address_hash": "${BaseConstants.USDC_CONTRACT}", "decimals": "6", "type": "ERC-20"},
                    "total": {"decimals": "6", "value": "1000000"},
                    "block_number": "12345",
                    "timestamp": "2099-01-01T00:00:00Z"
                }
            ]
        }"""
        val usdcStrictRes = BaseHistoryClient.parseUsdcTransfers(badUsdcStrict, OWN_ADDR)
        assertTrue(usdcStrictRes.items.isEmpty())
        assertTrue(usdcStrictRes.hadError)
    }

    @Test
    fun parsersRejectSeededMalformedInputsCleanly() {
        val rng = java.util.Random(0x5C_BA5E_1234L)
        val validUsdc = """{"items":[{"transaction_hash":"$TX_HASH_1","from":{"hash":"$PEER_ADDR"},"to":{"hash":"$OWN_ADDR"},"token":{"address_hash":"${BaseConstants.USDC_CONTRACT}","decimals":"6","type":"ERC-20"},"total":{"decimals":"6","value":"1000000"},"block_number":"12345","timestamp":"2026-01-15T12:00:00Z","log_index":"0"}]}"""
        val validEth = """{"items":[{"hash":"$TX_HASH_4","from":{"hash":"$PEER_ADDR"},"to":{"hash":"$OWN_ADDR"},"value":"1000000000000000","status":"ok","raw_input":"0x","block_number":"12345","timestamp":"2026-01-15T12:00:00Z","fee":{"value":"21000"}}]}"""
        val alphabet = "abcdefghijklmnopqrstuvwxyz0123456789{}[]\":,.-+\\/\n\t "

        for (edge in listOf("", " ", "null", "[]", "{}", "{\"items\":null}", "{\"items\":[1,true,\"x\",null,{}]}", "{".repeat(300))) {
            val u = BaseHistoryClient.parseUsdcTransfers(edge, OWN_ADDR)
            assertTrue(u.items.isEmpty())
            val e = BaseHistoryClient.parseEthTransfers(edge, OWN_ADDR)
            assertTrue(e.items.isEmpty())
        }

        repeat(300) { i ->
            val src = if (i % 2 == 0) validUsdc else validEth
            val mutated = when (i % 4) {
                0 -> src.substring(0, rng.nextInt(src.length.coerceAtLeast(1)))
                1 -> {
                    val sb = StringBuilder(src)
                    repeat(1 + rng.nextInt(6)) {
                        val pos = rng.nextInt(sb.length)
                        sb.setCharAt(pos, alphabet[rng.nextInt(alphabet.length)])
                    }
                    sb.toString()
                }
                2 -> buildString(rng.nextInt(256)) {
                    repeat(rng.nextInt(256)) { append(alphabet[rng.nextInt(alphabet.length)]) }
                }
                else -> """{"items":[{"hash":${rng.nextInt()},"value":${rng.nextLong()},"status":${rng.nextBoolean()},"block_number":${rng.nextInt()}}]}"""
            }
            val u = BaseHistoryClient.parseUsdcTransfers(mutated, OWN_ADDR)
            assertTrue(u.items.size <= BaseHistoryClient.MAX_ITEMS_CAP)
            val e = BaseHistoryClient.parseEthTransfers(mutated, OWN_ADDR)
            assertTrue(e.items.size <= BaseHistoryClient.MAX_ITEMS_CAP)
        }
    }

    @Test
    fun failOpenReturnsEmptyListAndErrorFlagOnHttpGarbageOversizedUnreachableAndBrokenClient() = runTest {
        val server = MockWebServer()
        server.start()
        val unreachableUrl = server.url("").toString()
        try {
            val urls = CopyOnWriteArrayList<String>()
            val client = testClient(
                baseUrl = server.url("").toString(),
                okHttpClient = recordingClient(urls),
                maxResponseBytes = 256
            )

            val badAddr = client.fetchUsdcTransfers("not-an-address")
            assertTrue(badAddr.items.isEmpty())
            assertTrue(badAddr.hadError)
            assertEquals(0, urls.size)

            server.enqueue(jsonResponse(500, "server error"))
            val res500 = client.fetchUsdcTransfers(OWN_ADDR)
            assertTrue(res500.items.isEmpty())
            assertTrue(res500.hadError)

            server.enqueue(jsonResponse(429, "rate limited"))
            val res429 = client.fetchEthTransfers(OWN_ADDR)
            assertTrue(res429.items.isEmpty())
            assertTrue(res429.hadError)

            server.enqueue(jsonResponse(404, """{"message":"Not found"}"""))
            val res404 = client.fetchEthTransfers(OWN_ADDR)
            assertTrue(res404.items.isEmpty())
            assertTrue(res404.hadError)

            server.enqueue(jsonResponse(200, "<html>502 Bad Gateway</html>"))
            val resHtml = client.fetchUsdcTransfers(OWN_ADDR)
            assertTrue(resHtml.items.isEmpty())
            assertTrue(resHtml.hadError)

            server.enqueue(jsonResponse(200, "{}"))
            val resNoItems = client.fetchEthTransfers(OWN_ADDR)
            assertTrue(resNoItems.items.isEmpty())
            assertTrue(resNoItems.hadError)

            server.enqueue(jsonResponse(200, """{"items":[""" + " ".repeat(300) + "]}"))
            val resOversized = client.fetchUsdcTransfers(OWN_ADDR)
            assertTrue(resOversized.items.isEmpty())
            assertTrue(resOversized.hadError)

            val smallUsdc = """{"items":[{"transaction_hash":"$TX_HASH_1","from":{"hash":"$PEER_ADDR"},"to":{"hash":"$OWN_ADDR"},"token":{"address_hash":"${BaseConstants.USDC_CONTRACT}"},"total":{"value":"100"},"block_number":"100"}]}"""
            val partialServer = MockWebServer()
            partialServer.dispatcher = object : Dispatcher() {
                override fun dispatch(request: RecordedRequest): MockResponse {
                    return if (request.target.contains("/token-transfers")) {
                        jsonResponse(200, smallUsdc)
                    } else {
                        jsonResponse(503, "down")
                    }
                }
            }
            partialServer.start()
            try {
                val smallClient = testClient(partialServer.url("").toString(), newClient(), maxResponseBytes = 4096)
                val partial = smallClient.fetchAllTransfers(OWN_ADDR)
                assertEquals(1, partial.items.size)
                assertEquals(TX_HASH_1, partial.items[0].txHash)
                assertTrue(partial.hadError)
            } finally {
                partialServer.close()
            }
        } finally {
            server.close()
        }

        val deadClient = testClient(unreachableUrl, newClient(), requestTimeoutMs = 500L)
        val deadRes = deadClient.fetchAllTransfers(OWN_ADDR)
        assertTrue(deadRes.items.isEmpty())
        assertTrue(deadRes.hadError)

        val brokenClient = BaseHistoryClient(
            baseUrl = unreachableUrl,
            clientProvider = { throw IllegalStateException("Tor proxy unavailable") },
            ioDispatcher = Dispatchers.IO,
            requestTimeoutMs = 500L,
            maxResponseBytes = BaseHistoryClient.MAX_RESPONSE_BYTES
        )
        val brokenRes = brokenClient.fetchUsdcTransfers(OWN_ADDR)
        assertTrue(brokenRes.items.isEmpty())
        assertTrue(brokenRes.hadError)
    }

    @Test
    fun http307RedirectIsNotFollowed() = runTest {
        val originServer = MockWebServer()
        val redirectTarget = MockWebServer()
        originServer.start()
        redirectTarget.start()
        try {
            val networkUrls = CopyOnWriteArrayList<String>()
            val okClient = OkHttpClient.Builder()
                .addNetworkInterceptor { chain ->
                    networkUrls += chain.request().url.toString()
                    chain.proceed(chain.request())
                }
                .build()
                .also { trackedClients += it }

            val targetUsdcUrl = redirectTarget.url("/api/v2/addresses/$OWN_ADDR/token-transfers?type=ERC-20").toString()
            val targetEthUrl = redirectTarget.url("/api/v2/addresses/$OWN_ADDR/transactions").toString()
            val usdcBody = """{"items":[{"transaction_hash":"$TX_HASH_1","from":{"hash":"$PEER_ADDR"},"to":{"hash":"$OWN_ADDR"},"token":{"address_hash":"${BaseConstants.USDC_CONTRACT}"},"total":{"value":"100"}}]}"""
            val ethBody = """{"items":[{"hash":"$TX_HASH_4","from":{"hash":"$PEER_ADDR"},"to":{"hash":"$OWN_ADDR"},"value":"1000","status":"ok","raw_input":"0x"}]}"""

            redirectTarget.enqueue(jsonResponse(200, usdcBody))
            redirectTarget.enqueue(jsonResponse(200, ethBody))
            originServer.enqueue(
                MockResponse.Builder()
                    .code(307)
                    .addHeader("Connection", "close")
                    .addHeader("Location", targetUsdcUrl)
                    .body("")
                    .build()
            )
            originServer.enqueue(
                MockResponse.Builder()
                    .code(307)
                    .addHeader("Connection", "close")
                    .addHeader("Location", targetEthUrl)
                    .body("")
                    .build()
            )

            val historyClient = testClient(originServer.url("").toString(), okClient)
            val usdcRes = historyClient.fetchUsdcTransfers(OWN_ADDR)
            assertTrue(usdcRes.items.isEmpty())
            assertTrue(usdcRes.hadError)
            assertEquals("HTTP 307", usdcRes.errorDetail)

            val ethRes = historyClient.fetchEthTransfers(OWN_ADDR)
            assertTrue(ethRes.items.isEmpty())
            assertTrue(ethRes.hadError)
            assertEquals("HTTP 307", ethRes.errorDetail)

            val originPrefix = originServer.url("/").toString()
            val targetPrefix = redirectTarget.url("/").toString()
            assertEquals(2, networkUrls.size)
            assertTrue(networkUrls.all { it.startsWith(originPrefix) })
            assertTrue(networkUrls.none { it.startsWith(targetPrefix) })
        } finally {
            originServer.close()
            redirectTarget.close()
        }
    }

    @Test
    fun parseEthTransfersSupportsOptionalLogIndexWithoutCollidingInMergeHistory() {
        val body = """
            {
              "items": [
                {
                  "hash": "$TX_HASH_1",
                  "from": {"hash": "$OWN_ADDR"},
                  "to": {"hash": "$PEER_ADDR"},
                  "value": "100000000000000000",
                  "status": "ok",
                  "raw_input": "0x",
                  "block_number": 12000000,
                  "timestamp": "2026-01-10T10:00:00Z"
                },
                {
                  "hash": "$TX_HASH_1",
                  "from": {"hash": "$PEER_ADDR"},
                  "to": {"hash": "$OWN_ADDR"},
                  "value": "25000000000000000",
                  "status": "ok",
                  "raw_input": "0x",
                  "block_number": 12000000,
                  "timestamp": "2026-01-10T10:00:00Z",
                  "log_index": 0
                },
                {
                  "hash": "$TX_HASH_1",
                  "from": {"hash": "$PEER_ADDR"},
                  "to": {"hash": "$OWN_ADDR"},
                  "value": "5000000000000000",
                  "status": "ok",
                  "raw_input": "0x",
                  "block_number": 12000000,
                  "timestamp": "2026-01-10T10:00:00Z",
                  "log_index": 1
                }
              ]
            }
        """.trimIndent()
        val parsed = BaseHistoryClient.parseEthTransfers(body, OWN_ADDR)
        assertFalse(parsed.hadError)
        assertEquals(3, parsed.items.size)
        assertNull(parsed.items[0].logIndex)
        assertEquals(0, parsed.items[1].logIndex)
        assertEquals(1, parsed.items[2].logIndex)

        val merged = BaseHistoryClient.mergeHistory(emptyList(), parsed.items)
        assertEquals(3, merged.size)

        val badBody = """
            {
              "items": [
                {
                  "hash": "$TX_HASH_2",
                  "from": {"hash": "$PEER_ADDR"},
                  "to": {"hash": "$OWN_ADDR"},
                  "value": "5000000000000000",
                  "status": "ok",
                  "raw_input": "0x",
                  "block_number": 12000001,
                  "timestamp": "2026-01-10T10:01:00Z",
                  "log_index": 9999999999
                }
              ]
            }
        """.trimIndent()
        val badParsed = BaseHistoryClient.parseEthTransfers(badBody, OWN_ADDR)
        assertTrue(badParsed.hadError)
        assertTrue(badParsed.items.isEmpty())
    }
}
