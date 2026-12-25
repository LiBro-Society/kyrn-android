package app.kyrn.base

import app.kyrn.feed.ConnectionAdvisor
import app.kyrn.net.HttpClientProvider
import com.google.gson.JsonParser
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.test.runTest
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okio.Buffer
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
import java.io.EOFException
import java.io.IOException
import java.math.BigInteger
import java.net.InetAddress
import java.net.ServerSocket
import java.net.SocketTimeoutException
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class BaseRpcClientTest {
    private companion object {
        const val ADDR_A = "0x1dD9058722aBEE7Eb7c24B7270c5F88D342E2e90"
        const val ADDR_V = "0xd8dA6BF26964aF9D7eEd9e03E53415D37aA96045"
        const val BALANCE_OF_V_CALLDATA =
            "0x70a08231000000000000000000000000d8da6bf26964af9d7eed9e03e53415d37aa96045"
        const val L1_FEE_UPPER_BOUND_150_CALLDATA =
            "0xf1c7a58b0000000000000000000000000000000000000000000000000000000000000096"
        const val USDC_BASIC_UNSIGNED_HEX =
            "0x02f86c82210580830f424083b71b0082fde894833589fcd6edb6e08f4c7c32d4f71b54bda0291380b844a9059cbb000000000000000000000000d8da6bf26964af9d7eed9e03e53415d37aa9604500000000000000000000000000000000000000000000000000000000000f4240c0"
        const val USDC_BASIC_SIGNED_HEX =
            "0x02f8af82210580830f424083b71b0082fde894833589fcd6edb6e08f4c7c32d4f71b54bda0291380b844a9059cbb000000000000000000000000d8da6bf26964af9d7eed9e03e53415d37aa9604500000000000000000000000000000000000000000000000000000000000f4240c080a08f542ab8faf8b3a68304dcf4a9212aa2affb6a8f82eb6695a857958a5372953ca07c287adedc579cc14feb34c57e7000b84a11b53b888ccdf2c2e46cdcff220b80"
        const val USDC_BASIC_TX_HASH =
            "0x51338ae1ed45b4e1b0e73d86ec914084e81764fe3aa3b9ad98bc51db8f0c2df6"
        const val ETH_BASIC_TX_HASH =
            "0x796e94e9c1d05e926dfb87fd88e13090f8d6fffed73f5b9808e188bd59f01332"
        const val SAMPLE_BLOCK_HASH =
            "0xaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa"
    }

    private data class RecordedCall(
        val url: String,
        val method: String,
        val id: Long,
        val paramsJson: String
    )

    private fun String.hexToBytes(): ByteArray {
        val clean = removePrefix("0x")
        if (clean.isEmpty()) return ByteArray(0)
        return ByteArray(clean.length / 2) { i ->
            clean.substring(i * 2, i * 2 + 2).toInt(16).toByte()
        }
    }

    private fun jsonResponse(code: Int, body: String): MockResponse =
        MockResponse.Builder()
            .code(code)
            .addHeader("Connection", "close")
            .body(body)
            .build()

    private fun rpcResult(id: Long, resultJson: String): MockResponse =
        jsonResponse(200, """{"jsonrpc":"2.0","id":$id,"result":$resultJson}""")

    private fun rpcError(id: Long, code: Int, message: String, dataJson: String? = null): MockResponse {
        val escaped = message.replace("\\", "\\\\").replace("\"", "\\\"")
        val dataPart = if (dataJson != null) ""","data":$dataJson""" else ""
        return jsonResponse(
            200,
            """{"jsonrpc":"2.0","id":$id,"error":{"code":$code,"message":"$escaped"$dataPart}}"""
        )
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
        runCatching { HttpClientProvider.reset() }
        runCatching { ConnectionAdvisor.reset() }
    }

    private fun newClient(): OkHttpClient = OkHttpClient().also { trackedClients += it }

    private fun recordingClient(
        recorded: MutableList<RecordedCall>,
        extraInterceptor: Interceptor? = null
    ): OkHttpClient {
        val builder = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val req = chain.request()
                val buf = Buffer()
                req.body?.writeTo(buf)
                val rawBody = buf.readUtf8()
                val obj = JsonParser.parseString(rawBody).asJsonObject
                recorded += RecordedCall(
                    url = req.url.toString(),
                    method = obj.get("method").asString,
                    id = obj.get("id").asLong,
                    paramsJson = obj.get("params").toString()
                )
                chain.proceed(req)
            }
        if (extraInterceptor != null) {
            builder.addInterceptor(extraInterceptor)
        }
        return builder.build().also { trackedClients += it }
    }

    private fun testClient(
        endpoints: List<String>,
        okHttpClient: OkHttpClient,
        requestTimeoutMs: Long = 5_000L,
        maxResponseBytes: Int = BaseRpcClient.MAX_RESPONSE_BYTES,
        trackConnectionAdvisor: Boolean = false
    ): BaseRpcClient = BaseRpcClient(
        endpoints = endpoints,
        clientProvider = { okHttpClient },
        ioDispatcher = Dispatchers.IO,
        requestTimeoutMs = requestTimeoutMs,
        maxResponseBytes = maxResponseBytes,
        trackConnectionAdvisor = trackConnectionAdvisor
    )

    @Test
    fun endpointOrderUsesOnlyCustomUrlWhenSetAndRejectsNonHttps() {
        assertEquals(
            listOf("https://mainnet.base.org", "https://base-rpc.publicnode.com"),
            BaseRpcClient.buildEndpointList(null)
        )
        assertEquals(
            listOf("https://mainnet.base.org", "https://base-rpc.publicnode.com"),
            BaseRpcClient.buildEndpointList("   ")
        )
        assertEquals(
            listOf("https://custom.rpc.example/v1"),
            BaseRpcClient.buildEndpointList("https://custom.rpc.example/v1")
        )
        assertEquals(
            listOf("https://custom.rpc.example/v1"),
            BaseRpcClient.buildEndpointList("  https://custom.rpc.example/v1  ")
        )
        assertEquals(
            listOf("https://mainnet.base.org/"),
            BaseRpcClient.buildEndpointList("https://mainnet.base.org/")
        )

        val badUrls = listOf(
            "http://mainnet.base.org",
            "http://127.0.0.1:8545",
            "ws://mainnet.base.org",
            "wss://mainnet.base.org",
            "https://user:pass@custom.rpc.example",
            "https://",
            "not-a-url",
            "https://custom.rpc.example/bad path"
        )
        for (bad in badUrls) {
            assertFalse("Expected invalid custom URL: $bad", BaseRpcClient.isValidCustomRpcUrl(bad))
            assertThrowsIllegalArgument { BaseRpcClient(customRpcUrl = bad) }
        }
    }

    @Test
    fun failoverOrderRetriesTransport5xx429AndMalformedResponsesAndCachesChainId() = runTest {
        val ep1 = MockWebServer()
        val ep2 = MockWebServer()
        val ep3 = MockWebServer()
        ep1.start()
        ep2.start()
        ep3.start()
        try {
            val recorded = CopyOnWriteArrayList<RecordedCall>()
            val url1 = ep1.url("/ep1").toString()
            val url2 = ep2.url("/ep2").toString()
            val url3 = ep3.url("/ep3").toString()

            ep1.enqueue(jsonResponse(503, "service unavailable"))
            ep2.enqueue(jsonResponse(429, "rate limited"))
            ep3.enqueue(rpcResult(3L, "\"0x2105\""))
            ep3.enqueue(rpcResult(4L, "\"0x100\""))

            ep1.enqueue(rpcResult(5L, "\"0x2105\""))
            ep1.enqueue(rpcResult(999L, "\"0x200\""))
            ep2.enqueue(rpcResult(7L, "\"0x2105\""))
            ep2.enqueue(jsonResponse(200, """{"jsonrpc":"2.0","id":8,"result":"0x${"a".repeat(2048)}"}"""))
            ep3.enqueue(rpcResult(9L, "\"0x101\""))

            val client = testClient(
                endpoints = listOf(url1, url2, url3),
                okHttpClient = recordingClient(recorded),
                maxResponseBytes = 512
            )

            assertEquals(BigInteger.valueOf(0x100L), client.blockNumber())
            assertEquals(BigInteger.valueOf(0x101L), client.blockNumber())

            assertEquals(
                listOf(
                    url1 to "eth_chainId",
                    url2 to "eth_chainId",
                    url3 to "eth_chainId",
                    url3 to "eth_blockNumber",
                    url1 to "eth_chainId",
                    url1 to "eth_blockNumber",
                    url2 to "eth_chainId",
                    url2 to "eth_blockNumber",
                    url3 to "eth_blockNumber"
                ),
                recorded.map { it.url to it.method }
            )
        } finally {
            ep1.close()
            ep2.close()
            ep3.close()
        }

        val closedServer = MockWebServer()
        closedServer.start()
        val deadUrl = closedServer.url("/dead").toString()
        closedServer.close()

        val liveServer = MockWebServer()
        liveServer.start()
        try {
            val recorded = CopyOnWriteArrayList<RecordedCall>()
            liveServer.enqueue(rpcResult(2L, "\"0x2105\""))
            liveServer.enqueue(rpcResult(3L, "\"0x42\""))
            val client = testClient(
                endpoints = listOf(deadUrl, liveServer.url("/live").toString()),
                okHttpClient = recordingClient(recorded),
                requestTimeoutMs = 1_500L
            )
            assertEquals(BigInteger.valueOf(0x42L), client.blockNumber())
        } finally {
            liveServer.close()
        }
    }

    @Test
    fun chainIdMismatchDisablesEndpointForSessionAndFailsOver() = runTest {
        val wrongChain = MockWebServer()
        val baseMainnet = MockWebServer()
        wrongChain.start()
        baseMainnet.start()
        try {
            val recorded = CopyOnWriteArrayList<RecordedCall>()
            val wrongUrl = wrongChain.url("/wrong").toString()
            val goodUrl = baseMainnet.url("/good").toString()

            wrongChain.enqueue(rpcResult(1L, "\"0x1\""))
            baseMainnet.enqueue(rpcResult(2L, "\"0x2105\""))
            baseMainnet.enqueue(rpcResult(3L, "\"0xde0b6b3a7640000\""))
            baseMainnet.enqueue(rpcResult(4L, "\"0x500\""))

            val client = testClient(
                endpoints = listOf(wrongUrl, goodUrl),
                okHttpClient = recordingClient(recorded)
            )

            assertEquals(BigInteger("1000000000000000000"), client.ethBalance(ADDR_A))
            assertTrue(client.isEndpointDisabled(wrongUrl))
            assertFalse(client.isEndpointDisabled(goodUrl))

            assertEquals(BigInteger.valueOf(0x500L), client.blockNumber())
            assertEquals(1, recorded.count { it.url == wrongUrl })
            assertEquals(
                listOf(
                    wrongUrl to "eth_chainId",
                    goodUrl to "eth_chainId",
                    goodUrl to "eth_getBalance",
                    goodUrl to "eth_blockNumber"
                ),
                recorded.map { it.url to it.method }
            )
        } finally {
            wrongChain.close()
            baseMainnet.close()
        }

        val sepolia = MockWebServer()
        sepolia.start()
        try {
            sepolia.enqueue(rpcResult(1L, "\"0x14a34\""))
            val client = testClient(
                endpoints = listOf(sepolia.url("/").toString()),
                okHttpClient = newClient()
            )
            var threw = false
            try {
                client.chainId()
            } catch (_: BaseRpcUnavailableException) {
                threw = true
            }
            assertTrue("Expected BaseRpcUnavailableException on wrong chainId", threw)
            assertTrue(client.isEndpointDisabled(sepolia.url("/").toString()))
        } finally {
            sepolia.close()
        }
    }

    @Test
    fun jsonRpcErrorAndNonRetryableHttpErrorsDoNotFailOver() = runTest {
        val ep1 = MockWebServer()
        val ep2 = MockWebServer()
        ep1.start()
        ep2.start()
        try {
            val recorded = CopyOnWriteArrayList<RecordedCall>()
            val url1 = ep1.url("/ep1").toString()
            val url2 = ep2.url("/ep2").toString()

            ep1.enqueue(rpcResult(1L, "\"0x2105\""))
            ep1.enqueue(rpcError(2L, -32000, "execution reverted"))
            ep1.enqueue(jsonResponse(400, """{"error":"bad request"}"""))

            val client = testClient(
                endpoints = listOf(url1, url2),
                okHttpClient = recordingClient(recorded)
            )

            var jsonErr: BaseRpcJsonErrorException? = null
            try {
                client.l1FeeUpperBound(150)
            } catch (e: BaseRpcJsonErrorException) {
                jsonErr = e
            }
            assertNotNull("Expected BaseRpcJsonErrorException", jsonErr)
            assertEquals(-32000, jsonErr!!.code)
            assertEquals("execution reverted", jsonErr.rpcMessage)
            assertEquals(0, recorded.count { it.url == url2 })

            var httpErr: BaseRpcHttpException? = null
            try {
                client.blockNumber()
            } catch (e: BaseRpcHttpException) {
                httpErr = e
            }
            assertNotNull("Expected BaseRpcHttpException on HTTP 400", httpErr)
            assertEquals(400, httpErr!!.httpCode)
            assertEquals(0, recorded.count { it.url == url2 })
        } finally {
            ep1.close()
            ep2.close()
        }
    }

    @Test
    fun allReadMethodsEncodeExactRequestsAndParseResponsesStrictly() = runTest {
        val server = MockWebServer()
        server.start()
        try {
            val recorded = CopyOnWriteArrayList<RecordedCall>()
            val client = testClient(
                endpoints = listOf(server.url("/").toString()),
                okHttpClient = recordingClient(recorded)
            )

            server.enqueue(rpcResult(1L, "\"0x2105\""))
            assertEquals(BaseConstants.CHAIN_ID_BIG, client.chainId())

            server.enqueue(rpcResult(2L, "\"0x12c221cc6a000\""))
            assertEquals(BigInteger.valueOf(330_000_000_000_000L), client.ethBalance(ADDR_A))

            server.enqueue(
                rpcResult(3L, "\"0x00000000000000000000000000000000000000000000000000000000000f4240\"")
            )
            assertEquals(BigInteger.valueOf(1_000_000L), client.usdcBalance(ADDR_V))
            val usdcCallParams = JsonParser.parseString(recorded.last().paramsJson).asJsonArray
            assertEquals(BaseConstants.USDC_CONTRACT, usdcCallParams.get(0).asJsonObject.get("to").asString)
            assertEquals(BALANCE_OF_V_CALLDATA, usdcCallParams.get(0).asJsonObject.get("data").asString)
            assertEquals("latest", usdcCallParams.get(1).asString)

            server.enqueue(rpcResult(4L, "\"0x7\""))
            assertEquals(BigInteger.valueOf(7L), client.nonce(ADDR_A, BaseBlockTag.PENDING))
            assertTrue(recorded.last().paramsJson.contains("\"pending\""))

            server.enqueue(rpcResult(5L, "\"0x6\""))
            assertEquals(BigInteger.valueOf(6L), client.nonce(ADDR_A, BaseBlockTag.LATEST))
            assertTrue(recorded.last().paramsJson.contains("\"latest\""))

            server.enqueue(rpcResult(6L, "\"0xfde8\""))
            assertEquals(
                BigInteger.valueOf(65_000L),
                client.estimateGas(
                    from = ADDR_A,
                    to = BaseConstants.USDC_CONTRACT,
                    value = BigInteger.ZERO,
                    data = BALANCE_OF_V_CALLDATA.hexToBytes()
                )
            )
            val estObj = JsonParser.parseString(recorded.last().paramsJson).asJsonArray.get(0).asJsonObject
            assertEquals(ADDR_A, estObj.get("from").asString)
            assertEquals(BaseConstants.USDC_CONTRACT, estObj.get("to").asString)
            assertEquals("0x0", estObj.get("value").asString)
            assertEquals(BALANCE_OF_V_CALLDATA, estObj.get("data").asString)

            server.enqueue(rpcResult(7L, """{"number":"0x10","baseFeePerGas":"0x4c4b40"}"""))
            assertEquals(BigInteger.valueOf(5_000_000L), client.baseFeePerGas())

            server.enqueue(rpcResult(8L, "\"0x1e8480\""))
            assertEquals(BigInteger.valueOf(2_000_000L), client.maxPriorityFeePerGas())

            server.enqueue(rpcError(9L, -32601, "the method eth_maxPriorityFeePerGas does not exist/is not available"))
            assertEquals(BaseRpcClient.DEFAULT_PRIORITY_FEE_WEI, client.maxPriorityFeePerGas())

            server.enqueue(rpcError(10L, -32000, "internal server error"))
            var threwOther = false
            try {
                client.maxPriorityFeePerGas()
            } catch (_: BaseRpcJsonErrorException) {
                threwOther = true
            }
            assertTrue(threwOther)

            server.enqueue(
                rpcResult(11L, "\"0x000000000000000000000000000000000000000000000000000000000007a120\"")
            )
            assertEquals(BigInteger.valueOf(500_000L), client.l1FeeUpperBound(150))
            val upperObj = JsonParser.parseString(recorded.last().paramsJson).asJsonArray.get(0).asJsonObject
            assertEquals(BaseConstants.GAS_PRICE_ORACLE_CONTRACT, upperObj.get("to").asString)
            assertEquals(L1_FEE_UPPER_BOUND_150_CALLDATA, upperObj.get("data").asString)

            val unsignedBytes = USDC_BASIC_UNSIGNED_HEX.hexToBytes()
            server.enqueue(
                rpcResult(12L, "\"0x0000000000000000000000000000000000000000000000000000000000061a80\"")
            )
            assertEquals(BigInteger.valueOf(400_000L), client.l1Fee(unsignedBytes))
            val l1CallDataHex = JsonParser.parseString(recorded.last().paramsJson)
                .asJsonArray.get(0).asJsonObject.get("data").asString
            val expectedL1Prefix = "0x49948e0e" +
                "0000000000000000000000000000000000000000000000000000000000000020" +
                unsignedBytes.size.toString(16).padStart(64, '0')
            assertTrue(l1CallDataHex.startsWith(expectedL1Prefix))
            val payloadPart = l1CallDataHex.removePrefix(expectedL1Prefix)
            assertEquals(0, payloadPart.length % 64)
            assertTrue(payloadPart.startsWith(USDC_BASIC_UNSIGNED_HEX.removePrefix("0x")))

            val topicFrom = "0x0000000000000000000000001dd9058722abee7eb7c24b7270c5f88d342e2e90"
            val topicTo = "0x000000000000000000000000d8da6bf26964af9d7eed9e03e53415d37aa96045"
            server.enqueue(
                rpcResult(
                    13L,
                    """{
                        "transactionHash":"$USDC_BASIC_TX_HASH",
                        "blockNumber":"0xbc614e",
                        "blockHash":"$SAMPLE_BLOCK_HASH",
                        "from":"${ADDR_A.lowercase()}",
                        "to":"${BaseConstants.USDC_CONTRACT.lowercase()}",
                        "status":"0x1",
                        "gasUsed":"0xd2f0",
                        "effectiveGasPrice":"0x5b8d80",
                        "l1Fee":"0x186a0",
                        "logs":[{
                            "address":"${BaseConstants.USDC_CONTRACT.lowercase()}",
                            "topics":["${BaseConstants.ERC20_TRANSFER_TOPIC}","$topicFrom","$topicTo"],
                            "data":"0x00000000000000000000000000000000000000000000000000000000000f4240",
                            "logIndex":"0x3",
                            "removed":false
                        }]
                    }"""
                )
            )
            val receipt = client.transactionReceipt(USDC_BASIC_TX_HASH)
            assertNotNull(receipt)
            assertEquals(USDC_BASIC_TX_HASH, receipt!!.transactionHash)
            assertEquals(BigInteger.valueOf(12_345_678L), receipt.blockNumber)
            assertEquals(ADDR_A, receipt.from)
            assertEquals(BaseConstants.USDC_CONTRACT, receipt.to)
            assertEquals(1, receipt.status)
            assertTrue(receipt.isSuccess)
            assertEquals(BigInteger.valueOf(54_000L), receipt.gasUsed)
            assertEquals(BigInteger.valueOf(6_000_000L), receipt.effectiveGasPrice)
            assertEquals(BigInteger.valueOf(100_000L), receipt.l1Fee)
            assertEquals(1, receipt.logs.size)
            assertEquals(BaseConstants.USDC_CONTRACT, receipt.logs[0].address)
            assertEquals(BigInteger.valueOf(1_000_000L), receipt.logs[0].decodeUint256Data())
            assertFalse(receipt.logs[0].removed)

            server.enqueue(rpcResult(14L, "null"))
            assertNull(client.transactionReceipt(USDC_BASIC_TX_HASH))

            server.enqueue(
                rpcResult(
                    15L,
                    """{
                        "hash":"$ETH_BASIC_TX_HASH",
                        "from":"${ADDR_A.lowercase()}",
                        "to":"${ADDR_V.lowercase()}",
                        "value":"0x12c221cc6a000",
                        "nonce":"0x1",
                        "input":"0x",
                        "blockNumber":null,
                        "blockHash":null,
                        "gas":"0x5208",
                        "maxFeePerGas":"0xb71b00",
                        "maxPriorityFeePerGas":"0xf4240",
                        "chainId":"0x2105",
                        "type":"0x2"
                    }"""
                )
            )
            val pendingTx = client.transactionByHash(ETH_BASIC_TX_HASH)
            assertNotNull(pendingTx)
            assertEquals(ETH_BASIC_TX_HASH, pendingTx!!.hash)
            assertEquals(ADDR_A, pendingTx.from)
            assertEquals(ADDR_V, pendingTx.to)
            assertEquals(BigInteger.valueOf(330_000_000_000_000L), pendingTx.value)
            assertEquals(BigInteger.ONE, pendingTx.nonce)
            assertEquals("0x", pendingTx.input)
            assertFalse(pendingTx.isMined)
            assertEquals(2, pendingTx.type)

            server.enqueue(rpcResult(16L, "null"))
            assertNull(client.transactionByHash(ETH_BASIC_TX_HASH))

            server.enqueue(rpcResult(17L, "\"0x123456\""))
            assertEquals(BigInteger.valueOf(0x123456L), client.blockNumber())
        } finally {
            server.close()
        }
    }

    @Test
    fun malformedHexLengthsAndMismatchedHashesAreRejected() = runTest {
        val badQuantities = listOf(
            "",
            "0",
            "0x",
            "0X1",
            "0x00",
            "0x01",
            "0x0a",
            "123",
            "-0x1",
            "0x-1",
            "0x1g",
            " 0x1",
            "0x1 ",
            "0x" + "f".repeat(65)
        )
        for (raw in badQuantities) {
            assertNull("Expected reject for quantity '$raw'", BaseRpcClient.parseHexQuantity(raw))
        }
        assertEquals(BigInteger.ZERO, BaseRpcClient.parseHexQuantity("0x0"))
        assertEquals(BigInteger.valueOf(0x2105L), BaseRpcClient.parseHexQuantity("0x2105"))
        assertEquals(BaseConstants.MAX_UINT256, BaseRpcClient.parseHexQuantity("0x" + "f".repeat(64)))

        assertNull(BaseRpcClient.parseStrictHash32("0x" + "a".repeat(63)))
        assertNull(BaseRpcClient.parseStrictHash32("0x" + "a".repeat(65)))
        assertNull(BaseRpcClient.parseStrictHash32("a".repeat(64)))
        assertNull(BaseRpcClient.parseStrictHash32("0X" + "a".repeat(64)))
        assertNull(BaseRpcClient.parseStrictHash32("0x" + "g".repeat(64)))
        assertEquals(USDC_BASIC_TX_HASH, BaseRpcClient.parseStrictHash32(USDC_BASIC_TX_HASH.replace("a", "A")))

        assertNull(BaseRpcClient.parseStrictHexData(""))
        assertNull(BaseRpcClient.parseStrictHexData("0x1"))
        assertNull(BaseRpcClient.parseStrictHexData("0X00"))
        assertNull(BaseRpcClient.parseStrictHexData("0xzz"))
        assertEquals("0x", BaseRpcClient.parseStrictHexData("0x"))
        assertEquals("0xabcd", BaseRpcClient.parseStrictHexData("0xABCD"))

        val server = MockWebServer()
        server.start()
        try {
            val client = testClient(
                endpoints = listOf(server.url("/").toString()),
                okHttpClient = newClient()
            )
            server.enqueue(rpcResult(1L, "\"0x2105\""))
            assertEquals(BaseConstants.CHAIN_ID_BIG, client.chainId())

            server.enqueue(rpcResult(2L, "\"0x01\""))
            assertThrowsUnavailable { client.ethBalance(ADDR_A) }

            server.enqueue(rpcResult(3L, "\"0x\""))
            assertThrowsUnavailable { client.usdcBalance(ADDR_A) }

            server.enqueue(rpcResult(4L, "\"0x0\""))
            assertThrowsUnavailable { client.estimateGas(ADDR_A, ADDR_V) }

            server.enqueue(
                rpcResult(
                    5L,
                    """{
                        "transactionHash":"$ETH_BASIC_TX_HASH",
                        "blockNumber":"0x1",
                        "blockHash":"$SAMPLE_BLOCK_HASH",
                        "from":"${ADDR_A.lowercase()}",
                        "to":"${ADDR_V.lowercase()}",
                        "status":"0x1",
                        "gasUsed":"0x5208",
                        "logs":[]
                    }"""
                )
            )
            assertThrowsUnavailable { client.transactionReceipt(USDC_BASIC_TX_HASH) }

            server.enqueue(
                rpcResult(
                    6L,
                    """{
                        "transactionHash":"$USDC_BASIC_TX_HASH",
                        "blockNumber":"0x1",
                        "blockHash":"$SAMPLE_BLOCK_HASH",
                        "from":"${ADDR_A.lowercase()}",
                        "to":"${ADDR_V.lowercase()}",
                        "status":"0x2",
                        "gasUsed":"0x5208",
                        "logs":[]
                    }"""
                )
            )
            assertThrowsUnavailable { client.transactionReceipt(USDC_BASIC_TX_HASH) }

            server.enqueue(
                rpcResult(
                    7L,
                    """{
                        "hash":"$USDC_BASIC_TX_HASH",
                        "from":"${ADDR_A.lowercase()}",
                        "to":"${ADDR_V.lowercase()}",
                        "value":"0x1",
                        "nonce":"0x0",
                        "input":"0x"
                    }"""
                )
            )
            assertThrowsUnavailable { client.transactionByHash(ETH_BASIC_TX_HASH) }

            server.enqueue(
                rpcResult(
                    8L,
                    """{
                        "hash":"$ETH_BASIC_TX_HASH",
                        "from":"${ADDR_A.lowercase()}",
                        "to":"${ADDR_V.lowercase()}",
                        "value":"0x1",
                        "nonce":"0x0",
                        "input":"0x",
                        "blockNumber":"0x10",
                        "blockHash":null
                    }"""
                )
            )
            assertThrowsUnavailable { client.transactionByHash(ETH_BASIC_TX_HASH) }
        } finally {
            server.close()
        }
    }

    @Test
    fun sendRawTransactionHandlesAcceptedAndAlreadyKnown() = runTest {
        val server = MockWebServer()
        server.start()
        try {
            val rawTx = USDC_BASIC_SIGNED_HEX.hexToBytes()
            val recorded = CopyOnWriteArrayList<RecordedCall>()
            val client = testClient(
                endpoints = listOf(server.url("/").toString()),
                okHttpClient = recordingClient(recorded)
            )

            server.enqueue(rpcResult(1L, "\"0x2105\""))
            server.enqueue(rpcResult(2L, "\"$USDC_BASIC_TX_HASH\""))
            assertEquals(
                BaseSendRawTxResult.Accepted(USDC_BASIC_TX_HASH),
                client.sendRawTransaction(rawTx)
            )
            val sentParams = JsonParser.parseString(recorded.last().paramsJson).asJsonArray
            assertEquals(USDC_BASIC_SIGNED_HEX, sentParams.get(0).asString)

            val alreadyKnownMessages = listOf(
                "already known",
                "known transaction: $USDC_BASIC_TX_HASH",
                "already imported",
                "Transaction already in the pool"
            )
            var id = 3L
            for (msg in alreadyKnownMessages) {
                server.enqueue(rpcError(id++, -32000, msg))
                assertEquals(
                    "Expected AlreadyKnown for '$msg'",
                    BaseSendRawTxResult.AlreadyKnown(USDC_BASIC_TX_HASH),
                    client.sendRawTransaction(rawTx)
                )
            }
        } finally {
            server.close()
        }
    }

    @Test
    fun sendRawTransactionDefinitiveRejectionsDoNotFailOver() = runTest {
        val ep1 = MockWebServer()
        val ep2 = MockWebServer()
        ep1.start()
        ep2.start()
        try {
            val rawTx = USDC_BASIC_SIGNED_HEX.hexToBytes()
            val recorded = CopyOnWriteArrayList<RecordedCall>()
            val url1 = ep1.url("/ep1").toString()
            val url2 = ep2.url("/ep2").toString()

            val cases = listOf(
                Triple("nonce too low: next nonce 5, tx nonce 0", BaseTxRejectionReason.NONCE_TOO_LOW, true),
                Triple(
                    "insufficient funds for l1Fee + l2Fee + value",
                    BaseTxRejectionReason.INSUFFICIENT_FUNDS,
                    false
                ),
                Triple(
                    "replacement transaction underpriced",
                    BaseTxRejectionReason.REPLACEMENT_UNDERPRICED,
                    null
                ),
                Triple("invalid sender", BaseTxRejectionReason.INVALID_SENDER, false),
                Triple("intrinsic gas too low: have 10000, want 21000", BaseTxRejectionReason.INTRINSIC_GAS_TOO_LOW, false),
                Triple(
                    "max fee per gas less than block base fee: baseFee 200",
                    BaseTxRejectionReason.FEE_CAP_BELOW_BASE_FEE,
                    false
                )
            )

            ep1.enqueue(rpcResult(1L, "\"0x2105\""))
            var id = 2L
            for ((msg, _, _) in cases) {
                ep1.enqueue(rpcError(id++, -32000, msg))
            }

            val client = testClient(
                endpoints = listOf(url1, url2),
                okHttpClient = recordingClient(recorded)
            )

            for ((msg, expectedReason, expectedNonceConsumed) in cases) {
                val res = client.sendRawTransaction(rawTx)
                assertTrue("Expected Rejected for '$msg', got $res", res is BaseSendRawTxResult.Rejected)
                val rej = res as BaseSendRawTxResult.Rejected
                assertEquals(expectedReason, rej.reason)
                assertEquals(expectedNonceConsumed, rej.nonceConsumed)
            }
            assertEquals(0, recorded.count { it.url == url2 })
        } finally {
            ep1.close()
            ep2.close()
        }

        val wrongChain = MockWebServer()
        val goodNode = MockWebServer()
        wrongChain.start()
        goodNode.start()
        try {
            val rawTx = USDC_BASIC_SIGNED_HEX.hexToBytes()
            wrongChain.enqueue(rpcResult(1L, "\"0x1\""))
            goodNode.enqueue(rpcResult(2L, "\"0x2105\""))
            goodNode.enqueue(rpcError(3L, -32000, "insufficient funds for gas * price + value"))

            val client = testClient(
                endpoints = listOf(wrongChain.url("/wrong").toString(), goodNode.url("/good").toString()),
                okHttpClient = newClient()
            )
            val res = client.sendRawTransaction(rawTx)
            assertTrue("Expected Rejected after pre-broadcast chainId failover, got $res", res is BaseSendRawTxResult.Rejected)
            assertEquals(BaseTxRejectionReason.INSUFFICIENT_FUNDS, (res as BaseSendRawTxResult.Rejected).reason)
            assertEquals(false, res.nonceConsumed)
        } finally {
            wrongChain.close()
            goodNode.close()
        }
    }

    @Test
    fun sendRawTransactionHashMismatchTimeoutDroppedConnectionAnd5xxAreAmbiguousAndFailOverWithExactSameBytes() = runTest {
        val rawTx = USDC_BASIC_SIGNED_HEX.hexToBytes()

        val badHashServer = MockWebServer()
        badHashServer.start()
        try {
            badHashServer.enqueue(rpcResult(1L, "\"0x2105\""))
            badHashServer.enqueue(rpcResult(2L, "\"$ETH_BASIC_TX_HASH\""))
            val client = testClient(
                endpoints = listOf(badHashServer.url("/").toString()),
                okHttpClient = newClient()
            )
            val res = client.sendRawTransaction(rawTx)
            assertTrue("Expected Ambiguous on hash mismatch, got $res", res is BaseSendRawTxResult.Ambiguous)
        } finally {
            badHashServer.close()
        }

        val ep1 = MockWebServer()
        val ep2 = MockWebServer()
        ep1.start()
        ep2.start()
        try {
            val recorded = CopyOnWriteArrayList<RecordedCall>()
            ep1.enqueue(rpcResult(1L, "\"0x2105\""))
            ep1.enqueue(rpcResult(2L, "\"$ETH_BASIC_TX_HASH\""))
            ep2.enqueue(rpcResult(3L, "\"0x2105\""))
            ep2.enqueue(rpcResult(4L, "\"$USDC_BASIC_TX_HASH\""))

            val client = testClient(
                endpoints = listOf(ep1.url("/ep1").toString(), ep2.url("/ep2").toString()),
                okHttpClient = recordingClient(recorded)
            )
            assertEquals(
                BaseSendRawTxResult.Accepted(USDC_BASIC_TX_HASH),
                client.sendRawTransaction(rawTx)
            )
            val sendCalls = recorded.filter { it.method == "eth_sendRawTransaction" }
            assertEquals(2, sendCalls.size)
            assertEquals(sendCalls[0].paramsJson, sendCalls[1].paramsJson)
            assertEquals("""["$USDC_BASIC_SIGNED_HEX"]""", sendCalls[0].paramsJson)
        } finally {
            ep1.close()
            ep2.close()
        }

        val releaseLatch = CountDownLatch(1)
        val hangingServer = ServerSocket(0, 5, InetAddress.getByName("127.0.0.1"))
        val acceptThread = Thread {
            try {
                while (!hangingServer.isClosed) {
                    val sock = hangingServer.accept()
                    releaseLatch.await(5, TimeUnit.SECONDS)
                    runCatching { sock.close() }
                }
            } catch (_: Exception) {
            }
        }
        acceptThread.isDaemon = true
        acceptThread.start()
        try {
            val hangingUrl = "http://127.0.0.1:${hangingServer.localPort}/hang"
            val singleTimeoutClient = testClient(
                endpoints = listOf(hangingUrl),
                okHttpClient = newClient(),
                requestTimeoutMs = 200L
            )
            val timeoutRes = singleTimeoutClient.sendRawTransaction(rawTx)
            assertTrue("Expected Ambiguous on real socket timeout, got $timeoutRes", timeoutRes is BaseSendRawTxResult.Ambiguous)
        } finally {
            releaseLatch.countDown()
            runCatching { hangingServer.close() }
            runCatching { acceptThread.join(2_000L) }
        }

        val eofEp1 = MockWebServer()
        val okEp2 = MockWebServer()
        eofEp1.start()
        okEp2.start()
        try {
            val recorded = CopyOnWriteArrayList<RecordedCall>()
            val url1 = eofEp1.url("/ep1").toString()
            val url2 = okEp2.url("/ep2").toString()

            eofEp1.enqueue(rpcResult(1L, "\"0x2105\""))
            okEp2.enqueue(rpcResult(3L, "\"0x2105\""))
            okEp2.enqueue(rpcError(4L, -32000, "already known"))

            val dropSendInterceptor = Interceptor { chain ->
                val req = chain.request()
                val buf = Buffer()
                req.body?.writeTo(buf)
                val body = buf.readUtf8()
                if (req.url.toString() == url1 && body.contains("eth_sendRawTransaction")) {
                    throw EOFException("unexpected end of stream")
                }
                chain.proceed(req)
            }
            val client = testClient(
                endpoints = listOf(url1, url2),
                okHttpClient = recordingClient(recorded, dropSendInterceptor)
            )
            assertEquals(
                BaseSendRawTxResult.AlreadyKnown(USDC_BASIC_TX_HASH),
                client.sendRawTransaction(rawTx)
            )
            val sendCalls = recorded.filter { it.method == "eth_sendRawTransaction" }
            assertEquals(2, sendCalls.size)
            assertEquals(sendCalls[0].paramsJson, sendCalls[1].paramsJson)

            val errServer = MockWebServer()
            errServer.start()
            try {
                errServer.enqueue(rpcResult(1L, "\"0x2105\""))
                errServer.enqueue(jsonResponse(500, "internal error"))
                errServer.enqueue(rpcError(3L, -32000, "txpool is full"))
                errServer.enqueue(rpcError(4L, -32000, "nonce too high"))
                errServer.enqueue(rpcError(5L, -32000, "transaction with same nonce already exists"))
                val single = testClient(
                    endpoints = listOf(errServer.url("/").toString()),
                    okHttpClient = newClient()
                )
                assertTrue(single.sendRawTransaction(rawTx) is BaseSendRawTxResult.Ambiguous)
                assertTrue(single.sendRawTransaction(rawTx) is BaseSendRawTxResult.Ambiguous)
                assertTrue(single.sendRawTransaction(rawTx) is BaseSendRawTxResult.Ambiguous)
                assertTrue(single.sendRawTransaction(rawTx) is BaseSendRawTxResult.Ambiguous)
            } finally {
                errServer.close()
            }
        } finally {
            eofEp1.close()
            okEp2.close()
        }
    }

    @Test
    fun sendRawTransactionNeverDowngradesAmbiguousBroadcastToRejected() = runTest {
        val rawTx = USDC_BASIC_SIGNED_HEX.hexToBytes()

        val ep1 = MockWebServer()
        val ep2 = MockWebServer()
        ep1.start()
        ep2.start()
        try {
            val recorded = CopyOnWriteArrayList<RecordedCall>()
            val url1 = ep1.url("/ep1").toString()
            val url2 = ep2.url("/ep2").toString()

            ep1.enqueue(rpcResult(1L, "\"0x2105\""))
            ep2.enqueue(rpcResult(3L, "\"0x2105\""))
            ep2.enqueue(rpcError(4L, -32000, "insufficient funds for gas * price + value"))

            ep1.enqueue(jsonResponse(503, "gateway timeout"))
            ep2.enqueue(rpcError(6L, -32000, "nonce too low"))

            ep1.enqueue(rpcResult(7L, "\"$ETH_BASIC_TX_HASH\""))
            ep2.enqueue(rpcError(8L, -32000, "replacement transaction underpriced"))

            var timedOutOnce = false
            val timeoutFirstSend = Interceptor { chain ->
                val req = chain.request()
                val buf = Buffer()
                req.body?.writeTo(buf)
                val body = buf.readUtf8()
                if (!timedOutOnce && req.url.toString() == url1 && body.contains("eth_sendRawTransaction")) {
                    timedOutOnce = true
                    throw SocketTimeoutException("read timed out after request write")
                }
                chain.proceed(req)
            }

            val client = testClient(
                endpoints = listOf(url1, url2),
                okHttpClient = recordingClient(recorded, timeoutFirstSend)
            )

            val resAfterTimeout = client.sendRawTransaction(rawTx)
            assertTrue("Timeout + insufficient funds must remain Ambiguous, got $resAfterTimeout", resAfterTimeout is BaseSendRawTxResult.Ambiguous)

            val resAfter503 = client.sendRawTransaction(rawTx)
            assertTrue("503 + nonce too low must remain Ambiguous, got $resAfter503", resAfter503 is BaseSendRawTxResult.Ambiguous)

            val resAfterHashMismatch = client.sendRawTransaction(rawTx)
            assertTrue(
                "Hash mismatch + replacement underpriced must remain Ambiguous, got $resAfterHashMismatch",
                resAfterHashMismatch is BaseSendRawTxResult.Ambiguous
            )

            val sendBodies = recorded.filter { it.method == "eth_sendRawTransaction" }.map { it.paramsJson }
            assertEquals(6, sendBodies.size)
            assertTrue(sendBodies.all { it == """["$USDC_BASIC_SIGNED_HEX"]""" })
        } finally {
            ep1.close()
            ep2.close()
        }
    }

    @Test
    fun http401_403_404_408FailOverForChainIdAndReadsAndRecordWalletFailureOnlyWhenAllFail() = runTest {
        val ep1 = MockWebServer()
        val ep2 = MockWebServer()
        ep1.start()
        ep2.start()
        try {
            val url1 = ep1.url("/ep1").toString()
            val url2 = ep2.url("/ep2").toString()

            val chainRecorded = CopyOnWriteArrayList<RecordedCall>()
            ep1.enqueue(jsonResponse(403, "forbidden"))
            ep2.enqueue(rpcResult(2L, "\"0x2105\""))
            val chainClient = testClient(
                endpoints = listOf(url1, url2),
                okHttpClient = recordingClient(chainRecorded),
                trackConnectionAdvisor = true
            )
            assertEquals(BaseConstants.CHAIN_ID_BIG, chainClient.chainId())
            assertEquals(
                listOf(url1 to "eth_chainId", url2 to "eth_chainId"),
                chainRecorded.map { it.url to it.method }
            )
            assertNull(ConnectionAdvisor.banner.value)

            val readRecorded = CopyOnWriteArrayList<RecordedCall>()
            ep1.enqueue(jsonResponse(403, "forbidden"))
            ep2.enqueue(rpcResult(2L, "\"0x2105\""))
            ep2.enqueue(rpcResult(3L, "\"0x10\""))
            ep1.enqueue(rpcResult(4L, "\"0x2105\""))
            ep1.enqueue(jsonResponse(403, "forbidden"))
            ep2.enqueue(rpcResult(6L, "\"0x64\""))
            ep1.enqueue(jsonResponse(401, "unauthorized"))
            ep2.enqueue(rpcResult(8L, "\"0x11\""))
            ep1.enqueue(jsonResponse(404, "not found"))
            ep2.enqueue(rpcResult(10L, "\"0x12\""))
            ep1.enqueue(jsonResponse(408, "request timeout"))
            ep2.enqueue(rpcResult(12L, "\"0x13\""))

            val readClient = testClient(
                endpoints = listOf(url1, url2),
                okHttpClient = recordingClient(readRecorded),
                trackConnectionAdvisor = true
            )
            assertEquals(BigInteger.valueOf(0x10L), readClient.blockNumber())
            assertEquals(BigInteger.valueOf(0x64L), readClient.ethBalance(ADDR_A))
            assertEquals(BigInteger.valueOf(0x11L), readClient.blockNumber())
            assertEquals(BigInteger.valueOf(0x12L), readClient.blockNumber())
            assertEquals(BigInteger.valueOf(0x13L), readClient.blockNumber())
            assertNull("Successful failovers must not record ConnectionAdvisor failures", ConnectionAdvisor.banner.value)

            ConnectionAdvisor.reset()
            for (attempt in 1..ConnectionAdvisor.FAILURE_THRESHOLD) {
                ep1.enqueue(jsonResponse(403, "forbidden"))
                ep2.enqueue(jsonResponse(403, "forbidden"))
                assertThrowsUnavailable { readClient.blockNumber() }
                if (attempt < ConnectionAdvisor.FAILURE_THRESHOLD) {
                    assertNull(
                        "Expected no banner before threshold on attempt $attempt",
                        ConnectionAdvisor.banner.value
                    )
                }
            }
            val banner = ConnectionAdvisor.banner.value
            assertNotNull("Expected wallet-lane banner after all endpoints failed", banner)
            assertEquals(ConnectionAdvisor.Lane.WALLET, banner!!.lane)
        } finally {
            ep1.close()
            ep2.close()
        }
    }

    @Test
    fun sendRawTransactionFailsOverOn403BeforeAndDuringBroadcast() = runTest {
        val rawTx = USDC_BASIC_SIGNED_HEX.hexToBytes()

        val ep1Before = MockWebServer()
        val ep2Before = MockWebServer()
        ep1Before.start()
        ep2Before.start()
        try {
            val recorded = CopyOnWriteArrayList<RecordedCall>()
            val url1 = ep1Before.url("/ep1").toString()
            val url2 = ep2Before.url("/ep2").toString()

            ep1Before.enqueue(jsonResponse(403, "forbidden"))
            ep2Before.enqueue(rpcResult(2L, "\"0x2105\""))
            ep2Before.enqueue(rpcResult(3L, "\"$USDC_BASIC_TX_HASH\""))

            val client = testClient(
                endpoints = listOf(url1, url2),
                okHttpClient = recordingClient(recorded)
            )
            assertEquals(
                BaseSendRawTxResult.Accepted(USDC_BASIC_TX_HASH),
                client.sendRawTransaction(rawTx)
            )
            assertEquals(
                listOf(
                    url1 to "eth_chainId",
                    url2 to "eth_chainId",
                    url2 to "eth_sendRawTransaction"
                ),
                recorded.map { it.url to it.method }
            )
        } finally {
            ep1Before.close()
            ep2Before.close()
        }

        val ep1PreRej = MockWebServer()
        val ep2PreRej = MockWebServer()
        ep1PreRej.start()
        ep2PreRej.start()
        try {
            ep1PreRej.enqueue(jsonResponse(403, "forbidden"))
            ep2PreRej.enqueue(rpcResult(2L, "\"0x2105\""))
            ep2PreRej.enqueue(rpcError(3L, -32000, "insufficient funds for gas * price + value"))

            ep1PreRej.enqueue(jsonResponse(400, "bad request"))
            ep2PreRej.enqueue(rpcError(5L, -32000, "invalid sender"))

            val client = testClient(
                endpoints = listOf(ep1PreRej.url("/ep1").toString(), ep2PreRej.url("/ep2").toString()),
                okHttpClient = newClient()
            )
            val res403 = client.sendRawTransaction(rawTx)
            assertTrue("Expected Rejected after pre-broadcast 403, got $res403", res403 is BaseSendRawTxResult.Rejected)
            assertEquals(BaseTxRejectionReason.INSUFFICIENT_FUNDS, (res403 as BaseSendRawTxResult.Rejected).reason)
            assertEquals(false, res403.nonceConsumed)

            val res400 = client.sendRawTransaction(rawTx)
            assertTrue("Expected Rejected after pre-broadcast 400, got $res400", res400 is BaseSendRawTxResult.Rejected)
            assertEquals(BaseTxRejectionReason.INVALID_SENDER, (res400 as BaseSendRawTxResult.Rejected).reason)
        } finally {
            ep1PreRej.close()
            ep2PreRej.close()
        }

        val ep1During = MockWebServer()
        val ep2During = MockWebServer()
        ep1During.start()
        ep2During.start()
        try {
            val recorded = CopyOnWriteArrayList<RecordedCall>()
            val url1 = ep1During.url("/ep1").toString()
            val url2 = ep2During.url("/ep2").toString()

            ep1During.enqueue(rpcResult(1L, "\"0x2105\""))
            ep1During.enqueue(jsonResponse(403, "forbidden"))
            ep2During.enqueue(rpcResult(3L, "\"0x2105\""))
            ep2During.enqueue(rpcResult(4L, "\"$USDC_BASIC_TX_HASH\""))

            ep1During.enqueue(jsonResponse(403, "forbidden"))
            ep2During.enqueue(rpcError(6L, -32000, "insufficient funds for gas * price + value"))

            ep1During.enqueue(jsonResponse(400, "bad request"))
            ep2During.enqueue(rpcError(8L, -32000, "nonce too low"))

            val client = testClient(
                endpoints = listOf(url1, url2),
                okHttpClient = recordingClient(recorded)
            )

            assertEquals(
                BaseSendRawTxResult.Accepted(USDC_BASIC_TX_HASH),
                client.sendRawTransaction(rawTx)
            )
            val ambAfter403 = client.sendRawTransaction(rawTx)
            assertTrue(
                "403 during broadcast + Rejected on ep2 must stay Ambiguous, got $ambAfter403",
                ambAfter403 is BaseSendRawTxResult.Ambiguous
            )

            val ambAfter400 = client.sendRawTransaction(rawTx)
            assertTrue(
                "400 during broadcast + Rejected on ep2 must stay Ambiguous, got $ambAfter400",
                ambAfter400 is BaseSendRawTxResult.Ambiguous
            )

            val sendCalls = recorded.filter { it.method == "eth_sendRawTransaction" }
            assertEquals(6, sendCalls.size)
            assertTrue(sendCalls.all { it.paramsJson == """["$USDC_BASIC_SIGNED_HEX"]""" })
        } finally {
            ep1During.close()
            ep2During.close()
        }
    }

    @Test
    fun unknownTransactionAndNegatedPhrasesAreNotAlreadyKnown() = runTest {
        val nonMatches = listOf(
            "unknown transaction",
            "unknown transaction type",
            "unknown transaction type: 0x05",
            "not a known transaction",
            "tx is not a known transaction",
            "not  a\tknown transaction",
            "not known transaction",
            "not already known",
            "un-known transaction",
            "un known transaction",
            "known transactions"
        )
        for (msg in nonMatches) {
            val classified = BaseRpcClient.classifySendRawTxError(USDC_BASIC_TX_HASH, -32000, msg, null)
            assertTrue(
                "Expected Ambiguous (not AlreadyKnown) for '$msg', got $classified",
                classified is BaseSendRawTxResult.Ambiguous
            )
        }
        val splitNegated = BaseRpcClient.classifySendRawTxError(
            USDC_BASIC_TX_HASH,
            -32000,
            "not a",
            "known transaction"
        )
        assertTrue(
            "Expected Ambiguous for split 'not a' + 'known transaction', got $splitNegated",
            splitNegated is BaseSendRawTxResult.Ambiguous
        )

        val validMatches = listOf(
            "already known",
            "known transaction",
            "known transaction: $USDC_BASIC_TX_HASH",
            "RPC error: known transaction",
            "already imported",
            "transaction already known",
            "tx already in mempool",
            "transaction already in mempool",
            "tx already in pool",
            "transaction already in pool",
            "Transaction already in the pool"
        )
        for (msg in validMatches) {
            assertEquals(
                "Expected AlreadyKnown for '$msg'",
                BaseSendRawTxResult.AlreadyKnown(USDC_BASIC_TX_HASH),
                BaseRpcClient.classifySendRawTxError(USDC_BASIC_TX_HASH, -32000, msg, null)
            )
        }

        val ep1 = MockWebServer()
        val ep2 = MockWebServer()
        ep1.start()
        ep2.start()
        try {
            val rawTx = USDC_BASIC_SIGNED_HEX.hexToBytes()
            ep1.enqueue(rpcResult(1L, "\"0x2105\""))
            ep1.enqueue(jsonResponse(500, "internal error"))
            ep2.enqueue(rpcResult(3L, "\"0x2105\""))
            ep2.enqueue(rpcError(4L, -32000, "unknown transaction"))

            val client = testClient(
                endpoints = listOf(ep1.url("/ep1").toString(), ep2.url("/ep2").toString()),
                okHttpClient = newClient()
            )
            val res = client.sendRawTransaction(rawTx)
            assertTrue(
                "Expected Ambiguous after ambiguous broadcast + unknown transaction, got $res",
                res is BaseSendRawTxResult.Ambiguous
            )
        } finally {
            ep1.close()
            ep2.close()
        }
    }

    @Test
    fun customRpcUrlNeverFallsBackToPublicEndpoints() = runTest {
        val customUrl = "https://custom.rpc.example/v1"
        val requestedUrls = CopyOnWriteArrayList<String>()
        val failingClient = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val url = chain.request().url.toString()
                requestedUrls += url
                throw IOException("simulated custom RPC failure")
            }
            .build()
            .also { trackedClients += it }

        val client = BaseRpcClient(
            customRpcUrl = customUrl,
            clientProvider = { failingClient },
            ioDispatcher = Dispatchers.IO,
            trackConnectionAdvisor = false
        )
        assertEquals(listOf(customUrl), client.endpointUrls)

        assertThrowsUnavailable { client.blockNumber() }
        assertEquals(listOf(customUrl), requestedUrls)

        val sendRes = client.sendRawTransaction(USDC_BASIC_SIGNED_HEX.hexToBytes())
        assertTrue("Expected Ambiguous when custom RPC fails, got $sendRes", sendRes is BaseSendRawTxResult.Ambiguous)
        assertEquals(listOf(customUrl, customUrl), requestedUrls)
        assertTrue(
            requestedUrls.none {
                it.startsWith(BaseRpcClient.DEFAULT_PRIMARY_RPC_URL) ||
                    it.startsWith(BaseRpcClient.DEFAULT_FALLBACK_RPC_URL)
            }
        )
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

            val originUrl = originServer.url("/rpc").toString()
            val targetUrl = redirectTarget.url("/hijack").toString()

            redirectTarget.enqueue(rpcResult(1L, "\"0x2105\""))
            redirectTarget.enqueue(rpcResult(2L, "\"0x99\""))
            originServer.enqueue(
                MockResponse.Builder()
                    .code(307)
                    .addHeader("Connection", "close")
                    .addHeader("Location", targetUrl)
                    .body("")
                    .build()
            )

            val client = testClient(
                endpoints = listOf(originUrl),
                okHttpClient = okClient
            )

            var httpErr: BaseRpcHttpException? = null
            try {
                client.blockNumber()
            } catch (e: BaseRpcHttpException) {
                httpErr = e
            }
            assertNotNull("Expected BaseRpcHttpException on 307 redirect", httpErr)
            assertEquals(307, httpErr!!.httpCode)
            assertEquals(listOf(originUrl), networkUrls)
            assertTrue(networkUrls.none { it == targetUrl })

            originServer.enqueue(rpcResult(2L, "\"0x2105\""))
            originServer.enqueue(
                MockResponse.Builder()
                    .code(307)
                    .addHeader("Connection", "close")
                    .addHeader("Location", targetUrl)
                    .body("")
                    .build()
            )
            val sendRes = client.sendRawTransaction(USDC_BASIC_SIGNED_HEX.hexToBytes())
            assertTrue(
                "Expected Ambiguous on 307 during sendRawTransaction, got $sendRes",
                sendRes is BaseSendRawTxResult.Ambiguous
            )
            assertEquals(listOf(originUrl, originUrl, originUrl), networkUrls)
            assertTrue(networkUrls.none { it == targetUrl })
        } finally {
            originServer.close()
            redirectTarget.close()
        }
    }

    private fun assertThrowsIllegalArgument(block: () -> Unit) {
        var threw = false
        try {
            block()
        } catch (_: IllegalArgumentException) {
            threw = true
        }
        assertTrue("Expected IllegalArgumentException", threw)
    }

    private suspend fun assertThrowsUnavailable(block: suspend () -> Unit) {
        var threw = false
        try {
            block()
        } catch (_: BaseRpcUnavailableException) {
            threw = true
        }
        assertTrue("Expected BaseRpcUnavailableException", threw)
    }
}
