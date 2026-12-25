package app.kyrn.base

import app.kyrn.feed.ConnectionAdvisor
import app.kyrn.net.HttpClientProvider
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.math.BigInteger
import java.util.Locale
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

enum class BaseBlockTag(val wireValue: String) {
    LATEST("latest"),
    PENDING("pending")
}

data class BaseReceiptLog(
    val address: String,
    val topics: List<String>,
    val dataHex: String,
    val logIndex: BigInteger? = null,
    val removed: Boolean = false
) {
    fun decodeUint256Data(): BigInteger? = Erc20.decodeUint256Hex(dataHex)
}

data class BaseTransactionReceipt(
    val transactionHash: String,
    val blockNumber: BigInteger,
    val blockHash: String,
    val from: String,
    val to: String?,
    val status: Int,
    val gasUsed: BigInteger,
    val effectiveGasPrice: BigInteger? = null,
    val l1Fee: BigInteger? = null,
    val logs: List<BaseReceiptLog> = emptyList()
) {
    val isSuccess: Boolean
        get() = status == 1
}

data class BaseTransaction(
    val hash: String,
    val from: String,
    val to: String?,
    val value: BigInteger,
    val nonce: BigInteger,
    val input: String,
    val blockNumber: BigInteger? = null,
    val blockHash: String? = null,
    val gas: BigInteger? = null,
    val maxFeePerGas: BigInteger? = null,
    val maxPriorityFeePerGas: BigInteger? = null,
    val gasPrice: BigInteger? = null,
    val chainId: BigInteger? = null,
    val type: Int? = null
) {
    val isMined: Boolean
        get() = blockNumber != null && blockHash != null
}

enum class BaseTxRejectionReason {
    NONCE_TOO_LOW,
    INSUFFICIENT_FUNDS,
    REPLACEMENT_UNDERPRICED,
    INVALID_SENDER,
    INTRINSIC_GAS_TOO_LOW,
    FEE_CAP_BELOW_BASE_FEE
}

sealed class BaseSendRawTxResult {
    data class Accepted(val txHash: String) : BaseSendRawTxResult()
    data class AlreadyKnown(val txHash: String) : BaseSendRawTxResult()
    data class Rejected(
        val reason: BaseTxRejectionReason,
        val nonceConsumed: Boolean?,
        val rpcErrorCode: Int,
        val rpcErrorMessage: String
    ) : BaseSendRawTxResult()

    data class Ambiguous(
        val cause: String,
        val throwable: Throwable? = null
    ) : BaseSendRawTxResult()
}

sealed class BaseRpcException(message: String, cause: Throwable? = null) : IOException(message, cause)

class BaseRpcJsonErrorException(
    val code: Int,
    val rpcMessage: String,
    val rpcData: String? = null
) : BaseRpcException("Base RPC JSON-RPC error $code: $rpcMessage")

class BaseRpcHttpException(
    val httpCode: Int,
    val bodySnippet: String
) : BaseRpcException("Base RPC HTTP $httpCode: $bodySnippet")

class BaseRpcUnavailableException(
    message: String,
    cause: Throwable? = null
) : BaseRpcException(message, cause)

interface BaseRpc {
    suspend fun chainId(): BigInteger
    suspend fun ethBalance(address: String): BigInteger
    suspend fun usdcBalance(address: String): BigInteger
    suspend fun nonce(address: String, blockTag: BaseBlockTag = BaseBlockTag.PENDING): BigInteger
    suspend fun estimateGas(
        from: String,
        to: String,
        value: BigInteger = BigInteger.ZERO,
        data: ByteArray = ByteArray(0)
    ): BigInteger

    suspend fun baseFeePerGas(): BigInteger
    suspend fun maxPriorityFeePerGas(): BigInteger
    suspend fun l1FeeUpperBound(unsignedTxSizeBytes: Int): BigInteger
    suspend fun l1Fee(unsignedTxBytes: ByteArray): BigInteger
    suspend fun sendRawTransaction(rawTx: ByteArray): BaseSendRawTxResult
    suspend fun transactionReceipt(txHash: String): BaseTransactionReceipt?
    suspend fun transactionByHash(txHash: String): BaseTransaction?
    suspend fun blockNumber(): BigInteger
}

class BaseRpcClient internal constructor(
    endpoints: List<String>,
    private val clientProvider: () -> OkHttpClient,
    private val ioDispatcher: CoroutineDispatcher,
    private val requestTimeoutMs: Long,
    private val maxResponseBytes: Int,
    private val trackConnectionAdvisor: Boolean
) : BaseRpc {
    constructor(
        customRpcUrl: String? = null,
        clientProvider: () -> OkHttpClient = { HttpClientProvider.httpClient() },
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
        requestTimeoutMs: Long = DEFAULT_REQUEST_TIMEOUT_MS,
        trackConnectionAdvisor: Boolean = true
    ) : this(
        endpoints = buildEndpointList(customRpcUrl),
        clientProvider = clientProvider,
        ioDispatcher = ioDispatcher,
        requestTimeoutMs = requestTimeoutMs,
        maxResponseBytes = MAX_RESPONSE_BYTES,
        trackConnectionAdvisor = trackConnectionAdvisor
    )

    private enum class EndpointStatus {
        UNVERIFIED,
        VERIFIED,
        DISABLED_WRONG_CHAIN
    }

    private class EndpointState(val url: String) {
        val verifyMutex = Mutex()

        @Volatile
        var status: EndpointStatus = EndpointStatus.UNVERIFIED
    }

    private sealed class RpcEnvelope {
        data class Success(val result: JsonElement) : RpcEnvelope()
        data class Error(val code: Int, val message: String, val data: String?) : RpcEnvelope()
    }

    private class MalformedRpcResponseException(message: String, cause: Throwable? = null) :
        IOException(message, cause)

    private class RetryableHttpStatusException(val httpCode: Int) :
        IOException("Retryable HTTP status $httpCode")

    private class WrongChainIdException(val observedChainId: BigInteger) :
        IOException("Chain ID mismatch: expected ${BaseConstants.CHAIN_ID_BIG}, got $observedChainId")

    private val endpointStates: List<EndpointState>
    private val requestIdCounter = AtomicLong(1L)
    private val clientLock = Any()

    @Volatile
    private var lastBaseClient: OkHttpClient? = null

    @Volatile
    private var derivedClient: OkHttpClient? = null

    val endpointUrls: List<String>
        get() = endpointStates.map { it.url }

    init {
        require(endpoints.isNotEmpty()) { "At least one Base RPC endpoint is required" }
        require(requestTimeoutMs > 0L) { "requestTimeoutMs must be positive" }
        require(maxResponseBytes > 0) { "maxResponseBytes must be positive" }
        endpointStates = endpoints.map { EndpointState(it) }
    }

    internal fun isEndpointDisabled(url: String): Boolean =
        endpointStates.firstOrNull { it.url == url }?.status == EndpointStatus.DISABLED_WRONG_CHAIN

    override suspend fun chainId(): BigInteger = trackWalletLane {
        var lastFailure: Throwable? = null
        for (ep in endpointStates) {
            if (ep.status == EndpointStatus.DISABLED_WRONG_CHAIN) continue
            try {
                val verified = ep.verifyMutex.withLock {
                    if (ep.status == EndpointStatus.DISABLED_WRONG_CHAIN) {
                        null
                    } else {
                        when (val envelope = postJsonRpc(ep.url, "eth_chainId", JsonArray())) {
                            is RpcEnvelope.Error ->
                                throw BaseRpcJsonErrorException(envelope.code, envelope.message, envelope.data)
                            is RpcEnvelope.Success -> {
                                val observed = parseHexQuantityElement(envelope.result)
                                if (observed != BaseConstants.CHAIN_ID_BIG) {
                                    ep.status = EndpointStatus.DISABLED_WRONG_CHAIN
                                    throw WrongChainIdException(observed)
                                }
                                ep.status = EndpointStatus.VERIFIED
                                observed
                            }
                        }
                    }
                }
                if (verified != null) return@trackWalletLane verified
            } catch (e: CancellationException) {
                throw e
            } catch (e: BaseRpcJsonErrorException) {
                throw e
            } catch (e: BaseRpcHttpException) {
                throw e
            } catch (e: WrongChainIdException) {
                lastFailure = e
            } catch (e: RetryableHttpStatusException) {
                lastFailure = e
            } catch (e: MalformedRpcResponseException) {
                lastFailure = e
            } catch (e: IOException) {
                lastFailure = e
            }
        }
        throw BaseRpcUnavailableException("All Base RPC endpoints failed eth_chainId", lastFailure)
    }

    override suspend fun ethBalance(address: String): BigInteger {
        val normalizedAddr = requireNormalizedAddress(address, "address")
        val params = JsonArray().apply {
            add(normalizedAddr)
            add(BaseBlockTag.LATEST.wireValue)
        }
        return executeWithFailover("eth_getBalance", params) { parseHexQuantityElement(it) }
    }

    override suspend fun usdcBalance(address: String): BigInteger {
        val owner20 = requireAddress20(address, "address")
        val calldataHex = encodeHexData(Erc20.balanceOfCalldata(owner20))
        val callObj = JsonObject().apply {
            addProperty("to", BaseConstants.USDC_CONTRACT)
            addProperty("data", calldataHex)
        }
        val params = JsonArray().apply {
            add(callObj)
            add(BaseBlockTag.LATEST.wireValue)
        }
        return executeWithFailover("eth_call", params) { parseStrictUint256Result(it) }
    }

    override suspend fun nonce(address: String, blockTag: BaseBlockTag): BigInteger {
        val normalizedAddr = requireNormalizedAddress(address, "address")
        val params = JsonArray().apply {
            add(normalizedAddr)
            add(blockTag.wireValue)
        }
        return executeWithFailover("eth_getTransactionCount", params) { parseHexQuantityElement(it) }
    }

    override suspend fun estimateGas(
        from: String,
        to: String,
        value: BigInteger,
        data: ByteArray
    ): BigInteger {
        val normalizedFrom = requireNormalizedAddress(from, "from")
        val normalizedTo = requireNormalizedAddress(to, "to")
        require(value >= BigInteger.ZERO && value <= BaseConstants.MAX_UINT256) {
            "Transaction value out of uint256 range"
        }
        val txObj = JsonObject().apply {
            addProperty("from", normalizedFrom)
            addProperty("to", normalizedTo)
            addProperty("value", encodeHexQuantity(value))
            addProperty("data", encodeHexData(data))
        }
        val params = JsonArray().apply { add(txObj) }
        return executeWithFailover("eth_estimateGas", params) { result ->
            val gas = parseHexQuantityElement(result)
            if (gas <= BigInteger.ZERO) {
                throw MalformedRpcResponseException("eth_estimateGas returned zero gas")
            }
            gas
        }
    }

    override suspend fun baseFeePerGas(): BigInteger {
        val params = JsonArray().apply {
            add(BaseBlockTag.LATEST.wireValue)
            add(false)
        }
        return executeWithFailover("eth_getBlockByNumber", params) { result ->
            if (!result.isJsonObject) {
                throw MalformedRpcResponseException("eth_getBlockByNumber result is not a JSON object")
            }
            val baseFeeEl = result.asJsonObject.get("baseFeePerGas")
                ?: throw MalformedRpcResponseException("Latest block missing baseFeePerGas")
            parseHexQuantityElement(baseFeeEl)
        }
    }

    override suspend fun maxPriorityFeePerGas(): BigInteger = try {
        executeWithFailover("eth_maxPriorityFeePerGas", JsonArray()) { parseHexQuantityElement(it) }
    } catch (e: BaseRpcJsonErrorException) {
        if (isMethodNotFoundError(e.code, e.rpcMessage, e.rpcData)) {
            DEFAULT_PRIORITY_FEE_WEI
        } else {
            throw e
        }
    }

    override suspend fun l1FeeUpperBound(unsignedTxSizeBytes: Int): BigInteger {
        require(unsignedTxSizeBytes > 0) { "unsignedTxSizeBytes must be positive" }
        val calldataHex = encodeHexData(encodeGetL1FeeUpperBoundCalldata(unsignedTxSizeBytes))
        val callObj = JsonObject().apply {
            addProperty("to", BaseConstants.GAS_PRICE_ORACLE_CONTRACT)
            addProperty("data", calldataHex)
        }
        val params = JsonArray().apply {
            add(callObj)
            add(BaseBlockTag.LATEST.wireValue)
        }
        return executeWithFailover("eth_call", params) { parseStrictUint256Result(it) }
    }

    override suspend fun l1Fee(unsignedTxBytes: ByteArray): BigInteger {
        require(unsignedTxBytes.isNotEmpty()) { "unsignedTxBytes must not be empty" }
        val calldataHex = encodeHexData(encodeGetL1FeeCalldata(unsignedTxBytes))
        val callObj = JsonObject().apply {
            addProperty("to", BaseConstants.GAS_PRICE_ORACLE_CONTRACT)
            addProperty("data", calldataHex)
        }
        val params = JsonArray().apply {
            add(callObj)
            add(BaseBlockTag.LATEST.wireValue)
        }
        return executeWithFailover("eth_call", params) { parseStrictUint256Result(it) }
    }

    override suspend fun sendRawTransaction(rawTx: ByteArray): BaseSendRawTxResult {
        require(rawTx.isNotEmpty()) { "rawTx must not be empty" }
        val expectedTxHash = "0x${toHexLower(Keccak.keccak256(rawTx))}"
        val rawHex = encodeHexData(rawTx)
        val params = JsonArray().apply { add(rawHex) }

        if (trackConnectionAdvisor) {
            ConnectionAdvisor.onWaitStarted(ConnectionAdvisor.Lane.WALLET)
        }
        var hadAmbiguousBroadcast = false
        var lastAmbiguous: BaseSendRawTxResult.Ambiguous? = null

        try {
            for (ep in endpointStates) {
                if (ep.status == EndpointStatus.DISABLED_WRONG_CHAIN) {
                    if (lastAmbiguous == null) {
                        lastAmbiguous = BaseSendRawTxResult.Ambiguous("Endpoint disabled due to chain ID mismatch")
                    }
                    continue
                }

                val verified = try {
                    ensureEndpointVerified(ep)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: BaseRpcHttpException) {
                    if (lastAmbiguous == null) {
                        lastAmbiguous = BaseSendRawTxResult.Ambiguous(
                            "HTTP ${e.httpCode} verifying chain ID",
                            e
                        )
                    }
                    continue
                } catch (e: RetryableHttpStatusException) {
                    if (lastAmbiguous == null) {
                        lastAmbiguous = BaseSendRawTxResult.Ambiguous(
                            "HTTP ${e.httpCode} verifying chain ID",
                            e
                        )
                    }
                    continue
                } catch (e: Exception) {
                    if (lastAmbiguous == null) {
                        lastAmbiguous = BaseSendRawTxResult.Ambiguous(
                            e.message ?: "Chain ID verification failed",
                            e
                        )
                    }
                    continue
                }
                if (!verified) {
                    if (lastAmbiguous == null) {
                        lastAmbiguous = BaseSendRawTxResult.Ambiguous("Endpoint disabled due to chain ID mismatch")
                    }
                    continue
                }

                val envelope = try {
                    postJsonRpc(ep.url, "eth_sendRawTransaction", params)
                } catch (e: CancellationException) {
                    throw e
                } catch (e: BaseRpcHttpException) {
                    hadAmbiguousBroadcast = true
                    lastAmbiguous = BaseSendRawTxResult.Ambiguous(
                        "HTTP ${e.httpCode} during eth_sendRawTransaction",
                        e
                    )
                    continue
                } catch (e: RetryableHttpStatusException) {
                    hadAmbiguousBroadcast = true
                    lastAmbiguous = BaseSendRawTxResult.Ambiguous(
                        "HTTP ${e.httpCode} during eth_sendRawTransaction",
                        e
                    )
                    continue
                } catch (e: MalformedRpcResponseException) {
                    hadAmbiguousBroadcast = true
                    lastAmbiguous = BaseSendRawTxResult.Ambiguous(
                        "Malformed response during eth_sendRawTransaction: ${e.message}",
                        e
                    )
                    continue
                } catch (e: IOException) {
                    hadAmbiguousBroadcast = true
                    lastAmbiguous = BaseSendRawTxResult.Ambiguous(
                        "Transport error during eth_sendRawTransaction: ${e.message}",
                        e
                    )
                    continue
                } catch (e: Exception) {
                    hadAmbiguousBroadcast = true
                    lastAmbiguous = BaseSendRawTxResult.Ambiguous(
                        "Unexpected error during eth_sendRawTransaction: ${e.message}",
                        e
                    )
                    continue
                }

                when (envelope) {
                    is RpcEnvelope.Success -> {
                        val returnedHash = parseStrictHash32ElementOrNull(envelope.result)
                        if (returnedHash == expectedTxHash) {
                            if (trackConnectionAdvisor) {
                                ConnectionAdvisor.recordSuccess(ConnectionAdvisor.Lane.WALLET)
                            }
                            return BaseSendRawTxResult.Accepted(expectedTxHash)
                        }
                        hadAmbiguousBroadcast = true
                        lastAmbiguous = BaseSendRawTxResult.Ambiguous(
                            if (returnedHash == null) {
                                "eth_sendRawTransaction returned malformed transaction hash"
                            } else {
                                "eth_sendRawTransaction returned mismatched hash: expected $expectedTxHash, got $returnedHash"
                            }
                        )
                        continue
                    }

                    is RpcEnvelope.Error -> {
                        when (val classified = classifySendRawTxError(expectedTxHash, envelope.code, envelope.message, envelope.data)) {
                            is BaseSendRawTxResult.AlreadyKnown -> {
                                if (trackConnectionAdvisor) {
                                    ConnectionAdvisor.recordSuccess(ConnectionAdvisor.Lane.WALLET)
                                }
                                return classified
                            }

                            is BaseSendRawTxResult.Accepted -> {
                                if (trackConnectionAdvisor) {
                                    ConnectionAdvisor.recordSuccess(ConnectionAdvisor.Lane.WALLET)
                                }
                                return classified
                            }

                            is BaseSendRawTxResult.Rejected -> {
                                if (!hadAmbiguousBroadcast) {
                                    if (trackConnectionAdvisor) {
                                        ConnectionAdvisor.recordSuccess(ConnectionAdvisor.Lane.WALLET)
                                    }
                                    return classified
                                }
                                lastAmbiguous = BaseSendRawTxResult.Ambiguous(
                                    "Ambiguous earlier broadcast followed by ${classified.reason} (${classified.rpcErrorMessage})",
                                    lastAmbiguous?.throwable
                                )
                                continue
                            }

                            is BaseSendRawTxResult.Ambiguous -> {
                                hadAmbiguousBroadcast = true
                                lastAmbiguous = classified
                                continue
                            }
                        }
                    }
                }
            }

            if (trackConnectionAdvisor) {
                ConnectionAdvisor.recordFailure(ConnectionAdvisor.Lane.WALLET)
            }
            return lastAmbiguous ?: BaseSendRawTxResult.Ambiguous("No Base RPC endpoints available")
        } finally {
            if (trackConnectionAdvisor) {
                ConnectionAdvisor.onWindowEnded(ConnectionAdvisor.Lane.WALLET)
            }
        }
    }

    override suspend fun transactionReceipt(txHash: String): BaseTransactionReceipt? {
        val normalizedHash = requireValidTxHash(txHash)
        val params = JsonArray().apply { add(normalizedHash) }
        return executeWithFailover("eth_getTransactionReceipt", params) { result ->
            if (result.isJsonNull) {
                null
            } else {
                parseTransactionReceipt(result, normalizedHash)
            }
        }
    }

    override suspend fun transactionByHash(txHash: String): BaseTransaction? {
        val normalizedHash = requireValidTxHash(txHash)
        val params = JsonArray().apply { add(normalizedHash) }
        return executeWithFailover("eth_getTransactionByHash", params) { result ->
            if (result.isJsonNull) {
                null
            } else {
                parseTransaction(result, normalizedHash)
            }
        }
    }

    override suspend fun blockNumber(): BigInteger =
        executeWithFailover("eth_blockNumber", JsonArray()) { parseHexQuantityElement(it) }

    private suspend fun <T> executeWithFailover(
        method: String,
        params: JsonArray,
        parseResult: (JsonElement) -> T
    ): T = trackWalletLane {
        var lastFailure: Throwable? = null
        for (ep in endpointStates) {
            if (ep.status == EndpointStatus.DISABLED_WRONG_CHAIN) continue
            try {
                if (!ensureEndpointVerified(ep)) continue
                return@trackWalletLane when (val envelope = postJsonRpc(ep.url, method, params)) {
                    is RpcEnvelope.Error ->
                        throw BaseRpcJsonErrorException(envelope.code, envelope.message, envelope.data)
                    is RpcEnvelope.Success -> parseResult(envelope.result)
                }
            } catch (e: CancellationException) {
                throw e
            } catch (e: BaseRpcJsonErrorException) {
                throw e
            } catch (e: BaseRpcHttpException) {
                throw e
            } catch (e: WrongChainIdException) {
                lastFailure = e
            } catch (e: RetryableHttpStatusException) {
                lastFailure = e
            } catch (e: MalformedRpcResponseException) {
                lastFailure = e
            } catch (e: IOException) {
                lastFailure = e
            }
        }
        throw BaseRpcUnavailableException("All Base RPC endpoints failed for $method", lastFailure)
    }

    private suspend fun ensureEndpointVerified(ep: EndpointState): Boolean {
        when (ep.status) {
            EndpointStatus.VERIFIED -> return true
            EndpointStatus.DISABLED_WRONG_CHAIN -> return false
            EndpointStatus.UNVERIFIED -> Unit
        }
        return ep.verifyMutex.withLock {
            when (ep.status) {
                EndpointStatus.VERIFIED -> true
                EndpointStatus.DISABLED_WRONG_CHAIN -> false
                EndpointStatus.UNVERIFIED -> {
                    when (val envelope = postJsonRpc(ep.url, "eth_chainId", JsonArray())) {
                        is RpcEnvelope.Error ->
                            throw MalformedRpcResponseException(
                                "eth_chainId failed with JSON-RPC error ${envelope.code}: ${envelope.message}"
                            )
                        is RpcEnvelope.Success -> {
                            val observed = parseHexQuantityElement(envelope.result)
                            if (observed != BaseConstants.CHAIN_ID_BIG) {
                                ep.status = EndpointStatus.DISABLED_WRONG_CHAIN
                                throw WrongChainIdException(observed)
                            }
                            ep.status = EndpointStatus.VERIFIED
                            true
                        }
                    }
                }
            }
        }
    }

    private suspend fun postJsonRpc(
        endpointUrl: String,
        method: String,
        params: JsonArray
    ): RpcEnvelope = withContext(ioDispatcher) {
        val reqId = requestIdCounter.getAndIncrement()
        val payload = JsonObject().apply {
            addProperty("jsonrpc", JSON_RPC_VERSION)
            addProperty("id", reqId)
            addProperty("method", method)
            add("params", params)
        }
        val request = Request.Builder()
            .url(endpointUrl)
            .header("Accept", "application/json")
            .post(payload.toString().toRequestBody(JSON_MEDIA_TYPE))
            .build()

        httpClient().newCall(request).execute().use { response ->
            val code = response.code
            if (isEndpointFailureHttpStatus(code)) {
                throw RetryableHttpStatusException(code)
            }
            if (code != 200) {
                val snippet = readBoundedUtf8(response, MAX_ERROR_SNIPPET_BYTES)?.take(300)
                    ?: response.message
                throw BaseRpcHttpException(code, snippet)
            }
            val body = readBoundedUtf8(response, maxResponseBytes)
                ?: throw MalformedRpcResponseException("Response body exceeded $maxResponseBytes bytes")
            parseRpcEnvelope(body, reqId)
        }
    }

    private suspend fun <T> trackWalletLane(block: suspend () -> T): T {
        if (trackConnectionAdvisor) {
            ConnectionAdvisor.onWaitStarted(ConnectionAdvisor.Lane.WALLET)
        }
        return try {
            val result = block()
            if (trackConnectionAdvisor) {
                ConnectionAdvisor.recordSuccess(ConnectionAdvisor.Lane.WALLET)
            }
            result
        } catch (e: CancellationException) {
            throw e
        } catch (e: BaseRpcJsonErrorException) {
            if (trackConnectionAdvisor) {
                ConnectionAdvisor.recordSuccess(ConnectionAdvisor.Lane.WALLET)
            }
            throw e
        } catch (e: BaseRpcHttpException) {
            throw e
        } catch (e: Exception) {
            if (trackConnectionAdvisor) {
                ConnectionAdvisor.recordFailure(ConnectionAdvisor.Lane.WALLET)
            }
            throw e
        } finally {
            if (trackConnectionAdvisor) {
                ConnectionAdvisor.onWindowEnded(ConnectionAdvisor.Lane.WALLET)
            }
        }
    }

    private fun parseRpcEnvelope(body: String, expectedId: Long): RpcEnvelope {
        if (body.isBlank()) {
            throw MalformedRpcResponseException("Empty JSON-RPC response body")
        }
        val root = try {
            val parsed = JsonParser.parseString(body)
            if (!parsed.isJsonObject) {
                throw MalformedRpcResponseException("JSON-RPC response is not a JSON object")
            }
            parsed.asJsonObject
        } catch (e: MalformedRpcResponseException) {
            throw e
        } catch (e: Exception) {
            throw MalformedRpcResponseException("Invalid JSON in JSON-RPC response", e)
        }

        val versionEl = root.get("jsonrpc")
        if (versionEl == null || !versionEl.isJsonPrimitive || !versionEl.asJsonPrimitive.isString ||
            versionEl.asString != JSON_RPC_VERSION
        ) {
            throw MalformedRpcResponseException("Invalid or missing jsonrpc version")
        }

        val idEl = root.get("id")
        if (idEl == null || !idEl.isJsonPrimitive || !idEl.asJsonPrimitive.isNumber ||
            idEl.asString != expectedId.toString()
        ) {
            throw MalformedRpcResponseException("JSON-RPC response id mismatch")
        }

        val errorEl = root.get("error")
        val resultEl = root.get("result")
        val hasResultKey = root.has("result")

        if (errorEl != null && !errorEl.isJsonNull) {
            if (resultEl != null && !resultEl.isJsonNull) {
                throw MalformedRpcResponseException("JSON-RPC response contains both error and result")
            }
            if (!errorEl.isJsonObject) {
                throw MalformedRpcResponseException("JSON-RPC error field is not an object")
            }
            val errObj = errorEl.asJsonObject
            val codeEl = errObj.get("code")
            if (codeEl == null || !codeEl.isJsonPrimitive || !codeEl.asJsonPrimitive.isNumber) {
                throw MalformedRpcResponseException("JSON-RPC error missing integer code")
            }
            val code = codeEl.asString.toIntOrNull()
                ?: throw MalformedRpcResponseException("JSON-RPC error code is not an integer")
            val msgEl = errObj.get("message")
            if (msgEl == null || !msgEl.isJsonPrimitive || !msgEl.asJsonPrimitive.isString) {
                throw MalformedRpcResponseException("JSON-RPC error missing string message")
            }
            val dataEl = errObj.get("data")
            val dataStr = when {
                dataEl == null || dataEl.isJsonNull -> null
                dataEl.isJsonPrimitive && dataEl.asJsonPrimitive.isString -> dataEl.asString.take(512)
                else -> dataEl.toString().take(512)
            }
            return RpcEnvelope.Error(code = code, message = msgEl.asString, data = dataStr)
        }

        if (!hasResultKey || resultEl == null) {
            throw MalformedRpcResponseException("JSON-RPC response missing result")
        }
        return RpcEnvelope.Success(resultEl)
    }

    private fun parseTransactionReceipt(
        element: JsonElement,
        expectedHash: String
    ): BaseTransactionReceipt {
        if (!element.isJsonObject) {
            throw MalformedRpcResponseException("Receipt is not a JSON object")
        }
        val obj = element.asJsonObject
        val txHash = parseStrictHash32Element(obj.get("transactionHash"), "transactionHash")
        if (txHash != expectedHash) {
            throw MalformedRpcResponseException(
                "Receipt transactionHash mismatch: expected $expectedHash, got $txHash"
            )
        }
        val blockNumber = parseHexQuantityElement(
            obj.get("blockNumber") ?: throw MalformedRpcResponseException("Receipt missing blockNumber")
        )
        val blockHash = parseStrictHash32Element(obj.get("blockHash"), "blockHash")
        val from = parseStrictAddressElement(obj.get("from"), "from")
        val to = parseOptionalStrictAddressElement(obj.get("to"), "to")
        val status = parseStrictReceiptStatus(obj.get("status"))
        val gasUsed = parseHexQuantityElement(
            obj.get("gasUsed") ?: throw MalformedRpcResponseException("Receipt missing gasUsed")
        )
        val effectiveGasPrice = parseOptionalHexQuantityElement(obj.get("effectiveGasPrice"))
        val l1Fee = parseOptionalHexQuantityElement(obj.get("l1Fee"))

        val logsEl = obj.get("logs")
        if (logsEl == null || !logsEl.isJsonArray) {
            throw MalformedRpcResponseException("Receipt missing logs array")
        }
        val logsArray = logsEl.asJsonArray
        val logs = ArrayList<BaseReceiptLog>(logsArray.size())
        for (logEl in logsArray) {
            logs.add(parseReceiptLog(logEl))
        }

        return BaseTransactionReceipt(
            transactionHash = txHash,
            blockNumber = blockNumber,
            blockHash = blockHash,
            from = from,
            to = to,
            status = status,
            gasUsed = gasUsed,
            effectiveGasPrice = effectiveGasPrice,
            l1Fee = l1Fee,
            logs = logs
        )
    }

    private fun parseReceiptLog(element: JsonElement): BaseReceiptLog {
        if (!element.isJsonObject) {
            throw MalformedRpcResponseException("Receipt log entry is not a JSON object")
        }
        val obj = element.asJsonObject
        val address = parseStrictAddressElement(obj.get("address"), "log.address")
        val topicsEl = obj.get("topics")
        if (topicsEl == null || !topicsEl.isJsonArray) {
            throw MalformedRpcResponseException("Receipt log missing topics array")
        }
        val topicsArray = topicsEl.asJsonArray
        val topics = ArrayList<String>(topicsArray.size())
        for (topicEl in topicsArray) {
            topics.add(parseStrictHash32Element(topicEl, "log.topic"))
        }
        val dataHex = parseStrictHexDataElement(obj.get("data"), "log.data")
        val logIndex = parseOptionalHexQuantityElement(obj.get("logIndex"))
        val removedEl = obj.get("removed")
        val removed = when {
            removedEl == null || removedEl.isJsonNull -> false
            removedEl.isJsonPrimitive && removedEl.asJsonPrimitive.isBoolean -> removedEl.asBoolean
            else -> throw MalformedRpcResponseException("Receipt log removed field is not boolean")
        }
        return BaseReceiptLog(
            address = address,
            topics = topics,
            dataHex = dataHex,
            logIndex = logIndex,
            removed = removed
        )
    }

    private fun parseTransaction(
        element: JsonElement,
        expectedHash: String
    ): BaseTransaction {
        if (!element.isJsonObject) {
            throw MalformedRpcResponseException("Transaction is not a JSON object")
        }
        val obj = element.asJsonObject
        val hash = parseStrictHash32Element(obj.get("hash"), "hash")
        if (hash != expectedHash) {
            throw MalformedRpcResponseException(
                "Transaction hash mismatch: expected $expectedHash, got $hash"
            )
        }
        val from = parseStrictAddressElement(obj.get("from"), "from")
        val to = parseOptionalStrictAddressElement(obj.get("to"), "to")
        val value = parseHexQuantityElement(
            obj.get("value") ?: throw MalformedRpcResponseException("Transaction missing value")
        )
        val nonce = parseHexQuantityElement(
            obj.get("nonce") ?: throw MalformedRpcResponseException("Transaction missing nonce")
        )
        val input = parseStrictHexDataElement(obj.get("input"), "input")
        val blockNumber = parseOptionalHexQuantityElement(obj.get("blockNumber"))
        val blockHash = parseOptionalStrictHash32Element(obj.get("blockHash"), "blockHash")
        if ((blockNumber == null) != (blockHash == null)) {
            throw MalformedRpcResponseException("Transaction blockNumber/blockHash presence mismatch")
        }
        val gas = parseOptionalHexQuantityElement(obj.get("gas"))
        val maxFeePerGas = parseOptionalHexQuantityElement(obj.get("maxFeePerGas"))
        val maxPriorityFeePerGas = parseOptionalHexQuantityElement(obj.get("maxPriorityFeePerGas"))
        val gasPrice = parseOptionalHexQuantityElement(obj.get("gasPrice"))
        val chainId = parseOptionalHexQuantityElement(obj.get("chainId"))
        val typeBig = parseOptionalHexQuantityElement(obj.get("type"))
        val type = if (typeBig != null) {
            if (typeBig > BigInteger.valueOf(255L)) {
                throw MalformedRpcResponseException("Transaction type out of byte range: $typeBig")
            }
            typeBig.toInt()
        } else {
            null
        }
        return BaseTransaction(
            hash = hash,
            from = from,
            to = to,
            value = value,
            nonce = nonce,
            input = input,
            blockNumber = blockNumber,
            blockHash = blockHash,
            gas = gas,
            maxFeePerGas = maxFeePerGas,
            maxPriorityFeePerGas = maxPriorityFeePerGas,
            gasPrice = gasPrice,
            chainId = chainId,
            type = type
        )
    }

    private fun parseHexQuantityElement(element: JsonElement): BigInteger {
        if (!element.isJsonPrimitive || !element.asJsonPrimitive.isString) {
            throw MalformedRpcResponseException("Expected hex quantity string")
        }
        return parseHexQuantity(element.asString)
            ?: throw MalformedRpcResponseException("Malformed hex quantity: ${element.asString.take(80)}")
    }

    private fun parseOptionalHexQuantityElement(element: JsonElement?): BigInteger? {
        if (element == null || element.isJsonNull) return null
        return parseHexQuantityElement(element)
    }

    private fun parseStrictUint256Result(element: JsonElement): BigInteger {
        if (!element.isJsonPrimitive || !element.asJsonPrimitive.isString) {
            throw MalformedRpcResponseException("Expected 32-byte ABI uint256 hex string")
        }
        return Erc20.decodeUint256Hex(element.asString)
            ?: throw MalformedRpcResponseException("Malformed 32-byte ABI uint256 result")
    }

    private fun parseStrictAddressElement(element: JsonElement?, field: String): String {
        if (element == null || !element.isJsonPrimitive || !element.asJsonPrimitive.isString) {
            throw MalformedRpcResponseException("Missing or non-string address field: $field")
        }
        return Eip55.normalize(element.asString)
            ?: throw MalformedRpcResponseException("Malformed address in $field")
    }

    private fun parseOptionalStrictAddressElement(element: JsonElement?, field: String): String? {
        if (element == null || element.isJsonNull) return null
        return parseStrictAddressElement(element, field)
    }

    private fun parseStrictHash32Element(element: JsonElement?, field: String): String =
        parseStrictHash32ElementOrNull(element)
            ?: throw MalformedRpcResponseException("Malformed 32-byte hash in $field")

    private fun parseStrictHash32ElementOrNull(element: JsonElement?): String? {
        if (element == null || !element.isJsonPrimitive || !element.asJsonPrimitive.isString) {
            return null
        }
        return parseStrictHash32(element.asString)
    }

    private fun parseOptionalStrictHash32Element(element: JsonElement?, field: String): String? {
        if (element == null || element.isJsonNull) return null
        return parseStrictHash32Element(element, field)
    }

    private fun parseStrictHexDataElement(element: JsonElement?, field: String): String {
        if (element == null || !element.isJsonPrimitive || !element.asJsonPrimitive.isString) {
            throw MalformedRpcResponseException("Missing or non-string hex data in $field")
        }
        return parseStrictHexData(element.asString)
            ?: throw MalformedRpcResponseException("Malformed hex data in $field")
    }

    private fun parseStrictReceiptStatus(element: JsonElement?): Int {
        if (element == null || !element.isJsonPrimitive || !element.asJsonPrimitive.isString) {
            throw MalformedRpcResponseException("Receipt missing status string")
        }
        return when (element.asString) {
            "0x1" -> 1
            "0x0" -> 0
            else -> throw MalformedRpcResponseException("Invalid receipt status: ${element.asString.take(32)}")
        }
    }

    private fun httpClient(): OkHttpClient {
        val base = clientProvider()
        val cachedBase = lastBaseClient
        val cachedDerived = derivedClient
        if (cachedBase === base && cachedDerived != null) return cachedDerived
        return synchronized(clientLock) {
            val b = clientProvider()
            val d = derivedClient
            if (lastBaseClient === b && d != null) {
                d
            } else {
                val connectMs = minOf(DEFAULT_CONNECT_TIMEOUT_MS, requestTimeoutMs)
                b.newBuilder()
                    .followRedirects(false)
                    .followSslRedirects(false)
                    .retryOnConnectionFailure(false)
                    .callTimeout(requestTimeoutMs, TimeUnit.MILLISECONDS)
                    .connectTimeout(connectMs, TimeUnit.MILLISECONDS)
                    .readTimeout(requestTimeoutMs, TimeUnit.MILLISECONDS)
                    .writeTimeout(connectMs, TimeUnit.MILLISECONDS)
                    .build()
                    .also {
                        lastBaseClient = b
                        derivedClient = it
                    }
            }
        }
    }

    companion object {
        const val DEFAULT_PRIMARY_RPC_URL: String = "https://mainnet.base.org"
        const val DEFAULT_FALLBACK_RPC_URL: String = "https://base-rpc.publicnode.com"
        val DEFAULT_ENDPOINTS: List<String> = listOf(
            DEFAULT_PRIMARY_RPC_URL,
            DEFAULT_FALLBACK_RPC_URL
        )

        val DEFAULT_PRIORITY_FEE_WEI: BigInteger = BigInteger.valueOf(1_000_000L)

        const val MAX_RESPONSE_BYTES: Int = 1024 * 1024

        const val DEFAULT_REQUEST_TIMEOUT_MS: Long = 15_000L
        private const val DEFAULT_CONNECT_TIMEOUT_MS: Long = 10_000L
        private const val MAX_ERROR_SNIPPET_BYTES: Int = 4096
        private const val MAX_QUANTITY_HEX_DIGITS: Int = 64
        private const val HASH32_HEX_LENGTH: Int = 66
        private const val JSON_RPC_VERSION: String = "2.0"
        private const val JSON_RPC_METHOD_NOT_FOUND: Int = -32601
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
        private val HEX_LOWER = "0123456789abcdef".toCharArray()

        private val ALREADY_KNOWN_PATTERNS = listOf(
            "already known",
            "known transaction",
            "already imported",
            "transaction already known",
            "tx already in mempool",
            "transaction already in mempool",
            "tx already in pool",
            "transaction already in pool",
            "transaction already in the pool"
        )

        private val WHITESPACE_REGEX = Regex("""\s+""")

        private val ALREADY_KNOWN_REGEXES: List<Regex> = ALREADY_KNOWN_PATTERNS.map { phrase ->
            Regex("""(?<!\bun)(?<!\bun-)(?<!\bun )(?<!\bnot )(?<!\bnot a )\b${Regex.escape(phrase)}\b""")
        }

        private val NONCE_TOO_LOW_PATTERNS = listOf(
            "nonce too low",
            "nonce is too low",
            "nonce has already been used",
            "transaction nonce is too low"
        )

        private val REPLACEMENT_UNDERPRICED_PATTERNS = listOf(
            "replacement transaction underpriced",
            "replacement underpriced",
            "replacement tx underpriced",
            "underpriced replacement",
            "fee too low to replace"
        )

        private val INSUFFICIENT_FUNDS_PATTERNS = listOf(
            "insufficient funds",
            "insufficient balance",
            "not enough funds"
        )

        private val INVALID_SENDER_PATTERNS = listOf(
            "invalid sender",
            "invalid signature",
            "invalid chain id",
            "wrong chain id",
            "sender not an eoa",
            "sender is not an eoa"
        )

        private val INTRINSIC_GAS_TOO_LOW_PATTERNS = listOf(
            "intrinsic gas too low",
            "intrinsic gas is too low",
            "gas limit too low",
            "gas limit is too low",
            "insufficient intrinsic gas"
        )

        private val FEE_CAP_BELOW_BASE_FEE_PATTERNS = listOf(
            "max fee per gas less than block base fee",
            "fee cap less than block base fee",
            "fee cap below base fee",
            "max fee per gas is less than base fee",
            "gas fee cap is less than base fee",
            "base fee exceeds gas fee cap"
        )

        private val METHOD_NOT_FOUND_PATTERNS = listOf(
            "method not found",
            "method not supported",
            "method is not supported",
            "does not exist",
            "is not available",
            "unsupported method",
            "unknown method"
        )

        fun validateCustomRpcUrl(url: String?): String? {
            if (url == null) return null
            val trimmed = url.trim()
            if (trimmed.isEmpty()) return null
            if (trimmed.any { it.isWhitespace() || it.code < 0x20 || it.code == 0x7f }) return null
            val parsed = trimmed.toHttpUrlOrNull() ?: return null
            if (parsed.scheme != "https") return null
            if (parsed.host.isBlank()) return null
            if (parsed.username.isNotEmpty() || parsed.password.isNotEmpty()) return null
            return trimmed
        }

        fun isValidCustomRpcUrl(url: String?): Boolean = validateCustomRpcUrl(url) != null

        fun buildEndpointList(customRpcUrl: String?): List<String> {
            if (!customRpcUrl.isNullOrBlank()) {
                val validated = validateCustomRpcUrl(customRpcUrl)
                    ?: throw IllegalArgumentException("Custom Base RPC URL must be a valid https:// URL")
                return listOf(validated)
            }
            return DEFAULT_ENDPOINTS
        }

        fun parseHexQuantity(raw: String): BigInteger? {
            if (raw.length < 3 || raw[0] != '0' || raw[1] != 'x') return null
            val digitsLen = raw.length - 2
            if (digitsLen > MAX_QUANTITY_HEX_DIGITS) return null
            if (digitsLen > 1 && raw[2] == '0') return null
            for (i in 2 until raw.length) {
                if (!isAsciiHex(raw[i])) return null
            }
            return BigInteger(raw.substring(2), 16)
        }

        fun encodeHexQuantity(value: BigInteger): String {
            require(value >= BigInteger.ZERO) { "Hex quantity must be non-negative" }
            return if (value == BigInteger.ZERO) "0x0" else "0x${value.toString(16)}"
        }

        fun parseStrictHash32(raw: String): String? {
            if (raw.length != HASH32_HEX_LENGTH || raw[0] != '0' || raw[1] != 'x') return null
            for (i in 2 until HASH32_HEX_LENGTH) {
                if (!isAsciiHex(raw[i])) return null
            }
            return raw.lowercase(Locale.ROOT)
        }

        fun parseStrictHexData(raw: String): String? {
            if (raw.length < 2 || raw[0] != '0' || raw[1] != 'x') return null
            if ((raw.length - 2) % 2 != 0) return null
            for (i in 2 until raw.length) {
                if (!isAsciiHex(raw[i])) return null
            }
            return raw.lowercase(Locale.ROOT)
        }

        fun encodeHexData(bytes: ByteArray): String = "0x${toHexLower(bytes)}"

        internal fun encodeGetL1FeeUpperBoundCalldata(unsignedTxSizeBytes: Int): ByteArray {
            require(unsignedTxSizeBytes > 0) { "unsignedTxSizeBytes must be positive" }
            val out = ByteArray(4 + Erc20.UINT256_BYTES)
            BaseConstants.getL1FeeUpperBoundSelectorBytes().copyInto(out, 0)
            Erc20.encodeUint256(BigInteger.valueOf(unsignedTxSizeBytes.toLong())).copyInto(out, 4)
            return out
        }

        internal fun encodeGetL1FeeCalldata(unsignedTxBytes: ByteArray): ByteArray {
            require(unsignedTxBytes.isNotEmpty()) { "unsignedTxBytes must not be empty" }
            val paddedDataLen = ((unsignedTxBytes.size + 31) / 32) * 32
            val out = ByteArray(4 + 32 + 32 + paddedDataLen)
            BaseConstants.getL1FeeSelectorBytes().copyInto(out, 0)
            Erc20.encodeUint256(BigInteger.valueOf(32L)).copyInto(out, 4)
            Erc20.encodeUint256(BigInteger.valueOf(unsignedTxBytes.size.toLong())).copyInto(out, 4 + 32)
            unsignedTxBytes.copyInto(out, 4 + 32 + 32)
            return out
        }

        internal fun classifySendRawTxError(
            expectedTxHash: String,
            code: Int,
            message: String,
            data: String?
        ): BaseSendRawTxResult {
            val combined = buildString {
                append(message)
                if (!data.isNullOrBlank()) {
                    append(' ')
                    append(data)
                }
            }.lowercase(Locale.ROOT)
            val normalized = WHITESPACE_REGEX.replace(combined, " ")

            if (ALREADY_KNOWN_REGEXES.any { it.containsMatchIn(normalized) }) {
                return BaseSendRawTxResult.AlreadyKnown(expectedTxHash)
            }
            if (NONCE_TOO_LOW_PATTERNS.any { combined.contains(it) }) {
                return BaseSendRawTxResult.Rejected(
                    reason = BaseTxRejectionReason.NONCE_TOO_LOW,
                    nonceConsumed = true,
                    rpcErrorCode = code,
                    rpcErrorMessage = message
                )
            }
            if (REPLACEMENT_UNDERPRICED_PATTERNS.any { combined.contains(it) }) {
                return BaseSendRawTxResult.Rejected(
                    reason = BaseTxRejectionReason.REPLACEMENT_UNDERPRICED,
                    nonceConsumed = null,
                    rpcErrorCode = code,
                    rpcErrorMessage = message
                )
            }
            if (INSUFFICIENT_FUNDS_PATTERNS.any { combined.contains(it) }) {
                return BaseSendRawTxResult.Rejected(
                    reason = BaseTxRejectionReason.INSUFFICIENT_FUNDS,
                    nonceConsumed = false,
                    rpcErrorCode = code,
                    rpcErrorMessage = message
                )
            }
            if (INVALID_SENDER_PATTERNS.any { combined.contains(it) }) {
                return BaseSendRawTxResult.Rejected(
                    reason = BaseTxRejectionReason.INVALID_SENDER,
                    nonceConsumed = false,
                    rpcErrorCode = code,
                    rpcErrorMessage = message
                )
            }
            if (INTRINSIC_GAS_TOO_LOW_PATTERNS.any { combined.contains(it) }) {
                return BaseSendRawTxResult.Rejected(
                    reason = BaseTxRejectionReason.INTRINSIC_GAS_TOO_LOW,
                    nonceConsumed = false,
                    rpcErrorCode = code,
                    rpcErrorMessage = message
                )
            }
            if (FEE_CAP_BELOW_BASE_FEE_PATTERNS.any { combined.contains(it) }) {
                return BaseSendRawTxResult.Rejected(
                    reason = BaseTxRejectionReason.FEE_CAP_BELOW_BASE_FEE,
                    nonceConsumed = false,
                    rpcErrorCode = code,
                    rpcErrorMessage = message
                )
            }
            return BaseSendRawTxResult.Ambiguous(
                "Unrecognized RPC error ($code): ${message.take(200)}"
            )
        }

        internal fun isMethodNotFoundError(code: Int, message: String, data: String?): Boolean {
            if (code == JSON_RPC_METHOD_NOT_FOUND) return true
            val combined = buildString {
                append(message)
                if (!data.isNullOrBlank()) {
                    append(' ')
                    append(data)
                }
            }.lowercase(Locale.ROOT)
            return METHOD_NOT_FOUND_PATTERNS.any { combined.contains(it) }
        }

        private fun isEndpointFailureHttpStatus(code: Int): Boolean =
            code == 401 || code == 403 || code == 404 || code == 408 || code == 429 || code in 500..599

        private fun requireAddress20(address: String, paramName: String): ByteArray =
            Eip55.parse(address)
                ?: throw IllegalArgumentException("Invalid Base address for $paramName")

        private fun requireNormalizedAddress(address: String, paramName: String): String =
            Eip55.checksum(requireAddress20(address, paramName))

        private fun requireValidTxHash(txHash: String): String =
            parseStrictHash32(txHash)
                ?: throw IllegalArgumentException("Invalid transaction hash")

        private fun isAsciiHex(c: Char): Boolean =
            c in '0'..'9' || c in 'a'..'f' || c in 'A'..'F'

        private fun toHexLower(bytes: ByteArray): String {
            val out = CharArray(bytes.size * 2)
            for (i in bytes.indices) {
                val v = bytes[i].toInt() and 0xff
                out[i * 2] = HEX_LOWER[v ushr 4]
                out[i * 2 + 1] = HEX_LOWER[v and 0x0f]
            }
            return String(out)
        }

        private fun readBoundedUtf8(response: Response, maxBytes: Int): String? {
            val contentLength = response.body.contentLength()
            if (contentLength > maxBytes.toLong()) return null
            val input = response.body.byteStream()
            val out = ByteArrayOutputStream()
            val buf = ByteArray(4096)
            var total = 0
            while (true) {
                val read = input.read(buf)
                if (read < 0) break
                total += read
                if (total > maxBytes) return null
                out.write(buf, 0, read)
            }
            return String(out.toByteArray(), Charsets.UTF_8)
        }
    }
}
