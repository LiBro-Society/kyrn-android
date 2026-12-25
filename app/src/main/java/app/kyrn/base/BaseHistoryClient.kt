package app.kyrn.base

import app.kyrn.net.HttpClientProvider
import app.kyrn.wallet.AssetAmount
import app.kyrn.wallet.AssetId
import com.google.gson.JsonArray
import com.google.gson.JsonElement
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.Response
import java.io.ByteArrayOutputStream
import java.math.BigInteger
import java.time.Instant
import java.util.concurrent.TimeUnit

enum class BaseHistoryDirection {
    INCOMING,
    OUTGOING,
    SELF
}

data class BaseHistoryTransfer(
    val txHash: String,
    val asset: AssetId,
    val amount: AssetAmount,
    val from: String,
    val to: String,
    val direction: BaseHistoryDirection,
    val blockNumber: BigInteger?,
    val timestampMs: Long?,
    val logIndex: Int? = null,
    val feeWei: BigInteger? = null
) {
    init {
        require(asset == AssetId.USDC_BASE || asset == AssetId.ETH_BASE) {
            "BaseHistoryTransfer only supports USDC_BASE and ETH_BASE, got ${asset.wireId}"
        }
        require(amount.asset == asset) {
            "Amount asset ${amount.asset.wireId} does not match transfer asset ${asset.wireId}"
        }
        require(amount.isPositive) { "Transfer amount must be positive" }
        if (blockNumber != null) {
            require(blockNumber >= BigInteger.ZERO) { "blockNumber must be non-negative" }
        }
        if (logIndex != null) {
            require(logIndex >= 0) { "logIndex must be non-negative" }
        }
        if (feeWei != null) {
            require(feeWei >= BigInteger.ZERO) { "feeWei must be non-negative" }
        }
    }
}

data class BaseHistoryResult(
    val items: List<BaseHistoryTransfer>,
    val hadError: Boolean,
    val errorDetail: String? = null
)

interface BaseHistory {
    suspend fun fetchUsdcTransfers(
        address: String,
        maxItems: Int = BaseHistoryClient.DEFAULT_MAX_ITEMS
    ): BaseHistoryResult

    suspend fun fetchEthTransfers(
        address: String,
        maxItems: Int = BaseHistoryClient.DEFAULT_MAX_ITEMS
    ): BaseHistoryResult

    suspend fun fetchAllTransfers(
        address: String,
        maxItems: Int = BaseHistoryClient.DEFAULT_MAX_ITEMS
    ): BaseHistoryResult
}

class BaseHistoryClient internal constructor(
    baseUrl: String,
    private val clientProvider: () -> OkHttpClient,
    private val ioDispatcher: CoroutineDispatcher,
    private val requestTimeoutMs: Long,
    private val maxResponseBytes: Int
) : BaseHistory {
    constructor(
        baseUrl: String = DEFAULT_BASE_URL,
        clientProvider: () -> OkHttpClient = { HttpClientProvider.httpClient() },
        ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
        requestTimeoutMs: Long = DEFAULT_REQUEST_TIMEOUT_MS
    ) : this(
        baseUrl = validateHttpsBaseUrl(baseUrl),
        clientProvider = clientProvider,
        ioDispatcher = ioDispatcher,
        requestTimeoutMs = requestTimeoutMs,
        maxResponseBytes = MAX_RESPONSE_BYTES
    )

    private sealed class FetchOutcome {
        data class Body(val text: String) : FetchOutcome()
        data class Error(val detail: String) : FetchOutcome()
    }

    private val normalizedBaseUrl: String = baseUrl.trimEnd('/')
    private val clientLock = Any()

    @Volatile
    private var cachedClient: Pair<OkHttpClient, OkHttpClient>? = null

    init {
        require(normalizedBaseUrl.isNotBlank()) { "baseUrl must not be blank" }
        require(requestTimeoutMs > 0L) { "requestTimeoutMs must be positive" }
        require(maxResponseBytes > 0) { "maxResponseBytes must be positive" }
    }

    override suspend fun fetchUsdcTransfers(
        address: String,
        maxItems: Int
    ): BaseHistoryResult {
        val normalizedAddr = Eip55.normalize(address)
            ?: return BaseHistoryResult(emptyList(), hadError = true, errorDetail = "Invalid Base address")
        val cap = maxItems.coerceIn(1, MAX_ITEMS_CAP)
        val url = "$normalizedBaseUrl/api/v2/addresses/$normalizedAddr/token-transfers?type=ERC-20"
        return when (val fetched = fetchJsonBody(url)) {
            is FetchOutcome.Error -> BaseHistoryResult(emptyList(), hadError = true, errorDetail = fetched.detail)
            is FetchOutcome.Body -> parseUsdcTransfers(fetched.text, normalizedAddr, cap)
        }
    }

    override suspend fun fetchEthTransfers(
        address: String,
        maxItems: Int
    ): BaseHistoryResult {
        val normalizedAddr = Eip55.normalize(address)
            ?: return BaseHistoryResult(emptyList(), hadError = true, errorDetail = "Invalid Base address")
        val cap = maxItems.coerceIn(1, MAX_ITEMS_CAP)
        val url = "$normalizedBaseUrl/api/v2/addresses/$normalizedAddr/transactions"
        return when (val fetched = fetchJsonBody(url)) {
            is FetchOutcome.Error -> BaseHistoryResult(emptyList(), hadError = true, errorDetail = fetched.detail)
            is FetchOutcome.Body -> parseEthTransfers(fetched.text, normalizedAddr, cap)
        }
    }

    override suspend fun fetchAllTransfers(
        address: String,
        maxItems: Int
    ): BaseHistoryResult = coroutineScope {
        val normalizedAddr = Eip55.normalize(address)
            ?: return@coroutineScope BaseHistoryResult(emptyList(), hadError = true, errorDetail = "Invalid Base address")
        val cap = maxItems.coerceIn(1, MAX_ITEMS_CAP)
        val usdcDeferred = async { fetchUsdcTransfers(normalizedAddr, cap) }
        val ethDeferred = async { fetchEthTransfers(normalizedAddr, cap) }
        val usdc = usdcDeferred.await()
        val eth = ethDeferred.await()
        val trimmed = mergeHistory(usdc.items, eth.items, cap)
        val hadError = usdc.hadError || eth.hadError
        val detail = listOfNotNull(usdc.errorDetail, eth.errorDetail)
            .takeIf { it.isNotEmpty() }
            ?.joinToString("; ")
        BaseHistoryResult(items = trimmed, hadError = hadError, errorDetail = detail)
    }

    private suspend fun fetchJsonBody(url: String): FetchOutcome = withContext(ioDispatcher) {
        try {
            val request = Request.Builder()
                .url(url)
                .header("Accept", "application/json")
                .get()
                .build()
            httpClient().newCall(request).execute().use { response ->
                if (response.code != 200) {
                    return@withContext FetchOutcome.Error("HTTP ${response.code}")
                }
                val body = readBoundedUtf8(response, maxResponseBytes)
                    ?: return@withContext FetchOutcome.Error("Response exceeded $maxResponseBytes bytes")
                FetchOutcome.Body(body)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            FetchOutcome.Error(e.message ?: e::class.java.simpleName)
        }
    }

    private fun httpClient(): OkHttpClient {
        val base = clientProvider()
        val cached = cachedClient
        if (cached != null && cached.first === base) return cached.second
        return synchronized(clientLock) {
            val b = clientProvider()
            val cur = cachedClient
            if (cur != null && cur.first === b) {
                cur.second
            } else {
                val derived = b.newBuilder()
                    .followRedirects(false)
                    .followSslRedirects(false)
                    .retryOnConnectionFailure(false)
                    .callTimeout(requestTimeoutMs, TimeUnit.MILLISECONDS)
                    .connectTimeout(requestTimeoutMs, TimeUnit.MILLISECONDS)
                    .readTimeout(requestTimeoutMs, TimeUnit.MILLISECONDS)
                    .build()
                cachedClient = b to derived
                derived
            }
        }
    }

    companion object {
        const val DEFAULT_BASE_URL: String = "https://base-history.kyrn.app"
        const val DEFAULT_REQUEST_TIMEOUT_MS: Long = 20_000L
        const val MAX_RESPONSE_BYTES: Int = 1024 * 1024
        const val DEFAULT_MAX_ITEMS: Int = 50
        const val MAX_ITEMS_CAP: Int = 100
        const val MAX_RAW_ITEMS_SCANNED: Int = 500
        private const val MAX_UINT256_DECIMAL_LENGTH: Int = 78

        fun mergeHistory(
            usdc: List<BaseHistoryTransfer>,
            eth: List<BaseHistoryTransfer>,
            maxItems: Int = DEFAULT_MAX_ITEMS
        ): List<BaseHistoryTransfer> {
            val cap = maxItems.coerceIn(1, MAX_ITEMS_CAP)
            val seenKeys = HashSet<String>(usdc.size + eth.size)
            val combined = ArrayList<BaseHistoryTransfer>(usdc.size + eth.size)
            for (item in usdc) {
                val key = "${item.asset.wireId}:${item.txHash}:${item.logIndex ?: -1}"
                if (seenKeys.add(key)) combined.add(item)
            }
            for (item in eth) {
                val key = "${item.asset.wireId}:${item.txHash}:${item.logIndex ?: -1}"
                if (seenKeys.add(key)) combined.add(item)
            }
            combined.sortWith(
                compareByDescending<BaseHistoryTransfer> { it.timestampMs ?: Long.MIN_VALUE }
                    .thenByDescending { it.blockNumber ?: BigInteger.valueOf(-1L) }
                    .thenByDescending { it.logIndex ?: -1 }
                    .thenBy { it.txHash }
            )
            return if (combined.size > cap) combined.subList(0, cap).toList() else combined
        }

        private val USDC_CONTRACT_20: ByteArray = requireNotNull(Eip55.parse(BaseConstants.USDC_CONTRACT)) {
            "Invalid Base USDC contract constant"
        }

        private fun validateHttpsBaseUrl(url: String): String {
            val trimmed = url.trim().trimEnd('/')
            require(trimmed.isNotEmpty() && trimmed.none { it.isWhitespace() || it.code < 0x20 || it.code == 0x7f }) {
                "History base URL must be a valid https:// URL"
            }
            val parsed = trimmed.toHttpUrlOrNull()
                ?: throw IllegalArgumentException("History base URL must be a valid https:// URL")
            require(parsed.scheme == "https" && parsed.host.isNotBlank()) {
                "History base URL must use https://"
            }
            require(parsed.username.isEmpty() && parsed.password.isEmpty()) {
                "History base URL must not contain credentials"
            }
            return trimmed
        }

        fun parseUsdcTransfers(
            body: String,
            queriedAddress: String,
            maxItems: Int = DEFAULT_MAX_ITEMS
        ): BaseHistoryResult {
            val queriedChecksummed = Eip55.normalize(queriedAddress)
                ?: return BaseHistoryResult(emptyList(), hadError = true, errorDetail = "Invalid Base address")
            val cap = maxItems.coerceIn(1, MAX_ITEMS_CAP)
            val itemsArray = extractItemsArray(body)
                ?: return BaseHistoryResult(emptyList(), hadError = true, errorDetail = "Invalid Blockscout payload")

            val out = ArrayList<BaseHistoryTransfer>(minOf(itemsArray.size(), cap))
            var hadItemError = false
            val scanLimit = minOf(itemsArray.size(), MAX_RAW_ITEMS_SCANNED)

            for (i in 0 until scanLimit) {
                if (out.size >= cap) break
                val itemEl = itemsArray.get(i)
                if (itemEl == null || !itemEl.isJsonObject) {
                    hadItemError = true
                    continue
                }
                val item = itemEl.asJsonObject

                val tokenEl = item.get("token")
                if (tokenEl == null || !tokenEl.isJsonObject) {
                    hadItemError = true
                    continue
                }
                val tokenObj = tokenEl.asJsonObject
                val tokenAddr20 = parseTokenContractAddress20(tokenObj)
                if (tokenAddr20 == null) {
                    hadItemError = true
                    continue
                }
                if (!tokenAddr20.contentEquals(USDC_CONTRACT_20)) {
                    continue
                }

                val tokenTypeEl = tokenObj.get("type")
                if (tokenTypeEl != null && !tokenTypeEl.isJsonNull) {
                    if (!tokenTypeEl.isJsonPrimitive || !tokenTypeEl.asJsonPrimitive.isString) {
                        hadItemError = true
                        continue
                    }
                    if (tokenTypeEl.asString != "ERC-20") {
                        continue
                    }
                }

                val tokenDecimalsEl = tokenObj.get("decimals")
                if (tokenDecimalsEl != null && !tokenDecimalsEl.isJsonNull) {
                    val tokenDec = parseStrictNonNegativeInt(tokenDecimalsEl)
                    if (tokenDec != BaseConstants.USDC_DECIMALS) {
                        hadItemError = true
                        continue
                    }
                }

                val totalEl = item.get("total")
                if (totalEl == null || !totalEl.isJsonObject) {
                    hadItemError = true
                    continue
                }
                val totalObj = totalEl.asJsonObject
                val totalDecimalsEl = totalObj.get("decimals")
                if (totalDecimalsEl != null && !totalDecimalsEl.isJsonNull) {
                    val totalDec = parseStrictNonNegativeInt(totalDecimalsEl)
                    if (totalDec != BaseConstants.USDC_DECIMALS) {
                        hadItemError = true
                        continue
                    }
                }

                val rawUnits = parseStrictUint256Decimal(totalObj.get("value"))
                if (rawUnits == null) {
                    hadItemError = true
                    continue
                }
                if (rawUnits == BigInteger.ZERO) {
                    continue
                }

                val txHash = parseTokenTransferTxHash(item)
                val from = parseAddressObjectHash(item.get("from"))
                val to = parseAddressObjectHash(item.get("to"))
                if (txHash == null || from == null || to == null) {
                    hadItemError = true
                    continue
                }

                val direction = directionFor(queriedChecksummed, from, to)
                if (direction == null) {
                    hadItemError = true
                    continue
                }

                val blockNumberEl = item.get("block_number")
                if (blockNumberEl == null || blockNumberEl.isJsonNull) {
                    hadItemError = true
                    continue
                }
                val blockNumber = parseStrictUint256Decimal(blockNumberEl)
                if (blockNumber == null) {
                    hadItemError = true
                    continue
                }

                val timestampEl = item.get("timestamp")
                val timestampMs: Long?
                if (timestampEl == null || timestampEl.isJsonNull) {
                    timestampMs = null
                } else {
                    val parsedTs = parseIsoTimestampMs(timestampEl)
                    if (parsedTs == null) {
                        hadItemError = true
                        continue
                    }
                    timestampMs = parsedTs
                }

                val logIndexEl = item.get("log_index")
                val logIndex: Int?
                if (logIndexEl == null || logIndexEl.isJsonNull) {
                    logIndex = null
                } else {
                    val parsedLogIdx = parseStrictNonNegativeInt(logIndexEl)
                    if (parsedLogIdx == null) {
                        hadItemError = true
                        continue
                    }
                    logIndex = parsedLogIdx
                }

                out.add(
                    BaseHistoryTransfer(
                        txHash = txHash,
                        asset = AssetId.USDC_BASE,
                        amount = AssetAmount(AssetId.USDC_BASE, rawUnits),
                        from = from,
                        to = to,
                        direction = direction,
                        blockNumber = blockNumber,
                        timestampMs = timestampMs,
                        logIndex = logIndex
                    )
                )
            }

            return BaseHistoryResult(
                items = out,
                hadError = hadItemError,
                errorDetail = if (hadItemError) "Skipped malformed USDC transfer entry" else null
            )
        }

        fun parseEthTransfers(
            body: String,
            queriedAddress: String,
            maxItems: Int = DEFAULT_MAX_ITEMS
        ): BaseHistoryResult {
            val queriedChecksummed = Eip55.normalize(queriedAddress)
                ?: return BaseHistoryResult(emptyList(), hadError = true, errorDetail = "Invalid Base address")
            val cap = maxItems.coerceIn(1, MAX_ITEMS_CAP)
            val itemsArray = extractItemsArray(body)
                ?: return BaseHistoryResult(emptyList(), hadError = true, errorDetail = "Invalid Blockscout payload")

            val out = ArrayList<BaseHistoryTransfer>(minOf(itemsArray.size(), cap))
            var hadItemError = false
            val scanLimit = minOf(itemsArray.size(), MAX_RAW_ITEMS_SCANNED)

            for (i in 0 until scanLimit) {
                if (out.size >= cap) break
                val itemEl = itemsArray.get(i)
                if (itemEl == null || !itemEl.isJsonObject) {
                    hadItemError = true
                    continue
                }
                val item = itemEl.asJsonObject

                val statusEl = item.get("status")
                if (statusEl != null && !statusEl.isJsonNull) {
                    if (!statusEl.isJsonPrimitive || !statusEl.asJsonPrimitive.isString) {
                        hadItemError = true
                        continue
                    }
                    if (statusEl.asString != "ok") {
                        continue
                    }
                } else {
                    val resultEl = item.get("result")
                    if (resultEl == null || resultEl.isJsonNull) {
                        hadItemError = true
                        continue
                    }
                    if (!resultEl.isJsonPrimitive || !resultEl.asJsonPrimitive.isString) {
                        hadItemError = true
                        continue
                    }
                    if (resultEl.asString != "success" && resultEl.asString != "ok") {
                        continue
                    }
                }

                val toEl = item.get("to")
                if (toEl == null || toEl.isJsonNull) {
                    continue
                }

                val rawInputEl = item.get("raw_input")
                if (rawInputEl == null || rawInputEl.isJsonNull) {
                    hadItemError = true
                    continue
                }
                if (!rawInputEl.isJsonPrimitive || !rawInputEl.asJsonPrimitive.isString) {
                    hadItemError = true
                    continue
                }
                val normalizedInput = BaseRpcClient.parseStrictHexData(rawInputEl.asString)
                if (normalizedInput == null) {
                    hadItemError = true
                    continue
                }
                if (normalizedInput != "0x") {
                    continue
                }

                val methodEl = item.get("method")
                if (methodEl != null && !methodEl.isJsonNull) {
                    if (!methodEl.isJsonPrimitive || !methodEl.asJsonPrimitive.isString) {
                        hadItemError = true
                        continue
                    }
                    if (methodEl.asString.isNotBlank()) {
                        continue
                    }
                }

                val valueWei = parseStrictUint256Decimal(item.get("value"))
                if (valueWei == null) {
                    hadItemError = true
                    continue
                }
                if (valueWei == BigInteger.ZERO) {
                    continue
                }

                val hashEl = item.get("hash")
                val txHash = if (hashEl != null && hashEl.isJsonPrimitive && hashEl.asJsonPrimitive.isString) {
                    BaseRpcClient.parseStrictHash32(hashEl.asString)
                } else {
                    null
                }
                val from = parseAddressObjectHash(item.get("from"))
                val to = parseAddressObjectHash(toEl)
                if (txHash == null || from == null || to == null) {
                    hadItemError = true
                    continue
                }

                val direction = directionFor(queriedChecksummed, from, to)
                if (direction == null) {
                    hadItemError = true
                    continue
                }

                val blockNumberEl = item.get("block_number")
                if (blockNumberEl == null || blockNumberEl.isJsonNull) {
                    hadItemError = true
                    continue
                }
                val blockNumber = parseStrictUint256Decimal(blockNumberEl)
                if (blockNumber == null) {
                    hadItemError = true
                    continue
                }

                val timestampEl = item.get("timestamp")
                val timestampMs: Long?
                if (timestampEl == null || timestampEl.isJsonNull) {
                    timestampMs = null
                } else {
                    val parsedTs = parseIsoTimestampMs(timestampEl)
                    if (parsedTs == null) {
                        hadItemError = true
                        continue
                    }
                    timestampMs = parsedTs
                }

                val feeEl = item.get("fee")
                val feeWei: BigInteger?
                if (feeEl == null || feeEl.isJsonNull) {
                    feeWei = null
                } else if (!feeEl.isJsonObject) {
                    hadItemError = true
                    continue
                } else {
                    val feeValEl = feeEl.asJsonObject.get("value")
                    if (feeValEl == null || feeValEl.isJsonNull) {
                        feeWei = null
                    } else {
                        val parsedFee = parseStrictUint256Decimal(feeValEl)
                        if (parsedFee == null) {
                            hadItemError = true
                            continue
                        }
                        feeWei = parsedFee
                    }
                }

                val logIndexEl = item.get("log_index")
                val logIndex: Int?
                if (logIndexEl == null || logIndexEl.isJsonNull) {
                    logIndex = null
                } else {
                    val parsedLogIdx = parseStrictNonNegativeInt(logIndexEl)
                    if (parsedLogIdx == null) {
                        hadItemError = true
                        continue
                    }
                    logIndex = parsedLogIdx
                }

                out.add(
                    BaseHistoryTransfer(
                        txHash = txHash,
                        asset = AssetId.ETH_BASE,
                        amount = AssetAmount(AssetId.ETH_BASE, valueWei),
                        from = from,
                        to = to,
                        direction = direction,
                        blockNumber = blockNumber,
                        timestampMs = timestampMs,
                        logIndex = logIndex,
                        feeWei = feeWei
                    )
                )
            }

            return BaseHistoryResult(
                items = out,
                hadError = hadItemError,
                errorDetail = if (hadItemError) "Skipped malformed ETH transfer entry" else null
            )
        }

        private fun extractItemsArray(body: String): JsonArray? {
            if (body.isBlank()) return null
            val root = try {
                val parsed = JsonParser.parseString(body)
                if (!parsed.isJsonObject) return null
                parsed.asJsonObject
            } catch (_: Exception) {
                return null
            }
            val itemsEl = root.get("items") ?: return null
            return if (itemsEl.isJsonArray) itemsEl.asJsonArray else null
        }

        private fun parseTokenContractAddress20(tokenObj: JsonObject): ByteArray? {
            val addrHashEl = tokenObj.get("address_hash")
            val addrEl = tokenObj.get("address")
            val parsedA = if (addrHashEl != null && !addrHashEl.isJsonNull) {
                if (!addrHashEl.isJsonPrimitive || !addrHashEl.asJsonPrimitive.isString) return null
                Eip55.parse(addrHashEl.asString) ?: return null
            } else {
                null
            }
            val parsedB = if (addrEl != null && !addrEl.isJsonNull) {
                if (!addrEl.isJsonPrimitive || !addrEl.asJsonPrimitive.isString) return null
                Eip55.parse(addrEl.asString) ?: return null
            } else {
                null
            }
            if (parsedA != null && parsedB != null && !parsedA.contentEquals(parsedB)) {
                return null
            }
            return parsedA ?: parsedB
        }

        private fun parseTokenTransferTxHash(item: JsonObject): String? {
            val txHashElA = item.get("transaction_hash")
            val txHashElB = item.get("tx_hash")
            val hashA = if (txHashElA != null && !txHashElA.isJsonNull) {
                if (!txHashElA.isJsonPrimitive || !txHashElA.asJsonPrimitive.isString) return null
                BaseRpcClient.parseStrictHash32(txHashElA.asString) ?: return null
            } else {
                null
            }
            val hashB = if (txHashElB != null && !txHashElB.isJsonNull) {
                if (!txHashElB.isJsonPrimitive || !txHashElB.asJsonPrimitive.isString) return null
                BaseRpcClient.parseStrictHash32(txHashElB.asString) ?: return null
            } else {
                null
            }
            if (hashA != null && hashB != null && hashA != hashB) {
                return null
            }
            return hashA ?: hashB
        }

        private fun parseAddressObjectHash(element: JsonElement?): String? {
            if (element == null || !element.isJsonObject) return null
            val hashEl = element.asJsonObject.get("hash") ?: return null
            if (!hashEl.isJsonPrimitive || !hashEl.asJsonPrimitive.isString) return null
            return Eip55.normalize(hashEl.asString)
        }

        private fun directionFor(
            queriedChecksummed: String,
            from: String,
            to: String
        ): BaseHistoryDirection? = when {
            from == queriedChecksummed && to == queriedChecksummed -> BaseHistoryDirection.SELF
            to == queriedChecksummed -> BaseHistoryDirection.INCOMING
            from == queriedChecksummed -> BaseHistoryDirection.OUTGOING
            else -> null
        }

        private fun parseStrictUint256Decimal(element: JsonElement?): BigInteger? {
            if (element == null || !element.isJsonPrimitive) return null
            val primitive = element.asJsonPrimitive
            if (primitive.isBoolean || (!primitive.isString && !primitive.isNumber)) return null
            val raw = primitive.asString
            if (raw.isEmpty() || raw.length > MAX_UINT256_DECIMAL_LENGTH) return null
            if (raw.length > 1 && raw[0] == '0') return null
            for (c in raw) {
                if (c !in '0'..'9') return null
            }
            val value = try {
                BigInteger(raw)
            } catch (_: NumberFormatException) {
                return null
            }
            if (value < BigInteger.ZERO || value > BaseConstants.MAX_UINT256) return null
            return value
        }

        private fun parseStrictNonNegativeInt(element: JsonElement?): Int? {
            val big = parseStrictUint256Decimal(element) ?: return null
            if (big > BigInteger.valueOf(Int.MAX_VALUE.toLong())) return null
            return big.toInt()
        }

        private const val BASE_MAINNET_LAUNCH_MS: Long = 1_685_577_600_000L
        private const val MAX_FUTURE_TIMESTAMP_SLACK_MS: Long = 15L * 60_000L

        private fun parseIsoTimestampMs(element: JsonElement, nowMs: Long = System.currentTimeMillis()): Long? {
            if (!element.isJsonPrimitive || !element.asJsonPrimitive.isString) return null
            val raw = element.asString
            if (raw.isEmpty() || raw.length > 64) return null
            val epochMs = try {
                Instant.parse(raw).toEpochMilli()
            } catch (_: Exception) {
                return null
            }
            if (epochMs < BASE_MAINNET_LAUNCH_MS || epochMs > nowMs + MAX_FUTURE_TIMESTAMP_SLACK_MS) {
                return null
            }
            return epochMs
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
