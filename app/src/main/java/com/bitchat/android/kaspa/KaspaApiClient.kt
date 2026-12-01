package com.bitchat.android.kaspa

import com.bitchat.android.feed.ConnectionAdvisor
import com.bitchat.android.kaspa.core.BalanceResponse
import com.bitchat.android.kaspa.core.FeeEstimateResponse
import com.bitchat.android.kaspa.core.PostTransactionRequest
import com.bitchat.android.kaspa.core.PostTransactionResponse
import com.bitchat.android.kaspa.core.RawTransaction
import com.bitchat.android.kaspa.core.TransactionAcceptanceResponse
import com.bitchat.android.kaspa.core.TransactionResponse
import com.bitchat.android.kaspa.core.TransactionsCountResponse
import com.bitchat.android.kaspa.core.UtxoEntry
import com.bitchat.android.kaspa.core.UtxoMath
import com.bitchat.android.net.OkHttpProvider
import com.google.gson.Gson
import com.google.gson.GsonBuilder
import com.google.gson.JsonParser
import com.google.gson.annotations.SerializedName
import com.google.gson.reflect.TypeToken
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Request
import okhttp3.RequestBody.Companion.toRequestBody
import java.io.IOException
import java.net.URLEncoder

/**
 * Thrown when the REST server returns a transaction payload whose `transaction_id`
 * is missing or does not match the requested transaction ID.
 */
class TxIdMismatchException(message: String) : IOException(message)

/**
 * REST client interface for `https://api.kaspa.org`.
 */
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

/**
 * OkHttp + Gson client for `api.kaspa.org`, automatically routed over Tor when
 * `OkHttpProvider` is using the Arti SOCKS proxy, and feeding `ConnectionAdvisor.Lane.WALLET`.
 */
class OkHttpKaspaApiClient(
    baseUrl: String = DEFAULT_BASE_URL,
    private val clientProvider: () -> OkHttpClient = { OkHttpProvider.httpClient() },
    private val trackConnectionAdvisor: Boolean = true
) : KaspaApi {

    private val base = baseUrl.trimEnd('/')

    private val gson: Gson = GsonBuilder()
        .registerTypeAdapterFactory(UtxoMath.RestUtxoGuard)
        .create()

    private val utxoListType = object : TypeToken<List<UtxoEntry>>() {}.type
    private val txListType = object : TypeToken<List<TransactionResponse>>() {}.type

    override suspend fun getBalance(address: String): BalanceResponse =
        getJson("$base/addresses/${enc(address)}/balance") { body ->
            gson.fromJson(body, BalanceResponse::class.java)
        }

    override suspend fun getUtxos(address: String): List<UtxoEntry> =
        getJson("$base/addresses/${enc(address)}/utxos") { body ->
            gson.fromJson(body, utxoListType)
        }

    override suspend fun getFeeEstimate(): FeeEstimateResponse =
        getJson("$base/info/fee-estimate") { body ->
            gson.fromJson(body, FeeEstimateResponse::class.java)
        }

    override suspend fun getVirtualDaaScore(): Long? = try {
        getJson("$base/info/blockdag") { body ->
            gson.fromJson(body, BlockDagInfoResponse::class.java).virtualDaaScore?.toLongOrNull()
        }
    } catch (_: KaspaHttpException) {
        null
    }

    @Suppress("USELESS_CAST")
    override suspend fun getTransaction(txId: String): TransactionResponse? {
        requireValidTxId(txId)
        val expected = txId.trim().lowercase()
        return getJsonNullable("$base/transactions/$expected?inputs=true&resolve_previous_outpoints=light") { body ->
            val parsed = gson.fromJson(body, TransactionResponse::class.java)
            val returnedId = (parsed?.transactionId as String?)?.trim()
            if (parsed == null || returnedId.isNullOrEmpty() || !returnedId.equals(expected, ignoreCase = true)) {
                throw TxIdMismatchException("Transaction ID mismatch from server")
            }
            parsed
        }
    }

    @Suppress("USELESS_CAST")
    override suspend fun getTransactionOutputs(txId: String): TransactionResponse? {
        requireValidTxId(txId)
        val expected = txId.trim().lowercase()
        return getJsonNullable("$base/transactions/$expected?inputs=false&outputs=true&resolve_previous_outpoints=no") { body ->
            val parsed = gson.fromJson(body, TransactionResponse::class.java)
            val returnedId = (parsed?.transactionId as String?)?.trim()
            if (parsed == null || returnedId.isNullOrEmpty() || !returnedId.equals(expected, ignoreCase = true)) {
                throw TxIdMismatchException("Transaction ID mismatch from server")
            }
            parsed
        }
    }

    override suspend fun getTransactionAcceptance(txId: String): TransactionAcceptanceResponse? {
        requireValidTxId(txId)
        val expected = txId.trim().lowercase()
        return getJsonNullable("$base/transactions/$expected?inputs=false&outputs=false&resolve_previous_outpoints=no") { body ->
            val parsed = gson.fromJson(body, TransactionAcceptanceResponse::class.java)
            val returnedId = parsed?.transactionId?.trim()
            if (parsed == null || returnedId.isNullOrEmpty() || !returnedId.equals(expected, ignoreCase = true)) {
                throw TxIdMismatchException("Transaction ID mismatch from server")
            }
            parsed
        }
    }

    override suspend fun getTransactions(address: String, limit: Int): List<TransactionResponse> =
        getJson("$base/addresses/${enc(address)}/full-transactions?limit=$limit&offset=0&resolve_previous_outpoints=light") { body ->
            gson.fromJson(body, txListType)
        }

    override suspend fun getTransactionsCount(address: String): TransactionsCountResponse =
        getJson("$base/addresses/${enc(address)}/transactions-count") { body ->
            gson.fromJson(body, TransactionsCountResponse::class.java)
        }

    override suspend fun postTransaction(transaction: RawTransaction): PostTransactionResponse {
        val json = gson.toJson(PostTransactionRequest(transaction))
        val body = json.toRequestBody(JSON_MEDIA_TYPE)
        val request = Request.Builder()
            .url("$base/transactions")
            .post(body)
            .build()
        val respBody = execute(request, allow404Null = false)!!
        return gson.fromJson(respBody, PostTransactionResponse::class.java)
    }

    private suspend fun <T> getJson(url: String, parse: (String) -> T): T {
        val body = execute(Request.Builder().url(url).get().build(), allow404Null = false)!!
        return parse(body)
    }

    private suspend fun <T> getJsonNullable(url: String, parse: (String) -> T): T? {
        val body = execute(Request.Builder().url(url).get().build(), allow404Null = true) ?: return null
        return parse(body)
    }

    private suspend fun execute(request: Request, allow404Null: Boolean): String? = withContext(Dispatchers.IO) {
        val client = clientProvider()
        val startedAt = System.currentTimeMillis()
        if (trackConnectionAdvisor) {
            ConnectionAdvisor.onWaitStarted(ConnectionAdvisor.Lane.WALLET, nowMs = startedAt)
        }
        try {
            client.newCall(request).execute().use { resp ->
                val raw = resp.body.string()
                if (resp.isSuccessful) {
                    if (trackConnectionAdvisor) {
                        ConnectionAdvisor.recordSuccess(ConnectionAdvisor.Lane.WALLET)
                    }
                    return@withContext raw
                }
                if (allow404Null && resp.code == 404) {
                    if (trackConnectionAdvisor) {
                        ConnectionAdvisor.recordSuccess(ConnectionAdvisor.Lane.WALLET)
                    }
                    return@withContext null
                }
                val errMsg = extractErrorMessage(raw, resp.message)
                val httpErr = KaspaHttpException(resp.code, errMsg, raw)
                if (resp.code >= 500 && trackConnectionAdvisor) {
                    ConnectionAdvisor.recordFailure(
                        lane = ConnectionAdvisor.Lane.WALLET,
                        nowMs = System.currentTimeMillis()
                    )
                }
                throw httpErr
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: KaspaHttpException) {
            throw e
        } catch (e: Exception) {
            if (trackConnectionAdvisor) {
                ConnectionAdvisor.recordFailure(
                    lane = ConnectionAdvisor.Lane.WALLET,
                    nowMs = System.currentTimeMillis()
                )
            }
            throw e
        } finally {
            if (trackConnectionAdvisor) {
                ConnectionAdvisor.onWindowEnded(ConnectionAdvisor.Lane.WALLET)
            }
        }
    }

    private fun extractErrorMessage(body: String, fallback: String): String {
        if (body.isBlank()) return fallback.ifBlank { "HTTP error" }
        return try {
            val obj = JsonParser.parseString(body).asJsonObject
            obj.get("detail")?.asString
                ?: obj.get("error")?.asString
                ?: obj.get("message")?.asString
                ?: body.take(300)
        } catch (_: Exception) {
            body.take(300)
        }
    }

    private fun enc(segment: String): String = URLEncoder.encode(segment, "UTF-8")

    private fun requireValidTxId(txId: String) {
        val clean = txId.trim().lowercase()
        require(clean.length == 64 && clean.all { it in '0'..'9' || it in 'a'..'f' }) {
            "Invalid transaction id"
        }
    }

    companion object {
        const val DEFAULT_BASE_URL = "https://api.kaspa.org"
        private val JSON_MEDIA_TYPE = "application/json; charset=utf-8".toMediaType()
    }
}
