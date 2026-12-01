package com.bitchat.android.kaspa

import com.bitchat.android.kaspa.core.KaspaAddress
import com.bitchat.android.kaspa.core.KaspaUnit
import com.bitchat.android.kaspa.core.Schnorr
import com.bitchat.android.net.OkHttpProvider
import com.bitchat.android.nostr.hexToByteArray
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser
import com.google.gson.JsonPrimitive
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import okhttp3.OkHttpClient
import okhttp3.Request
import java.io.ByteArrayOutputStream
import java.io.IOException
import java.net.URLEncoder
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * Signed, non-custodial attestation from a pinned relay witness that a Kaspa mainnet transaction
 * was accepted with [blueScore] > 0 and paid [amountSompi] to [address].
 */
data class KaspaWitnessReceipt(
    val version: Int,
    val txId: String,
    val address: String,
    val amountSompi: Long,
    val blueScore: Long,
    val witnessPubkey: String,
    val sig: String
)

/**
 * Configuration for one pinned Kaspa relay witness endpoint.
 */
data class KaspaWitnessEndpoint(
    val id: String,
    val baseUrl: String,
    val pubkeyHex: String
) {
    val normalizedBaseUrl: String = baseUrl.trim().trimEnd('/')

    init {
        require(id.isNotBlank()) { "Witness id must not be blank" }
        require(normalizedBaseUrl.startsWith("https://") && normalizedBaseUrl.length > "https://".length) {
            "Witness URL must use https://"
        }
        require(KaspaWitnessReceiptCodec.isLowerHex64(pubkeyHex)) {
            "Witness pubkey must be 64-char lowercase hex"
        }
    }
}

/**
 * M-of-N pinned witness quorum policy. Starts as 1-of-1 with Kyrn's primary relay witness and
 * scales cleanly to multi-operator 2-of-3 / 3-of-5 quorums without changing receipt verification.
 */
data class KaspaWitnessPolicy(
    val requiredQuorum: Int,
    val witnesses: List<KaspaWitnessEndpoint>
) {
    val pinnedPubkeys: Set<String> = witnesses.mapTo(LinkedHashSet()) { it.pubkeyHex }

    init {
        require(witnesses.isNotEmpty()) { "At least one pinned witness is required" }
        require(pinnedPubkeys.size == witnesses.size) { "Pinned witness pubkeys must be distinct" }
        require(requiredQuorum in 1..pinnedPubkeys.size) {
            "requiredQuorum ($requiredQuorum) must be in 1..${pinnedPubkeys.size}"
        }
    }

    companion object {
        const val PRIMARY_WITNESS_ID = "kyrn-primary"
        const val PRIMARY_WITNESS_URL = "https://kyrn-relay-756959197711.us-east1.run.app"
        const val PRIMARY_WITNESS_PUBKEY =
            "eb628028e182c6ab702d9c3ff0012263fa8721e7c5c448be447ae17fa42168fe"

        val DEFAULT = KaspaWitnessPolicy(
            requiredQuorum = 1,
            witnesses = listOf(
                KaspaWitnessEndpoint(
                    id = PRIMARY_WITNESS_ID,
                    baseUrl = PRIMARY_WITNESS_URL,
                    pubkeyHex = PRIMARY_WITNESS_PUBKEY
                )
            )
        )
    }
}

/**
 * Result of a successful offline M-of-N BIP-340 Schnorr witness quorum check.
 */
data class VerifiedWitnessQuorum(
    val verifiedAmountSompi: Long,
    val verifiedWitnessPubkeys: Set<String>,
    val minBlueScore: Long
)

/**
 * Strict, fail-closed canonical digest and JSON codec for [KaspaWitnessReceipt].
 * Rejects malformed types, non-integer numbers, uppercase non-canonical hex/addresses, and
 * oversized payloads.
 */
object KaspaWitnessReceiptCodec {
    const val SUPPORTED_VERSION = 1
    const val CANONICAL_PREFIX = "kyrn-kaspa-receipt"
    const val MAX_RECEIPTS_PER_PAYMENT = 10
    const val MAX_SINGLE_RECEIPT_BYTES = 2_048
    const val MAX_RECEIPTS_TAG_BYTES = 4_096

    private val HEX64 = Regex("^[0-9a-f]{64}$")
    private val HEX128 = Regex("^[0-9a-f]{128}$")
    private val UNSIGNED_INT = Regex("^(0|[1-9][0-9]*)$")

    fun isLowerHex64(value: String): Boolean = HEX64.matches(value)
    fun isLowerHex128(value: String): Boolean = HEX128.matches(value)

    /**
     * Exact UTF-8 message whose SHA-256 digest is signed with BIP-340 Schnorr by the witness key:
     * `kyrn-kaspa-receipt|v1|<txId>|<address>|<amountSompi>|<blueScore>|<witnessPubkey>`
     */
    fun canonicalMessage(
        txId: String,
        address: String,
        amountSompi: Long,
        blueScore: Long,
        witnessPubkey: String
    ): String = "$CANONICAL_PREFIX|v$SUPPORTED_VERSION|$txId|$address|$amountSompi|$blueScore|$witnessPubkey"

    fun canonicalDigest(receipt: KaspaWitnessReceipt): ByteArray {
        val msg = canonicalMessage(
            txId = receipt.txId,
            address = receipt.address,
            amountSompi = receipt.amountSompi,
            blueScore = receipt.blueScore,
            witnessPubkey = receipt.witnessPubkey
        )
        return MessageDigest.getInstance("SHA-256").digest(msg.toByteArray(Charsets.UTF_8))
    }

    fun parseReceiptJson(rawJson: String): KaspaWitnessReceipt? {
        if (rawJson.isBlank()) return null
        if (rawJson.length > MAX_SINGLE_RECEIPT_BYTES ||
            rawJson.toByteArray(Charsets.UTF_8).size > MAX_SINGLE_RECEIPT_BYTES
        ) {
            return null
        }
        val element = runCatching { JsonParser.parseString(rawJson) }.getOrNull() ?: return null
        if (!element.isJsonObject) return null
        return parseReceiptObject(element.asJsonObject)
    }

    fun parseReceiptsTagJson(rawJson: String): List<KaspaWitnessReceipt> {
        if (rawJson.isBlank()) return emptyList()
        if (rawJson.length > MAX_RECEIPTS_TAG_BYTES ||
            rawJson.toByteArray(Charsets.UTF_8).size > MAX_RECEIPTS_TAG_BYTES
        ) {
            return emptyList()
        }
        val element = runCatching { JsonParser.parseString(rawJson) }.getOrNull() ?: return emptyList()
        if (!element.isJsonArray) return emptyList()
        val arr = element.asJsonArray
        if (arr.size() == 0) return emptyList()
        val limit = minOf(arr.size(), MAX_RECEIPTS_PER_PAYMENT)
        val out = ArrayList<KaspaWitnessReceipt>(limit)
        for (i in 0 until limit) {
            val item = arr[i]
            if (item != null && item.isJsonObject) {
                parseReceiptObject(item.asJsonObject)?.let { out.add(it) }
            }
        }
        return out
    }

    fun encodeReceiptsTagJson(receipts: List<KaspaWitnessReceipt>): String? {
        if (receipts.isEmpty()) return null
        val arr = JsonArray()
        for (receipt in receipts.take(MAX_RECEIPTS_PER_PAYMENT)) {
            if (!isStructurallyValid(receipt)) continue
            val obj = JsonObject().apply {
                addProperty("version", receipt.version)
                addProperty("tx_id", receipt.txId)
                addProperty("address", receipt.address)
                addProperty("amount_sompi", receipt.amountSompi)
                addProperty("blue_score", receipt.blueScore)
                addProperty("witness_pubkey", receipt.witnessPubkey)
                addProperty("sig", receipt.sig)
            }
            arr.add(obj)
        }
        if (arr.size() == 0) return null
        val encoded = arr.toString()
        if (encoded.toByteArray(Charsets.UTF_8).size > MAX_RECEIPTS_TAG_BYTES) return null
        return encoded
    }

    fun isStructurallyValid(receipt: KaspaWitnessReceipt): Boolean {
        if (receipt.version != SUPPORTED_VERSION) return false
        if (!isLowerHex64(receipt.txId)) return false
        if (receipt.address != receipt.address.lowercase() || !KaspaAddress.isValid(receipt.address)) return false
        if (receipt.amountSompi !in 1L..KaspaUnit.MAX_TYPED_SOMPI) return false
        if (receipt.blueScore <= 0L) return false
        if (!isLowerHex64(receipt.witnessPubkey)) return false
        if (!isLowerHex128(receipt.sig)) return false
        return true
    }

    private fun parseReceiptObject(obj: JsonObject): KaspaWitnessReceipt? {
        val version = strictLongField(obj, "version") ?: return null
        if (version != SUPPORTED_VERSION.toLong()) return null
        val txId = strictStringField(obj, "tx_id") ?: return null
        val address = strictStringField(obj, "address") ?: return null
        val amountSompi = strictLongField(obj, "amount_sompi") ?: return null
        val blueScore = strictLongField(obj, "blue_score") ?: return null
        val witnessPubkey = strictStringField(obj, "witness_pubkey") ?: return null
        val sig = strictStringField(obj, "sig") ?: return null
        val receipt = KaspaWitnessReceipt(
            version = SUPPORTED_VERSION,
            txId = txId,
            address = address,
            amountSompi = amountSompi,
            blueScore = blueScore,
            witnessPubkey = witnessPubkey,
            sig = sig
        )
        return receipt.takeIf { isStructurallyValid(it) }
    }

    private fun strictStringField(obj: JsonObject, key: String): String? {
        val elem = obj.get(key) ?: return null
        if (!elem.isJsonPrimitive) return null
        val prim: JsonPrimitive = elem.asJsonPrimitive
        if (!prim.isString) return null
        return prim.asString
    }

    private fun strictLongField(obj: JsonObject, key: String): Long? {
        val elem = obj.get(key) ?: return null
        if (!elem.isJsonPrimitive) return null
        val prim: JsonPrimitive = elem.asJsonPrimitive
        if (!prim.isNumber) return null
        val lexeme = prim.asString
        if (!UNSIGNED_INT.matches(lexeme)) return null
        return lexeme.toLongOrNull()
    }
}

/**
 * Pure offline BIP-340 Schnorr verifier for single receipts and M-of-N pinned witness quorums.
 */
object KaspaWitnessVerifier {

    const val MAX_VERIFY_ATTEMPTS_PER_WITNESS = 2

    fun verifySingleReceipt(
        receipt: KaspaWitnessReceipt,
        expectedTxId: String,
        expectedAddress: String,
        expectedAmountSompi: Long,
        expectedWitnessPubkey: String? = null
    ): Boolean {
        if (!KaspaWitnessReceiptCodec.isStructurallyValid(receipt)) return false
        val normTx = expectedTxId.trim().lowercase()
        val normAddr = expectedAddress.trim().lowercase()
        if (!KaspaWitnessReceiptCodec.isLowerHex64(normTx)) return false
        if (!isValidP2pkMainnetAddress(normAddr)) return false
        if (expectedAmountSompi !in 1L..KaspaUnit.MAX_TYPED_SOMPI) return false

        if (receipt.txId != normTx) return false
        if (receipt.address != normAddr) return false
        if (receipt.amountSompi < expectedAmountSompi) return false
        if (expectedWitnessPubkey != null) {
            val normExpectedWitness = expectedWitnessPubkey.trim().lowercase()
            if (!KaspaWitnessReceiptCodec.isLowerHex64(normExpectedWitness) || receipt.witnessPubkey != normExpectedWitness) {
                return false
            }
        }

        val pubBytes = runCatching { receipt.witnessPubkey.hexToByteArray() }.getOrNull() ?: return false
        val sigBytes = runCatching { receipt.sig.hexToByteArray() }.getOrNull() ?: return false
        if (pubBytes.size != 32 || sigBytes.size != 64) return false

        val digest = KaspaWitnessReceiptCodec.canonicalDigest(receipt)
        return Schnorr.verify(digest, sigBytes, pubBytes)
    }

    /**
     * Verifies that at least [policy.requiredQuorum] distinct pinned witnesses signed valid
     * BIP-340 Schnorr receipts matching `(expectedTxId, expectedAddress)` with `amountSompi >= expectedAmountSompi`.
     */
    fun verifyQuorum(
        receipts: List<KaspaWitnessReceipt>,
        expectedTxId: String,
        expectedAddress: String,
        expectedAmountSompi: Long,
        policy: KaspaWitnessPolicy = KaspaWitnessPolicy.DEFAULT
    ): VerifiedWitnessQuorum? {
        if (receipts.isEmpty()) return null
        val normTx = expectedTxId.trim().lowercase()
        val normAddr = expectedAddress.trim().lowercase()
        if (!KaspaWitnessReceiptCodec.isLowerHex64(normTx)) return null
        if (!isValidP2pkMainnetAddress(normAddr)) return null
        if (expectedAmountSompi !in 1L..KaspaUnit.MAX_TYPED_SOMPI) return null

        val verifiedPubkeys = LinkedHashSet<String>()
        val attemptsByPubkey = HashMap<String, Int>()
        var minBlueScore = Long.MAX_VALUE

        for (receipt in receipts.take(KaspaWitnessReceiptCodec.MAX_RECEIPTS_PER_PAYMENT)) {
            if (receipt.witnessPubkey !in policy.pinnedPubkeys) continue
            if (receipt.witnessPubkey in verifiedPubkeys) continue
            val attempts = attemptsByPubkey[receipt.witnessPubkey] ?: 0
            if (attempts >= MAX_VERIFY_ATTEMPTS_PER_WITNESS) continue
            attemptsByPubkey[receipt.witnessPubkey] = attempts + 1
            val ok = verifySingleReceipt(
                receipt = receipt,
                expectedTxId = normTx,
                expectedAddress = normAddr,
                expectedAmountSompi = expectedAmountSompi,
                expectedWitnessPubkey = receipt.witnessPubkey
            )
            if (ok) {
                verifiedPubkeys.add(receipt.witnessPubkey)
                if (receipt.blueScore < minBlueScore) {
                    minBlueScore = receipt.blueScore
                }
                if (verifiedPubkeys.size >= policy.requiredQuorum) {
                    return VerifiedWitnessQuorum(
                        verifiedAmountSompi = expectedAmountSompi,
                        verifiedWitnessPubkeys = verifiedPubkeys.toSet(),
                        minBlueScore = minBlueScore
                    )
                }
            }
        }
        return null
    }

    internal fun isValidP2pkMainnetAddress(addr: String): Boolean {
        if (!KaspaAddress.isValid(addr)) return false
        val (version, payload) = runCatching { KaspaAddress.decode(addr) }.getOrNull() ?: return false
        return version == 0.toByte() && payload.size == 32
    }
}

sealed class WitnessFetchResult {
    data class Success(val receipt: KaspaWitnessReceipt) : WitnessFetchResult()
    data class Retryable(val reason: String) : WitnessFetchResult()
    data class Failed(val reason: String) : WitnessFetchResult()
}

interface KaspaWitnessClient {
    suspend fun fetchReceipt(
        endpoint: KaspaWitnessEndpoint,
        txId: String,
        address: String
    ): WitnessFetchResult
}

/**
 * Tor-aware OkHttp client for fetching signed Kaspa witness receipts (`GET /receipt?tx=...&addr=...`).
 * Disables redirects, bounds response size and call timeout, and never mutates wallet outage banners.
 */
class OkHttpKaspaWitnessClient(
    private val clientProvider: () -> OkHttpClient = { OkHttpProvider.httpClient() },
    private val callTimeoutMs: Long = DEFAULT_CALL_TIMEOUT_MS
) : KaspaWitnessClient {

    override suspend fun fetchReceipt(
        endpoint: KaspaWitnessEndpoint,
        txId: String,
        address: String
    ): WitnessFetchResult {
        val normTx = txId.trim().lowercase()
        val normAddr = address.trim().lowercase()
        if (!KaspaWitnessReceiptCodec.isLowerHex64(normTx)) {
            return WitnessFetchResult.Failed("Invalid txId")
        }
        if (!KaspaWitnessVerifier.isValidP2pkMainnetAddress(normAddr)) {
            return WitnessFetchResult.Failed("Invalid Kaspa P2PK address")
        }
        val url = "${endpoint.normalizedBaseUrl}/receipt?tx=$normTx&addr=${URLEncoder.encode(normAddr, "UTF-8")}"
        val request = Request.Builder()
            .url(url)
            .header("Accept", "application/json")
            .get()
            .build()

        return withContext(Dispatchers.IO) {
            currentCoroutineContext().ensureActive()
            val client = clientProvider().newBuilder()
                .callTimeout(callTimeoutMs, TimeUnit.MILLISECONDS)
                .followRedirects(false)
                .followSslRedirects(false)
                .build()
            val call = client.newCall(request)
            val cancelHandle = currentCoroutineContext()[Job]?.invokeOnCompletion { cause ->
                if (cause != null) call.cancel()
            }
            try {
                call.execute().use { resp ->
                    val code = resp.code
                    if (code == 404 || code == 409 || code == 429 || code in 500..599) {
                        return@withContext WitnessFetchResult.Retryable("HTTP $code")
                    }
                    if (!resp.isSuccessful) {
                        return@withContext WitnessFetchResult.Failed("HTTP $code")
                    }
                    val raw = readBoundedUtf8(resp.body.byteStream(), MAX_HTTP_RESPONSE_BYTES)
                        ?: return@withContext WitnessFetchResult.Failed("Oversized witness response")
                    val parsed = KaspaWitnessReceiptCodec.parseReceiptJson(raw)
                        ?: return@withContext WitnessFetchResult.Failed("Malformed witness receipt JSON")
                    WitnessFetchResult.Success(parsed)
                }
            } catch (ce: CancellationException) {
                throw ce
            } catch (e: IOException) {
                currentCoroutineContext().ensureActive()
                WitnessFetchResult.Retryable(e.message ?: "Network error")
            } catch (e: Exception) {
                currentCoroutineContext().ensureActive()
                WitnessFetchResult.Failed(e.message ?: "Witness fetch failed")
            } finally {
                cancelHandle?.dispose()
            }
        }
    }

    private fun readBoundedUtf8(stream: java.io.InputStream, maxBytes: Int): String? {
        val out = ByteArrayOutputStream()
        val buf = ByteArray(1024)
        var total = 0
        while (true) {
            val read = stream.read(buf)
            if (read == -1) break
            total += read
            if (total > maxBytes) return null
            out.write(buf, 0, read)
        }
        return out.toString(Charsets.UTF_8.name())
    }

    companion object {
        const val DEFAULT_CALL_TIMEOUT_MS = 4_500L
        const val MAX_HTTP_RESPONSE_BYTES = 16 * 1024
    }
}

/**
 * Fetches witness receipts in parallel across an M-of-N [KaspaWitnessPolicy], verifies every
 * receipt locally against its endpoint's pinned pubkey and `(txId, address, expectedAmountSompi)`,
 * and returns the list only when at least `policy.requiredQuorum` distinct valid receipts succeed.
 */
object KaspaWitnessFetcher {
    const val DEFAULT_RETRY_DELAY_MS = 1_500L
    const val DEFAULT_TOTAL_TIMEOUT_MS = 11_000L
    const val DEFAULT_MAX_RETRIES = 1
    const val MAX_RETRIES_CAP = 3

    suspend fun fetchVerifiedQuorum(
        txId: String,
        address: String,
        expectedAmountSompi: Long,
        client: KaspaWitnessClient,
        policy: KaspaWitnessPolicy = KaspaWitnessPolicy.DEFAULT,
        retryDelayMs: Long = DEFAULT_RETRY_DELAY_MS,
        totalTimeoutMs: Long = DEFAULT_TOTAL_TIMEOUT_MS,
        maxRetries: Int = DEFAULT_MAX_RETRIES,
        delayFn: (suspend (Long) -> Unit)? = null
    ): List<KaspaWitnessReceipt> {
        val normTx = txId.trim().lowercase()
        val normAddr = address.trim().lowercase()
        if (!KaspaWitnessReceiptCodec.isLowerHex64(normTx) ||
            !KaspaWitnessVerifier.isValidP2pkMainnetAddress(normAddr) ||
            expectedAmountSompi !in 1L..KaspaUnit.MAX_TYPED_SOMPI
        ) {
            return emptyList()
        }
        val boundedRetries = maxRetries.coerceIn(0, MAX_RETRIES_CAP)

        val validByWitness = LinkedHashMap<String, KaspaWitnessReceipt>()
        withTimeoutOrNull(totalTimeoutMs) {
            coroutineScope {
                val results = Channel<KaspaWitnessReceipt?>(capacity = policy.witnesses.size)
                val jobs = policy.witnesses.map { endpoint ->
                    launch {
                        var receipt: KaspaWitnessReceipt? = null
                        try {
                            receipt = fetchAndVerifyOne(
                                endpoint = endpoint,
                                txId = normTx,
                                address = normAddr,
                                expectedAmountSompi = expectedAmountSompi,
                                client = client,
                                retryDelayMs = retryDelayMs,
                                maxRetries = boundedRetries,
                                delayFn = delayFn
                            )
                        } catch (ce: CancellationException) {
                            throw ce
                        } catch (_: Exception) {
                            receipt = null
                        } finally {
                            results.trySend(receipt)
                        }
                    }
                }
                var remaining = jobs.size
                while (remaining > 0) {
                    val receipt = results.receive()
                    remaining--
                    if (receipt != null && receipt.witnessPubkey !in validByWitness) {
                        validByWitness[receipt.witnessPubkey] = receipt
                        if (validByWitness.size >= policy.requiredQuorum) {
                            jobs.forEach { it.cancel() }
                            break
                        }
                    }
                }
                results.close()
            }
        }
        return if (validByWitness.size >= policy.requiredQuorum) {
            validByWitness.values.toList()
        } else {
            emptyList()
        }
    }

    private suspend fun fetchAndVerifyOne(
        endpoint: KaspaWitnessEndpoint,
        txId: String,
        address: String,
        expectedAmountSompi: Long,
        client: KaspaWitnessClient,
        retryDelayMs: Long,
        maxRetries: Int,
        delayFn: (suspend (Long) -> Unit)?
    ): KaspaWitnessReceipt? {
        var result = client.fetchReceipt(endpoint, txId, address)
        var retries = 0
        while (result is WitnessFetchResult.Retryable && retries < maxRetries) {
            retries++
            if (retryDelayMs > 0L) {
                if (delayFn != null) delayFn(retryDelayMs) else delay(retryDelayMs)
            }
            result = client.fetchReceipt(endpoint, txId, address)
        }
        val receipt = (result as? WitnessFetchResult.Success)?.receipt ?: return null
        val ok = KaspaWitnessVerifier.verifySingleReceipt(
            receipt = receipt,
            expectedTxId = txId,
            expectedAddress = address,
            expectedAmountSompi = expectedAmountSompi,
            expectedWitnessPubkey = endpoint.pubkeyHex
        )
        return if (ok) receipt else null
    }
}
