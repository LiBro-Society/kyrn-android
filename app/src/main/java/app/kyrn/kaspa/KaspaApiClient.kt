package app.kyrn.kaspa

import app.kyrn.feed.ConnectionAdvisor
import app.kyrn.kaspa.core.BalanceResponse
import app.kyrn.kaspa.core.FeeBucket
import app.kyrn.kaspa.core.FeeEstimateResponse
import app.kyrn.kaspa.core.PostTransactionRequest
import app.kyrn.kaspa.core.PostTransactionResponse
import app.kyrn.kaspa.core.RawTransaction
import app.kyrn.kaspa.core.TransactionAcceptanceResponse
import app.kyrn.kaspa.core.TransactionInput
import app.kyrn.kaspa.core.TransactionOutput
import app.kyrn.kaspa.core.TransactionResponse
import app.kyrn.kaspa.core.TransactionsCountResponse
import app.kyrn.kaspa.core.UtxoEntry
import app.kyrn.kaspa.core.UtxoMath
import app.kyrn.net.HttpClientProvider
import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.JsonObject
import com.google.gson.JsonParseException
import com.google.gson.JsonParser
import com.google.gson.annotations.SerializedName
import com.google.gson.reflect.TypeToken
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext
import okhttp3.HttpUrl.Companion.toHttpUrlOrNull
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody
import okhttp3.RequestBody.Companion.toRequestBody
import okhttp3.Response
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.URLEncoder

class TxIdMismatchException(message: String) : IOException(message)

interface KaspaApi {
    suspend fun getBalance(address: String): BalanceResponse
    suspend fun getUtxos(address: String): List<UtxoEntry>
    suspend fun getFeeEstimate(): FeeEstimateResponse
    suspend fun getVirtualDaaScore(): Long?
    suspend fun getTransaction(txId: String): TransactionResponse?
    suspend fun getTransactionOutputs(txId: String): TransactionResponse? = getTransaction(txId)
    suspend fun getTransactionAcceptance(txId: String): TransactionAcceptanceResponse?
    suspend fun getTransactions(address: String, limit: Int = 50): List<TransactionResponse>
    suspend fun getTransactionsCount(address: String): TransactionsCountResponse
    suspend fun postTransaction(transaction: RawTransaction): PostTransactionResponse
}

internal data class BlockDagInfoResponse(
    @SerializedName("virtualDaaScore") val virtualDaaScore: String? = null
)

class OkHttpKaspaApiClient internal constructor(
    baseUrl: String,
    private val clientProvider: () -> OkHttpClient,
    private val trackConnectionAdvisor: Boolean,
    fallbackBaseUrl: String?,
    private val maxResponseBytes: Int
) : KaspaApi {
    constructor(
        baseUrl: String = DEFAULT_BASE_URL,
        clientProvider: () -> OkHttpClient = { HttpClientProvider.httpClient() },
        trackConnectionAdvisor: Boolean = true,
        fallbackBaseUrl: String? = if (baseUrl.trim().trimEnd('/') == DEFAULT_BASE_URL) DEFAULT_FALLBACK_BASE_URL else null
    ) : this(
        baseUrl = validateHttpsBaseUrl(baseUrl, "baseUrl"),
        clientProvider = clientProvider,
        trackConnectionAdvisor = trackConnectionAdvisor,
        fallbackBaseUrl = fallbackBaseUrl?.let { validateHttpsBaseUrl(it, "fallbackBaseUrl") },
        maxResponseBytes = MAX_RESPONSE_BYTES
    )

    private val base = baseUrl.trim().trimEnd('/')
    private val fallbackBase: String? = fallbackBaseUrl
        ?.trim()
        ?.trimEnd('/')
        ?.takeIf { it.isNotEmpty() && it != base }

    private val clientLock = Any()

    @Volatile
    private var cachedClient: Pair<OkHttpClient, OkHttpClient>? = null

    init {
        require(base.isNotEmpty()) { "baseUrl must not be blank" }
        require(maxResponseBytes > 0) { "maxResponseBytes must be positive" }
    }

    private val gson: Gson = GsonBuilder()
        .registerTypeAdapterFactory(UtxoMath.RestUtxoGuard)
        .create()

    private val utxoListType = object : TypeToken<List<UtxoEntry>>() {}.type
    private val txListType = object : TypeToken<List<TransactionResponse>>() {}.type

    @Suppress("USELESS_CAST", "SENSELESS_COMPARISON")
    override suspend fun getBalance(address: String): BalanceResponse =
        getJson("/addresses/${enc(address)}/balance") { body ->
            parseJson("getBalance") {
                val obj = parseJsonObject(body, "getBalance")
                val balEl = obj.get("balance")
                if (balEl == null || !balEl.isJsonPrimitive || !balEl.asJsonPrimitive.isNumber) {
                    throw IOException("Missing or invalid balance in getBalance")
                }
                val parsed = gson.fromJson(obj, BalanceResponse::class.java)
                    ?: throw IOException("Empty balance response")
                val addr = (parsed.address as String?)?.trim()
                if (addr.isNullOrEmpty() || parsed.balance < 0L) {
                    throw IOException("Invalid balance response")
                }
                parsed
            }
        }

    override suspend fun getUtxos(address: String): List<UtxoEntry> =
        getJson("/addresses/${enc(address)}/utxos") { body ->
            parseJson("getUtxos") {
                val el = JsonParser.parseString(body)
                if (el == null || !el.isJsonArray) {
                    throw IOException("Expected JSON array in getUtxos")
                }
                gson.fromJson<List<UtxoEntry>>(body, utxoListType)
            }
        }

    @Suppress("USELESS_CAST", "SENSELESS_COMPARISON", "UNCHECKED_CAST")
    override suspend fun getFeeEstimate(): FeeEstimateResponse =
        getJson("/info/fee-estimate") { body ->
            parseJson("getFeeEstimate") {
                val obj = parseJsonObject(body, "getFeeEstimate")
                val parsed = gson.fromJson(obj, FeeEstimateResponse::class.java)
                    ?: throw IOException("Empty fee estimate response")
                val priority = parsed.priorityBucket as FeeBucket?
                val normal = parsed.normalBuckets as List<FeeBucket?>?
                val low = parsed.lowBuckets as List<FeeBucket?>?
                if (priority == null || !priority.feerate.isFinite() || priority.feerate < 0.0 ||
                    normal == null || normal.any { it == null || !it.feerate.isFinite() } ||
                    low == null || low.any { it == null || !it.feerate.isFinite() }
                ) {
                    throw IOException("Invalid fee estimate response")
                }
                parsed
            }
        }

    override suspend fun getVirtualDaaScore(): Long? = try {
        getJson("/info/blockdag") { body ->
            parseJson("getVirtualDaaScore") {
                val obj = parseJsonObject(body, "getVirtualDaaScore")
                val parsed = gson.fromJson(obj, BlockDagInfoResponse::class.java)
                    ?: throw IOException("Empty blockdag response")
                val score = parsed.virtualDaaScore?.trim()?.toLongOrNull()
                if (score == null || score < 0L) {
                    throw IOException("Missing or invalid virtualDaaScore in blockdag response")
                }
                score
            }
        }
    } catch (_: KaspaHttpException) {
        null
    }

    @Suppress("USELESS_CAST", "SENSELESS_COMPARISON")
    override suspend fun getTransaction(txId: String): TransactionResponse? {
        requireValidTxId(txId)
        val expected = txId.trim().lowercase()
        return getJsonNullable("/transactions/$expected?inputs=true&resolve_previous_outpoints=light") { body ->
            parseJson("getTransaction") {
                val obj = parseJsonObject(body, "getTransaction")
                val parsed = gson.fromJson(obj, TransactionResponse::class.java)
                val returnedId = (parsed?.transactionId as String?)?.trim()
                if (parsed == null || returnedId.isNullOrEmpty() || !returnedId.equals(expected, ignoreCase = true)) {
                    throw TxIdMismatchException("Transaction ID mismatch from server")
                }
                validateTransactionResponse(parsed, "getTransaction")
            }
        }
    }

    @Suppress("USELESS_CAST", "SENSELESS_COMPARISON")
    override suspend fun getTransactionOutputs(txId: String): TransactionResponse? {
        requireValidTxId(txId)
        val expected = txId.trim().lowercase()
        return getJsonNullable("/transactions/$expected?inputs=false&outputs=true&resolve_previous_outpoints=no") { body ->
            parseJson("getTransactionOutputs") {
                val obj = parseJsonObject(body, "getTransactionOutputs")
                val parsed = gson.fromJson(obj, TransactionResponse::class.java)
                val returnedId = (parsed?.transactionId as String?)?.trim()
                if (parsed == null || returnedId.isNullOrEmpty() || !returnedId.equals(expected, ignoreCase = true)) {
                    throw TxIdMismatchException("Transaction ID mismatch from server")
                }
                validateTransactionResponse(parsed, "getTransactionOutputs")
            }
        }
    }

    override suspend fun getTransactionAcceptance(txId: String): TransactionAcceptanceResponse? {
        requireValidTxId(txId)
        val expected = txId.trim().lowercase()
        return getJsonNullable("/transactions/$expected?inputs=false&outputs=false&resolve_previous_outpoints=no") { body ->
            parseJson("getTransactionAcceptance") {
                val obj = parseJsonObject(body, "getTransactionAcceptance")
                val parsed = gson.fromJson(obj, TransactionAcceptanceResponse::class.java)
                val returnedId = parsed?.transactionId?.trim()
                if (parsed == null || returnedId.isNullOrEmpty() || !returnedId.equals(expected, ignoreCase = true)) {
                    throw TxIdMismatchException("Transaction ID mismatch from server")
                }
                parsed
            }
        }
    }

    @Suppress("UNCHECKED_CAST")
    override suspend fun getTransactions(address: String, limit: Int): List<TransactionResponse> =
        getJson("/addresses/${enc(address)}/full-transactions?limit=$limit&offset=0&resolve_previous_outpoints=light") { body ->
            parseJson("getTransactions") {
                val el = JsonParser.parseString(body)
                if (el == null || !el.isJsonArray) {
                    throw IOException("Expected JSON array in getTransactions")
                }
                val parsed = gson.fromJson<List<TransactionResponse?>>(body, txListType)
                    ?: throw IOException("Empty transactions response")
                val validated = ArrayList<TransactionResponse>(parsed.size)
                for (tx in parsed) {
                    if (tx == null) {
                        throw IOException("Null transaction element in getTransactions")
                    }
                    validated.add(validateTransactionResponse(tx, "getTransactions"))
                }
                validated
            }
        }

    override suspend fun getTransactionsCount(address: String): TransactionsCountResponse =
        getJson("/addresses/${enc(address)}/transactions-count") { body ->
            parseJson("getTransactionsCount") {
                val obj = parseJsonObject(body, "getTransactionsCount")
                val totalEl = obj.get("total")
                if (totalEl == null || !totalEl.isJsonPrimitive || !totalEl.asJsonPrimitive.isNumber) {
                    throw IOException("Missing or invalid total in getTransactionsCount")
                }
                val parsed = gson.fromJson(obj, TransactionsCountResponse::class.java)
                    ?: throw IOException("Empty transactions-count response")
                if (parsed.total < 0) {
                    throw IOException("Negative total in getTransactionsCount")
                }
                parsed
            }
        }

    @Suppress("USELESS_CAST", "SENSELESS_COMPARISON")
    override suspend fun postTransaction(transaction: RawTransaction): PostTransactionResponse {
        val json = gson.toJson(PostTransactionRequest(transaction))
        val body = json.toRequestBody(JSON_MEDIA_TYPE)
        val respBody = executeWithFallback(
            pathAndQuery = "/transactions",
            postBody = body,
            allow404Null = false
        )!!
        return parseJson("postTransaction") {
            val obj = parseJsonObject(respBody, "postTransaction")
            val parsed = gson.fromJson(obj, PostTransactionResponse::class.java)
                ?: throw IOException("Empty postTransaction response")
            val returnedId = (parsed.transactionId as String?)?.trim()
            if (returnedId == null || !isValidTxId(returnedId)) {
                throw IOException("Missing or invalid transactionId in postTransaction response")
            }
            parsed
        }
    }

    private inline fun <T> parseJson(context: String, block: () -> T?): T {
        val parsed = try {
            block()
        } catch (e: TxIdMismatchException) {
            throw e
        } catch (e: IOException) {
            throw e
        } catch (e: JsonParseException) {
            throw IOException("Invalid JSON in $context", e)
        } catch (e: IllegalStateException) {
            throw IOException("Malformed JSON in $context", e)
        }
        return parsed ?: throw IOException("Empty or null JSON in $context")
    }

    private fun parseJsonObject(body: String, context: String): JsonObject {
        if (body.isBlank()) throw IOException("Empty response body in $context")
        val el = JsonParser.parseString(body)
        if (el == null || !el.isJsonObject) {
            throw IOException("Expected JSON object in $context")
        }
        return el.asJsonObject
    }

    @Suppress("USELESS_CAST", "SENSELESS_COMPARISON", "UNCHECKED_CAST")
    private fun validateTransactionResponse(
        tx: TransactionResponse,
        context: String
    ): TransactionResponse {
        val id = (tx.transactionId as String?)?.trim()
        if (id.isNullOrEmpty()) {
            throw IOException("Missing transaction_id in $context")
        }
        val outputs = tx.outputs as List<TransactionOutput?>?
            ?: throw IOException("Missing outputs in $context")
        for (o in outputs) {
            if (o == null || (o.scriptPublicKey as String?) == null) {
                throw IOException("Malformed transaction output in $context")
            }
        }
        val inputs = tx.inputsOrNull as List<TransactionInput?>?
        if (inputs != null) {
            for (inp in inputs) {
                if (inp == null || (inp.previousOutpointHash as String?) == null) {
                    throw IOException("Malformed transaction input in $context")
                }
            }
        }
        return tx
    }

    private suspend fun <T> getJson(pathAndQuery: String, parse: (String) -> T): T {
        val body = executeWithFallback(pathAndQuery = pathAndQuery, postBody = null, allow404Null = false)!!
        return parse(body)
    }

    private suspend fun <T> getJsonNullable(pathAndQuery: String, parse: (String) -> T): T? {
        val body = executeWithFallback(pathAndQuery = pathAndQuery, postBody = null, allow404Null = true) ?: return null
        return parse(body)
    }

    private sealed class SingleOutcome {
        data class Success(val body: String) : SingleOutcome()
        data object NotFoundNull : SingleOutcome()
        data class HttpError(val error: KaspaHttpException, val shouldFallback: Boolean) : SingleOutcome()
        data class TransportError(val error: Exception) : SingleOutcome()
    }

    private fun httpClient(): OkHttpClient {
        val baseClient = clientProvider()
        val cached = cachedClient
        if (cached != null && cached.first === baseClient) return cached.second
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
                    .build()
                cachedClient = b to derived
                derived
            }
        }
    }

    private fun executeSingle(
        client: OkHttpClient,
        url: String,
        postBody: RequestBody?,
        allow404Null: Boolean
    ): SingleOutcome {
        val reqBuilder = Request.Builder().url(url)
        val request = if (postBody != null) reqBuilder.post(postBody).build() else reqBuilder.get().build()
        return try {
            client.newCall(request).execute().use { resp ->
                val raw = readBoundedUtf8(resp, maxResponseBytes)
                    ?: throw IOException("Response exceeded $maxResponseBytes bytes")
                if (resp.isSuccessful) {
                    return SingleOutcome.Success(raw)
                }
                if (allow404Null && resp.code == 404) {
                    return SingleOutcome.NotFoundNull
                }
                val errMsg = extractErrorMessage(raw, resp.message)
                val httpErr = KaspaHttpException(resp.code, errMsg, raw.take(MAX_ERROR_RAW_BODY_CHARS))
                val retryable = resp.code >= 500 || resp.code == 429 || resp.code == 403
                SingleOutcome.HttpError(httpErr, shouldFallback = retryable)
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            SingleOutcome.TransportError(e)
        }
    }

    private fun shouldFallbackForPrimary(outcome: SingleOutcome, isPost: Boolean): Boolean = when (outcome) {
        is SingleOutcome.Success, SingleOutcome.NotFoundNull -> false
        is SingleOutcome.HttpError -> if (isPost) {
            outcome.error.code == 403 || outcome.error.code == 429 || outcome.error.code == 503
        } else {
            outcome.shouldFallback
        }
        is SingleOutcome.TransportError -> if (isPost) {
            SubmitConfirmation.neverConnected(outcome.error)
        } else {
            true
        }
    }

    private suspend fun executeWithFallback(
        pathAndQuery: String,
        postBody: RequestBody?,
        allow404Null: Boolean
    ): String? {
        val outcome = withContext(Dispatchers.IO) {
            val startedAt = System.currentTimeMillis()
            if (trackConnectionAdvisor) {
                ConnectionAdvisor.onWaitStarted(ConnectionAdvisor.Lane.WALLET, nowMs = startedAt)
            }
            try {
                val primaryOutcome = executeSingle(httpClient(), "$base$pathAndQuery", postBody, allow404Null)
                val isPost = postBody != null
                val finalOutcome = if (fallbackBase != null && shouldFallbackForPrimary(primaryOutcome, isPost)) {
                    currentCoroutineContext().ensureActive()
                    val primaryError: Exception? = when (primaryOutcome) {
                        is SingleOutcome.HttpError -> primaryOutcome.error
                        is SingleOutcome.TransportError -> primaryOutcome.error
                        else -> null
                    }
                    val fallbackOutcome = executeSingle(httpClient(), "$fallbackBase$pathAndQuery", postBody, allow404Null)
                    if (primaryError != null) {
                        when (fallbackOutcome) {
                            is SingleOutcome.HttpError -> {
                                if (fallbackOutcome.error !== primaryError) {
                                    fallbackOutcome.error.addSuppressed(primaryError)
                                }
                            }
                            is SingleOutcome.TransportError -> {
                                if (fallbackOutcome.error !== primaryError) {
                                    fallbackOutcome.error.addSuppressed(primaryError)
                                }
                            }
                            else -> Unit
                        }
                    }
                    fallbackOutcome
                } else {
                    primaryOutcome
                }
                when (finalOutcome) {
                    is SingleOutcome.Success, SingleOutcome.NotFoundNull -> {
                        if (trackConnectionAdvisor) {
                            ConnectionAdvisor.recordSuccess(ConnectionAdvisor.Lane.WALLET)
                        }
                    }
                    is SingleOutcome.HttpError -> {
                        currentCoroutineContext().ensureActive()
                        val code = finalOutcome.error.code
                        val isReachabilityHttp = finalOutcome.shouldFallback || code in 300..399
                        if (isReachabilityHttp && trackConnectionAdvisor) {
                            ConnectionAdvisor.recordFailure(
                                lane = ConnectionAdvisor.Lane.WALLET,
                                nowMs = System.currentTimeMillis()
                            )
                        }
                    }
                    is SingleOutcome.TransportError -> {
                        currentCoroutineContext().ensureActive()
                        if (trackConnectionAdvisor) {
                            ConnectionAdvisor.recordFailure(
                                lane = ConnectionAdvisor.Lane.WALLET,
                                nowMs = System.currentTimeMillis()
                            )
                        }
                    }
                }
                finalOutcome
            } catch (e: CancellationException) {
                throw e
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                if (trackConnectionAdvisor) {
                    ConnectionAdvisor.recordFailure(
                        lane = ConnectionAdvisor.Lane.WALLET,
                        nowMs = System.currentTimeMillis()
                    )
                }
                SingleOutcome.TransportError(e)
            } finally {
                if (trackConnectionAdvisor) {
                    ConnectionAdvisor.onWindowEnded(ConnectionAdvisor.Lane.WALLET)
                }
            }
        }
        return when (outcome) {
            is SingleOutcome.Success -> outcome.body
            SingleOutcome.NotFoundNull -> null
            is SingleOutcome.HttpError -> throw outcome.error
            is SingleOutcome.TransportError -> throw outcome.error
        }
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

    private fun extractErrorMessage(body: String, fallback: String): String {
        if (body.isBlank()) return fallback.ifBlank { "HTTP error" }.take(MAX_ERROR_MESSAGE_CHARS)
        val extracted = try {
            val parsed = JsonParser.parseString(body)
            if (parsed.isJsonObject) {
                val obj = parsed.asJsonObject
                extractJsonString(obj, "detail")
                    ?: extractJsonString(obj, "error")
                    ?: extractJsonString(obj, "message")
                    ?: body
            } else {
                body
            }
        } catch (_: Exception) {
            body
        }
        return extracted.ifBlank { fallback.ifBlank { "HTTP error" } }.take(MAX_ERROR_MESSAGE_CHARS)
    }

    private fun extractJsonString(obj: JsonObject, key: String): String? {
        val el = obj.get(key) ?: return null
        if (!el.isJsonPrimitive) return null
        val prim = el.asJsonPrimitive
        return if (prim.isString) prim.asString.takeIf { it.isNotBlank() } else null
    }

    private fun enc(segment: String): String = URLEncoder.encode(segment, "UTF-8")

    private fun isValidTxId(txId: String): Boolean {
        val clean = txId.trim().lowercase()
        return clean.length == 64 && clean.all { it in '0'..'9' || it in 'a'..'f' }
    }

    private fun requireValidTxId(txId: String) {
        require(isValidTxId(txId)) { "Invalid transaction id" }
    }

    companion object {
        const val DEFAULT_BASE_URL = "https://api.kaspa.org"
        const val DEFAULT_FALLBACK_BASE_URL = "https://kaspa-api.kyrn.app"
        const val MAX_RESPONSE_BYTES: Int = 4 * 1024 * 1024
        private const val MAX_ERROR_MESSAGE_CHARS: Int = 300
        private const val MAX_ERROR_RAW_BODY_CHARS: Int = 1024
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()

        private fun validateHttpsBaseUrl(url: String, paramName: String): String {
            val trimmed = url.trim().trimEnd('/')
            require(trimmed.isNotEmpty() && trimmed.none { it.isWhitespace() || it.code < 0x20 || it.code == 0x7f }) {
                "$paramName must be a valid https:// URL"
            }
            val parsed = trimmed.toHttpUrlOrNull()
                ?: throw IllegalArgumentException("$paramName must be a valid https:// URL")
            require(parsed.scheme == "https" && parsed.host.isNotBlank()) {
                "$paramName must use https://"
            }
            require(parsed.username.isEmpty() && parsed.password.isEmpty()) {
                "$paramName must not contain credentials"
            }
            require(parsed.encodedQuery == null && parsed.encodedFragment == null) {
                "$paramName must not contain query or fragment"
            }
            return trimmed
        }
    }
}
