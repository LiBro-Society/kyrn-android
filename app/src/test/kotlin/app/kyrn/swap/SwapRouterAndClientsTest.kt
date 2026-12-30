package app.kyrn.swap

import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class SwapRouterAndClientsTest {
    private lateinit var server: MockWebServer
    private val validBase = "0x1dD9058722aBEE7Eb7c24B7270c5F88D342E2e90"
    private val validBtc = "bc1qw508d6qejxtdg4y5r3zarvary0c5xw7kv8f3t4"
    private val validZec = "t1LzSPwr2UDuWyG9N8zg7RkABCTzVcXAmDD"
    private val validDoge = "DDogepartyxxxxxxxxxxxxxxxxxxw1dfzr"
    private val owner = "a".repeat(64)

    @Before
    fun setUp() {
        server = MockWebServer()
        server.start()
    }

    @After
    fun tearDown() {
        runCatching { server.close() }
    }

    @Test
    fun routerExposesTightHighGainBaseSourceOptionsAndRefundRules() {
        assertEquals(
            listOf(SwapAsset.BTC, SwapAsset.SOL, SwapAsset.USDC_SOL, SwapAsset.ETH, SwapAsset.ZEC, SwapAsset.DOGE),
            SwapRouter.sourceOptionsFor(SwapAsset.USDC_BASE)
        )
        assertEquals(
            listOf(SwapAsset.BTC, SwapAsset.SOL, SwapAsset.USDC_SOL, SwapAsset.ETH, SwapAsset.ZEC, SwapAsset.DOGE, SwapAsset.USDC_BASE),
            SwapRouter.sourceOptionsFor(SwapAsset.ETH_BASE)
        )
        assertTrue(SwapRouter.requiresManualRefundAddress(SwapAsset.BTC))
        assertTrue(SwapRouter.requiresManualRefundAddress(SwapAsset.SOL))
        assertTrue(SwapRouter.requiresManualRefundAddress(SwapAsset.ZEC))
        assertTrue(SwapRouter.requiresManualRefundAddress(SwapAsset.DOGE))
        assertFalse(SwapRouter.requiresManualRefundAddress(SwapAsset.ETH))
        assertFalse(SwapRouter.requiresManualRefundAddress(SwapAsset.USDC_BASE))
        assertEquals(15_000L, SwapRouter.STATUS_POLL_INTERVAL_MS)
        assertEquals(120, SwapRouter.MAX_STATUS_POLLS)
    }

    @Test
    fun nearIntentsDryQuoteUsesAcceptedPlaceholdersAndHandlesHttp403And503() {
        val baseUrl = server.url("").toString().trimEnd('/')
        val client = NearIntentsClient(baseUrl = baseUrl, clientProvider = { OkHttpClient() })

        server.enqueue(
            MockResponse.Builder().code(201).body(
                """{"quote":{"amountOutFormatted":"3.022199","timeEstimate":24}}"""
            ).build()
        )
        val res = client.fetchQuote(SwapAsset.SOL, SwapAsset.USDC_BASE, "0.05", validBase, "")
        assertTrue(res is SwapResult.Ok)
        val reqBody = server.takeRequest().body?.utf8().orEmpty()
        assertTrue(reqBody.contains("\"recipient\":\"0x1111111111111111111111111111111111111111\""))
        assertTrue(reqBody.contains("\"refundTo\":\"So11111111111111111111111111111111111111112\""))
        assertTrue(!reqBody.contains("dEaD"))
        assertTrue(!reqBody.contains(validBase))

        server.enqueue(
            MockResponse.Builder().code(201).body(
                """{"quote":{"amountOutFormatted":"81.351233","timeEstimate":459}}"""
            ).build()
        )
        val zecRes = client.fetchQuote(SwapAsset.ZEC, SwapAsset.USDC_BASE, "0.1", validBase, "")
        assertTrue(zecRes is SwapResult.Ok)
        val zecBody = server.takeRequest().body?.utf8().orEmpty()
        assertTrue(zecBody.contains("\"refundTo\":\"$validZec\""))

        server.enqueue(
            MockResponse.Builder().code(201).body(
                """{"quote":{"amountOutFormatted":"2.3108","timeEstimate":129}}"""
            ).build()
        )
        val dogeRes = client.fetchQuote(SwapAsset.DOGE, SwapAsset.USDC_BASE, "50", validBase, "")
        assertTrue(dogeRes is SwapResult.Ok)
        val dogeBody = server.takeRequest().body?.utf8().orEmpty()
        assertTrue(dogeBody.contains("\"refundTo\":\"$validDoge\""))

        server.enqueue(MockResponse.Builder().code(403).body("<html>Forbidden</html>").build())
        val err403 = client.fetchQuote(SwapAsset.SOL, SwapAsset.USDC_BASE, "0.05", validBase, "")
        assertTrue(err403 is SwapResult.Err)
        assertTrue((err403 as SwapResult.Err).message.contains("403"))

        server.enqueue(MockResponse.Builder().code(429).body("rate limited").build())
        val err429 = client.fetchQuote(SwapAsset.SOL, SwapAsset.USDC_BASE, "0.05", validBase, "")
        assertTrue(err429 is SwapResult.Err)
        assertTrue((err429 as SwapResult.Err).message.contains("Too many requests"))

        server.enqueue(MockResponse.Builder().code(503).body("unavailable").build())
        val err503 = client.fetchQuote(SwapAsset.SOL, SwapAsset.USDC_BASE, "0.05", validBase, "")
        assertTrue(err503 is SwapResult.Err)
        assertTrue((err503 as SwapResult.Err).message.contains("503"))

        val fullReq = """"recipient":"$validBase","refundTo":"$validBtc","originAsset":"${SwapAsset.BTC.nearAssetId}","destinationAsset":"${SwapAsset.USDC_BASE.nearAssetId}","recipientType":"DESTINATION_CHAIN","refundType":"ORIGIN_CHAIN""""
        server.enqueue(
            MockResponse.Builder().code(201).body(
                """{"quoteRequest":{$fullReq},"quote":{"depositAddress":"$validBtc","amountOutFormatted":"9.9"}}"""
            ).build()
        )
        val trimmed = client.createTrade(owner, SwapAsset.BTC, SwapAsset.USDC_BASE, "0.0002", " $validBase ", " $validBtc \n")
        assertTrue(trimmed is SwapResult.Ok)
    }

    @Test
    fun nearIntentsValidatesDepositRecipientAndRejectsMemoOrMismatch() {
        val baseUrl = server.url("").toString().trimEnd('/')
        val client = NearIntentsClient(baseUrl = baseUrl, clientProvider = { OkHttpClient() })
        val validReq = """
            "recipient": "$validBase",
            "refundTo": "$validBtc",
            "originAsset": "${SwapAsset.BTC.nearAssetId}",
            "destinationAsset": "${SwapAsset.USDC_BASE.nearAssetId}",
            "recipientType": "DESTINATION_CHAIN",
            "refundType": "ORIGIN_CHAIN"
        """.trimIndent()

        server.enqueue(
            MockResponse.Builder().code(200).body(
                """
                {
                  "quoteRequest": {$validReq},
                  "quote": {
                    "depositAddress": "$validBtc",
                    "amountOutFormatted": "9.90815",
                    "deadline": "2027-01-01T00:00:00Z"
                  }
                }
                """.trimIndent()
            ).build()
        )
        val ok = client.createTrade(owner, SwapAsset.BTC, SwapAsset.USDC_BASE, "0.0002", validBase, validBtc)
        assertTrue(ok is SwapResult.Ok)
        assertEquals(validBtc, (ok as SwapResult.Ok).value.depositAddress)

        server.enqueue(
            MockResponse.Builder().code(200).body(
                """
                {
                  "quoteRequest": {
                    "recipient": "0x1dD9058722aBEE7Eb7c24B7270c5F88D342E2e91",
                    "refundTo": "$validBtc",
                    "originAsset": "${SwapAsset.BTC.nearAssetId}",
                    "destinationAsset": "${SwapAsset.USDC_BASE.nearAssetId}",
                    "recipientType": "DESTINATION_CHAIN",
                    "refundType": "ORIGIN_CHAIN"
                  },
                  "quote": {
                    "depositAddress": "$validBtc",
                    "amountOutFormatted": "9.90815"
                  }
                }
                """.trimIndent()
            ).build()
        )
        val mismatch = client.createTrade(owner, SwapAsset.BTC, SwapAsset.USDC_BASE, "0.0002", validBase, validBtc)
        assertTrue(mismatch is SwapResult.Err)

        server.enqueue(
            MockResponse.Builder().code(200).body(
                """
                {
                  "quoteRequest": {
                    "recipient": "$validBase",
                    "refundTo": "1BoatSLRHtKNngkdXEeobR76b53LETtpyT",
                    "originAsset": "${SwapAsset.BTC.nearAssetId}",
                    "destinationAsset": "${SwapAsset.USDC_BASE.nearAssetId}",
                    "recipientType": "DESTINATION_CHAIN",
                    "refundType": "ORIGIN_CHAIN"
                  },
                  "quote": {
                    "depositAddress": "$validBtc",
                    "amountOutFormatted": "9.90815"
                  }
                }
                """.trimIndent()
            ).build()
        )
        val badRefund = client.createTrade(owner, SwapAsset.BTC, SwapAsset.USDC_BASE, "0.0002", validBase, validBtc)
        assertTrue(badRefund is SwapResult.Err)

        server.enqueue(
            MockResponse.Builder().code(200).body(
                """
                {
                  "quoteRequest": {
                    "recipient": "$validBase",
                    "refundTo": "$validBtc",
                    "originAsset": "${SwapAsset.BTC.nearAssetId}",
                    "destinationAsset": "${SwapAsset.ETH_BASE.nearAssetId}",
                    "recipientType": "DESTINATION_CHAIN",
                    "refundType": "ORIGIN_CHAIN"
                  },
                  "quote": {
                    "depositAddress": "$validBtc",
                    "amountOutFormatted": "9.90815"
                  }
                }
                """.trimIndent()
            ).build()
        )
        val badDestAsset = client.createTrade(owner, SwapAsset.BTC, SwapAsset.USDC_BASE, "0.0002", validBase, validBtc)
        assertTrue(badDestAsset is SwapResult.Err)

        server.enqueue(
            MockResponse.Builder().code(200).body(
                """
                {
                  "quoteRequest": {
                    "recipient": "$validBase",
                    "refundTo": "$validBtc",
                    "originAsset": "${SwapAsset.BTC.nearAssetId}",
                    "destinationAsset": "${SwapAsset.USDC_BASE.nearAssetId}",
                    "recipientType": "INTENTS",
                    "refundType": "ORIGIN_CHAIN"
                  },
                  "quote": {
                    "depositAddress": "$validBtc",
                    "amountOutFormatted": "9.90815"
                  }
                }
                """.trimIndent()
            ).build()
        )
        val badRecipientType = client.createTrade(owner, SwapAsset.BTC, SwapAsset.USDC_BASE, "0.0002", validBase, validBtc)
        assertTrue(badRecipientType is SwapResult.Err)

        server.enqueue(
            MockResponse.Builder().code(200).body(
                """
                {
                  "quoteRequest": {$validReq},
                  "quote": {
                    "depositAddress": "$validBtc",
                    "depositMemo": "12345",
                    "amountOutFormatted": "9.90815"
                  }
                }
                """.trimIndent()
            ).build()
        )
        val memoErr = client.createTrade(owner, SwapAsset.BTC, SwapAsset.USDC_BASE, "0.0002", validBase, validBtc)
        assertTrue(memoErr is SwapResult.Err)

        val zecBadRefund = client.createTrade(owner, SwapAsset.ZEC, SwapAsset.USDC_BASE, "0.1", validBase, "u1invalidunified")
        assertTrue(zecBadRefund is SwapResult.Err)
        assertTrue((zecBadRefund as SwapResult.Err).message.contains("t1/t3"))

        val sameCoin = SwapRouter(nearClient = client).fetchQuote(SwapAsset.USDC_BASE, SwapAsset.USDC_BASE, "10", validBase, validBase)
        assertTrue(sameCoin is SwapResult.Err)
    }
}
