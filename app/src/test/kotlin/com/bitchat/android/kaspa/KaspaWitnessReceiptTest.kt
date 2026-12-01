package com.bitchat.android.kaspa

import com.bitchat.android.kaspa.core.KaspaAddress
import com.bitchat.android.kaspa.core.KaspaUnit
import com.bitchat.android.kaspa.core.KaspaWalletKey
import com.bitchat.android.kaspa.core.Schnorr
import com.bitchat.android.nostr.hexToByteArray
import com.bitchat.android.nostr.toHexString
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import okhttp3.MediaType.Companion.toMediaType
import okhttp3.OkHttpClient
import okhttp3.Protocol
import okhttp3.Response
import okhttp3.ResponseBody.Companion.toResponseBody
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class KaspaWitnessReceiptTest {

    private val receiverWallet = KaspaWalletKey.fromWalletSeedHex("11".repeat(32))!!
    private val otherWallet = KaspaWalletKey.fromWalletSeedHex("22".repeat(32))!!
    private val ownAddr = receiverWallet.address
    private val txId = "abcdef0123456789abcdef0123456789abcdef0123456789abcdef0123456789"

    private val witnessPriv1 = "11".repeat(32).hexToByteArray()
    private val witnessPub1 = Schnorr.publicKeyXOnly(witnessPriv1).toHexString()

    private val witnessPriv2 = "22".repeat(32).hexToByteArray()
    private val witnessPub2 = Schnorr.publicKeyXOnly(witnessPriv2).toHexString()

    private val witnessPriv3 = "33".repeat(32).hexToByteArray()
    private val witnessPub3 = Schnorr.publicKeyXOnly(witnessPriv3).toHexString()

    private val unpinnedPriv = "44".repeat(32).hexToByteArray()
    private val unpinnedPub = Schnorr.publicKeyXOnly(unpinnedPriv).toHexString()

    private fun signReceipt(
        privKey: ByteArray,
        txHash: String = txId,
        address: String = ownAddr,
        amountSompi: Long = 250_000_000L,
        blueScore: Long = 475_000_123L
    ): KaspaWitnessReceipt {
        val pubHex = Schnorr.publicKeyXOnly(privKey).toHexString()
        val unsigned = KaspaWitnessReceipt(
            version = 1,
            txId = txHash,
            address = address,
            amountSompi = amountSompi,
            blueScore = blueScore,
            witnessPubkey = pubHex,
            sig = "00".repeat(64)
        )
        val digest = KaspaWitnessReceiptCodec.canonicalDigest(unsigned)
        val sigHex = Schnorr.sign(digest, privKey).toHexString()
        return unsigned.copy(sig = sigHex)
    }

    @Test
    fun defaultPolicyPinsSinglePrimaryWitnessWithMOfNStructure() {
        val policy = KaspaWitnessPolicy.DEFAULT
        assertEquals(1, policy.requiredQuorum)
        assertEquals(1, policy.witnesses.size)
        assertEquals(
            "eb628028e182c6ab702d9c3ff0012263fa8721e7c5c448be447ae17fa42168fe",
            policy.witnesses.single().pubkeyHex
        )
        assertEquals(
            "https://kyrn-relay-756959197711.us-east1.run.app",
            policy.witnesses.single().normalizedBaseUrl
        )
        assertEquals(setOf(KaspaWitnessPolicy.PRIMARY_WITNESS_PUBKEY), policy.pinnedPubkeys)
    }

    @Test
    fun policyAndEndpointRejectInvalidConfigurations() {
        assertThrows(IllegalArgumentException::class.java) {
            KaspaWitnessEndpoint("w1", "http://example.invalid", witnessPub1)
        }
        assertThrows(IllegalArgumentException::class.java) {
            KaspaWitnessEndpoint("w1", "https://example.invalid", witnessPub1.uppercase())
        }
        val ep1 = KaspaWitnessEndpoint("w1", "https://w1.example.invalid", witnessPub1)
        val epDup = KaspaWitnessEndpoint("w2", "https://w2.example.invalid", witnessPub1)
        assertThrows(IllegalArgumentException::class.java) {
            KaspaWitnessPolicy(requiredQuorum = 1, witnesses = emptyList())
        }
        assertThrows(IllegalArgumentException::class.java) {
            KaspaWitnessPolicy(requiredQuorum = 1, witnesses = listOf(ep1, epDup))
        }
        assertThrows(IllegalArgumentException::class.java) {
            KaspaWitnessPolicy(requiredQuorum = 0, witnesses = listOf(ep1))
        }
        assertThrows(IllegalArgumentException::class.java) {
            KaspaWitnessPolicy(requiredQuorum = 2, witnesses = listOf(ep1))
        }
    }

    @Test
    fun goldenVectorFromGoBtcdSchnorrVerifiesOffline() {
        // Signed with Go btcd/btcec/v2/schnorr using synthetic key 11..11 over canonical message:
        // kyrn-kaspa-receipt|v1|abcdef01...|kaspa:qqqsyq...|250000000|475000123|4f355bdc...
        val goldenJson = """{"address":"kaspa:qqqsyqcyq5rqwzqfpg9scrgwpugpzysnzs23v9ccrydpk8qarc0jqsxdsp6jf","amount_sompi":250000000,"blue_score":475000123,"sig":"bb56175f30978342d18da589fdb8321e95b0cd1d9fdc954acdf0e06a21b68a630be4e60149f019a740ab054d60795f28cfd890bcfbef159b7cedce9226e89fec","tx_id":"abcdef0123456789abcdef0123456789abcdef0123456789abcdef0123456789","version":1,"witness_pubkey":"4f355bdcb7cc0af728ef3cceb9615d90684bb5b2ca5f859ab0f0b704075871aa"}"""
        val parsed = KaspaWitnessReceiptCodec.parseReceiptJson(goldenJson)
        assertNotNull(parsed)
        assertEquals(
            "22b9ca8101f8af0a9d9a9a5afa33736632dd21f9bdae19a8ca7afefe994ad9c0",
            KaspaWitnessReceiptCodec.canonicalDigest(parsed!!).toHexString()
        )
        val policy = KaspaWitnessPolicy(
            requiredQuorum = 1,
            witnesses = listOf(
                KaspaWitnessEndpoint(
                    id = "golden-test",
                    baseUrl = "https://witness.example.invalid",
                    pubkeyHex = "4f355bdcb7cc0af728ef3cceb9615d90684bb5b2ca5f859ab0f0b704075871aa"
                )
            )
        )
        val quorum = KaspaWitnessVerifier.verifyQuorum(
            receipts = listOf(parsed),
            expectedTxId = "abcdef0123456789abcdef0123456789abcdef0123456789abcdef0123456789",
            expectedAddress = "kaspa:qqqsyqcyq5rqwzqfpg9scrgwpugpzysnzs23v9ccrydpk8qarc0jqsxdsp6jf",
            expectedAmountSompi = 250_000_000L,
            policy = policy
        )
        assertNotNull(quorum)
        assertEquals(250_000_000L, quorum!!.verifiedAmountSompi)
        assertEquals(475_000_123L, quorum.minBlueScore)
        assertEquals(setOf("4f355bdcb7cc0af728ef3cceb9615d90684bb5b2ca5f859ab0f0b704075871aa"), quorum.verifiedWitnessPubkeys)

        // Claiming more than the signed amount fails closed.
        assertNull(
            KaspaWitnessVerifier.verifyQuorum(
                receipts = listOf(parsed),
                expectedTxId = "abcdef0123456789abcdef0123456789abcdef0123456789abcdef0123456789",
                expectedAddress = "kaspa:qqqsyqcyq5rqwzqfpg9scrgwpugpzysnzs23v9ccrydpk8qarc0jqsxdsp6jf",
                expectedAmountSompi = 250_000_001L,
                policy = policy
            )
        )
    }

    @Test
    fun verifyQuorumEnforcesMOfNDistinctPinnedWitnesses() {
        val policy2of3 = KaspaWitnessPolicy(
            requiredQuorum = 2,
            witnesses = listOf(
                KaspaWitnessEndpoint("w1", "https://w1.example.invalid", witnessPub1),
                KaspaWitnessEndpoint("w2", "https://w2.example.invalid", witnessPub2),
                KaspaWitnessEndpoint("w3", "https://w3.example.invalid", witnessPub3)
            )
        )
        val r1 = signReceipt(witnessPriv1, amountSompi = 500_000_000L, blueScore = 100_000L)
        val r2 = signReceipt(witnessPriv2, amountSompi = 600_000_000L, blueScore = 100_002L)
        val rUnpinned = signReceipt(unpinnedPriv, amountSompi = 500_000_000L, blueScore = 100_001L)
        val r1Tampered = r1.copy(sig = "ff".repeat(64))

        // Duplicate same witness cannot satisfy 2-of-3 quorum.
        assertNull(
            KaspaWitnessVerifier.verifyQuorum(
                receipts = listOf(r1, r1),
                expectedTxId = txId,
                expectedAddress = ownAddr,
                expectedAmountSompi = 500_000_000L,
                policy = policy2of3
            )
        )
        // 1 pinned + 1 unpinned cannot satisfy 2-of-3 quorum.
        assertNull(
            KaspaWitnessVerifier.verifyQuorum(
                receipts = listOf(r1, rUnpinned),
                expectedTxId = txId,
                expectedAddress = ownAddr,
                expectedAmountSompi = 500_000_000L,
                policy = policy2of3
            )
        )
        // Bogus duplicate from witness 1 before valid r1 does not block r1 + r2 from passing 2-of-3.
        val ok = KaspaWitnessVerifier.verifyQuorum(
            receipts = listOf(r1Tampered, rUnpinned, r1, r2),
            expectedTxId = txId,
            expectedAddress = ownAddr,
            expectedAmountSompi = 500_000_000L,
            policy = policy2of3
        )
        assertNotNull(ok)
        assertEquals(500_000_000L, ok!!.verifiedAmountSompi)
        assertEquals(100_000L, ok.minBlueScore)
        assertEquals(setOf(witnessPub1, witnessPub2), ok.verifiedWitnessPubkeys)
    }

    @Test
    fun verifySingleReceiptRejectsTamperedFieldsAndNonP2pkAddresses() {
        val valid = signReceipt(witnessPriv1, amountSompi = 300_000_000L, blueScore = 555_000L)
        assertTrue(KaspaWitnessVerifier.verifySingleReceipt(valid, txId, ownAddr, 300_000_000L, witnessPub1))
        // Multi-output tx paying more than expected amount passes.
        assertTrue(KaspaWitnessVerifier.verifySingleReceipt(valid, txId, ownAddr, 200_000_000L, witnessPub1))
        // Claiming more than receipt paid fails.
        assertFalse(KaspaWitnessVerifier.verifySingleReceipt(valid, txId, ownAddr, 300_000_001L, witnessPub1))
        // Wrong address fails.
        assertFalse(KaspaWitnessVerifier.verifySingleReceipt(valid, txId, otherWallet.address, 300_000_000L, witnessPub1))
        // Wrong txId fails.
        assertFalse(KaspaWitnessVerifier.verifySingleReceipt(valid, "99".repeat(32), ownAddr, 300_000_000L, witnessPub1))
        // Wrong expected witness pubkey fails.
        assertFalse(KaspaWitnessVerifier.verifySingleReceipt(valid, txId, ownAddr, 300_000_000L, witnessPub2))
        // Mutated blueScore invalidates Schnorr signature.
        assertFalse(KaspaWitnessVerifier.verifySingleReceipt(valid.copy(blueScore = 555_001L), txId, ownAddr, 300_000_000L))
        // Zero blueScore rejected.
        assertFalse(KaspaWitnessVerifier.verifySingleReceipt(valid.copy(blueScore = 0L), txId, ownAddr, 300_000_000L))
        // Wrong version rejected.
        assertFalse(KaspaWitnessVerifier.verifySingleReceipt(valid.copy(version = 2), txId, ownAddr, 300_000_000L))
        // Non-P2PK (P2SH version 8) address rejected.
        val p2shAddr = KaspaAddress.encode("kaspa", 0x08, ByteArray(32) { 7 })
        val p2shReceipt = signReceipt(witnessPriv1, address = p2shAddr)
        assertFalse(KaspaWitnessVerifier.verifySingleReceipt(p2shReceipt, txId, p2shAddr, 250_000_000L))
    }

    @Test
    fun codecRejectsMalformedTypesFloatCoercionAndOversizedTags() {
        val valid = signReceipt(witnessPriv1)
        val encoded = KaspaWitnessReceiptCodec.encodeReceiptsTagJson(listOf(valid))
        assertNotNull(encoded)
        val roundTripped = KaspaWitnessReceiptCodec.parseReceiptsTagJson(encoded!!)
        assertEquals(listOf(valid), roundTripped)

        // String / float / negative / overflow / uppercase-hex fields fail closed.
        assertNull(KaspaWitnessReceiptCodec.parseReceiptJson("""{"version":"1","tx_id":"$txId","address":"$ownAddr","amount_sompi":100,"blue_score":1,"witness_pubkey":"$witnessPub1","sig":"${valid.sig}"}"""))
        assertNull(KaspaWitnessReceiptCodec.parseReceiptJson("""{"version":1,"tx_id":"$txId","address":"$ownAddr","amount_sompi":100.5,"blue_score":1,"witness_pubkey":"$witnessPub1","sig":"${valid.sig}"}"""))
        assertNull(KaspaWitnessReceiptCodec.parseReceiptJson("""{"version":1,"tx_id":"$txId","address":"$ownAddr","amount_sompi":0,"blue_score":1,"witness_pubkey":"$witnessPub1","sig":"${valid.sig}"}"""))
        assertNull(KaspaWitnessReceiptCodec.parseReceiptJson("""{"version":1,"tx_id":"$txId","address":"$ownAddr","amount_sompi":${KaspaUnit.MAX_TYPED_SOMPI + 1L},"blue_score":1,"witness_pubkey":"$witnessPub1","sig":"${valid.sig}"}"""))
        assertNull(KaspaWitnessReceiptCodec.parseReceiptJson("""{"version":1,"tx_id":"${txId.uppercase()}","address":"$ownAddr","amount_sompi":100,"blue_score":1,"witness_pubkey":"$witnessPub1","sig":"${valid.sig}"}"""))
        assertNull(KaspaWitnessReceiptCodec.parseReceiptJson("""{"version":1,"tx_id":"$txId","address":"$ownAddr","amount_sompi":100,"blue_score":0,"witness_pubkey":"$witnessPub1","sig":"${valid.sig}"}"""))

        // Oversized tag (> 8 KB) fails closed to emptyList.
        val oversized = "[" + " ".repeat(KaspaWitnessReceiptCodec.MAX_RECEIPTS_TAG_BYTES + 16) + "]"
        assertTrue(KaspaWitnessReceiptCodec.parseReceiptsTagJson(oversized).isEmpty())
    }

    @Test
    fun okHttpClientHandlesValidRetryableFailedAndOversizedResponses() = runBlocking {
        val valid = signReceipt(witnessPriv1, amountSompi = 400_000_000L)
        val validBody = """{"version":1,"tx_id":"${valid.txId}","address":"${valid.address}","amount_sompi":${valid.amountSompi},"blue_score":${valid.blueScore},"witness_pubkey":"${valid.witnessPubkey}","sig":"${valid.sig}"}"""
        val endpoint = KaspaWitnessEndpoint("w1", "https://witness.example.invalid", witnessPub1)

        var nextCode = 200
        var nextBody = validBody
        var throwIo = false
        var lastUrl = ""
        val mockHttp = OkHttpClient.Builder()
            .addInterceptor { chain ->
                lastUrl = chain.request().url.toString()
                if (throwIo) throw IOException("offline")
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(nextCode)
                    .message("HTTP $nextCode")
                    .body(nextBody.toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()

        val client = OkHttpKaspaWitnessClient(clientProvider = { mockHttp })

        val ok = client.fetchReceipt(endpoint, txId, ownAddr)
        assertTrue(ok is WitnessFetchResult.Success)
        assertEquals(valid, (ok as WitnessFetchResult.Success).receipt)
        assertTrue(lastUrl.startsWith("https://witness.example.invalid/receipt?tx=$txId&addr="))

        nextCode = 409
        nextBody = """{"error":"not yet accepted"}"""
        assertTrue(client.fetchReceipt(endpoint, txId, ownAddr) is WitnessFetchResult.Retryable)

        nextCode = 404
        assertTrue(client.fetchReceipt(endpoint, txId, ownAddr) is WitnessFetchResult.Retryable)

        nextCode = 503
        assertTrue(client.fetchReceipt(endpoint, txId, ownAddr) is WitnessFetchResult.Retryable)

        nextCode = 422
        assertTrue(client.fetchReceipt(endpoint, txId, ownAddr) is WitnessFetchResult.Failed)

        nextCode = 200
        nextBody = "x".repeat(OkHttpKaspaWitnessClient.MAX_HTTP_RESPONSE_BYTES + 64)
        assertTrue(client.fetchReceipt(endpoint, txId, ownAddr) is WitnessFetchResult.Failed)

        throwIo = true
        assertTrue(client.fetchReceipt(endpoint, txId, ownAddr) is WitnessFetchResult.Retryable)
    }

    @Test
    fun fetcherRetriesOnceOn409AndCompletesMOfNWithoutWaitingForHungWitness() = runBlocking {
        val ep1 = KaspaWitnessEndpoint("w1", "https://w1.example.invalid", witnessPub1)
        val ep2 = KaspaWitnessEndpoint("w2", "https://w2.example.invalid", witnessPub2)
        val ep3 = KaspaWitnessEndpoint("w3", "https://w3.example.invalid", witnessPub3)
        val policy2of3 = KaspaWitnessPolicy(requiredQuorum = 2, witnesses = listOf(ep1, ep2, ep3))

        val r1 = signReceipt(witnessPriv1, amountSompi = 500_000_000L)
        val r2 = signReceipt(witnessPriv2, amountSompi = 500_000_000L)
        var ep1Calls = 0
        val retryDelays = mutableListOf<Long>()

        val fakeClient = object : KaspaWitnessClient {
            override suspend fun fetchReceipt(
                endpoint: KaspaWitnessEndpoint,
                txId: String,
                address: String
            ): WitnessFetchResult = when (endpoint.id) {
                "w1" -> {
                    ep1Calls++
                    if (ep1Calls == 1) WitnessFetchResult.Retryable("HTTP 409")
                    else WitnessFetchResult.Success(r1)
                }
                "w2" -> WitnessFetchResult.Success(r2)
                else -> {
                    // Hung 3rd witness must not stall or fail an already-met 2-of-3 quorum.
                    delay(10_000L)
                    WitnessFetchResult.Failed("timeout")
                }
            }
        }

        val fetched = KaspaWitnessFetcher.fetchVerifiedQuorum(
            txId = txId,
            address = ownAddr,
            expectedAmountSompi = 500_000_000L,
            client = fakeClient,
            policy = policy2of3,
            retryDelayMs = 50L,
            totalTimeoutMs = 2_000L,
            delayFn = { retryDelays += it }
        )
        assertEquals(2, fetched.size)
        assertEquals(setOf(witnessPub1, witnessPub2), fetched.map { it.witnessPubkey }.toSet())
        assertEquals(listOf(50L), retryDelays)

        // If an endpoint returns a receipt signed by a different witness key than pinned for that endpoint, reject it.
        val wrongKeyClient = object : KaspaWitnessClient {
            override suspend fun fetchReceipt(
                endpoint: KaspaWitnessEndpoint,
                txId: String,
                address: String
            ): WitnessFetchResult = WitnessFetchResult.Success(r2) // signed by witness 2, not witness 1
        }
        val singlePolicy = KaspaWitnessPolicy(requiredQuorum = 1, witnesses = listOf(ep1))
        val rejected = KaspaWitnessFetcher.fetchVerifiedQuorum(
            txId = txId,
            address = ownAddr,
            expectedAmountSompi = 500_000_000L,
            client = wrongKeyClient,
            policy = singlePolicy,
            retryDelayMs = 0L,
            totalTimeoutMs = 1_000L
        )
        assertTrue(rejected.isEmpty())
    }

    @Test
    fun verifyQuorumCapsPerPubkeyAttemptsAndTagLimitFitsBleEnvelope() {
        assertEquals(4_096, KaspaWitnessReceiptCodec.MAX_RECEIPTS_TAG_BYTES)
        val policy1 = KaspaWitnessPolicy(
            requiredQuorum = 1,
            witnesses = listOf(KaspaWitnessEndpoint("w1", "https://w1.example.invalid", witnessPub1))
        )
        val valid = signReceipt(witnessPriv1, amountSompi = 250_000_000L)
        val bad1 = valid.copy(sig = "aa".repeat(64))
        val bad2 = valid.copy(sig = "bb".repeat(64))

        // 1 bad + 1 valid passes within MAX_VERIFY_ATTEMPTS_PER_WITNESS = 2.
        assertNotNull(
            KaspaWitnessVerifier.verifyQuorum(
                receipts = listOf(bad1, valid),
                expectedTxId = txId,
                expectedAddress = ownAddr,
                expectedAmountSompi = 250_000_000L,
                policy = policy1
            )
        )
        // 2 bad before 1 valid hits per-witness attempt cap (2) and fails closed.
        assertNull(
            KaspaWitnessVerifier.verifyQuorum(
                receipts = listOf(bad1, bad2, valid),
                expectedTxId = txId,
                expectedAddress = ownAddr,
                expectedAmountSompi = 250_000_000L,
                policy = policy1
            )
        )
    }

    @Test
    fun nonP2pkAddressSkipsWitnessHttpCallsCompletely() = runBlocking {
        val p2shAddr = KaspaAddress.encode("kaspa", 0x08, ByteArray(32) { 9 })
        val endpoint = KaspaWitnessEndpoint("w1", "https://w1.example.invalid", witnessPub1)
        val httpCalls = AtomicInteger(0)
        val mockHttp = OkHttpClient.Builder()
            .addInterceptor { chain ->
                httpCalls.incrementAndGet()
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(200)
                    .message("OK")
                    .body("{}".toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()
        val client = OkHttpKaspaWitnessClient(clientProvider = { mockHttp })
        val direct = client.fetchReceipt(endpoint, txId, p2shAddr)
        assertTrue(direct is WitnessFetchResult.Failed)
        val fetched = KaspaWitnessFetcher.fetchVerifiedQuorum(
            txId = txId,
            address = p2shAddr,
            expectedAmountSompi = 100_000_000L,
            client = client,
            policy = KaspaWitnessPolicy(requiredQuorum = 1, witnesses = listOf(endpoint)),
            retryDelayMs = 0L,
            totalTimeoutMs = 1_000L
        )
        assertTrue(fetched.isEmpty())
        assertEquals(0, httpCalls.get())
    }

    @Test
    fun okHttpWitnessClientCancelsBlockingCallOnCoroutineCancellationAndChildCancelDoesNotStallFetcher() = runBlocking {
        val endpoint = KaspaWitnessEndpoint("w1", "https://w1.example.invalid", witnessPub1)
        val started = CountDownLatch(1)
        val sawCallCancel = AtomicBoolean(false)
        val mockHttp = OkHttpClient.Builder()
            .addInterceptor { chain ->
                val call = chain.call()
                started.countDown()
                val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
                while (!call.isCanceled() && System.nanoTime() < deadline) {
                    Thread.sleep(10)
                }
                if (call.isCanceled()) {
                    sawCallCancel.set(true)
                    throw IOException("Canceled")
                }
                Response.Builder()
                    .request(chain.request())
                    .protocol(Protocol.HTTP_1_1)
                    .code(504)
                    .message("Timeout")
                    .body("{}".toResponseBody("application/json".toMediaType()))
                    .build()
            }
            .build()
        val client = OkHttpKaspaWitnessClient(clientProvider = { mockHttp }, callTimeoutMs = 5_000L)
        var rethrewCancellation = false
        val job = launch(Dispatchers.Default) {
            try {
                client.fetchReceipt(endpoint, txId, ownAddr)
            } catch (_: CancellationException) {
                rethrewCancellation = true
            }
        }
        assertTrue(started.await(2, TimeUnit.SECONDS))
        job.cancel()
        job.join()
        assertTrue(sawCallCancel.get())
        assertTrue(rethrewCancellation)

        // Child CancellationException inside a custom client must still notify results channel (no stall).
        val ep1 = KaspaWitnessEndpoint("w1", "https://w1.example.invalid", witnessPub1)
        val ep2 = KaspaWitnessEndpoint("w2", "https://w2.example.invalid", witnessPub2)
        val cancellingClient = object : KaspaWitnessClient {
            override suspend fun fetchReceipt(
                endpoint: KaspaWitnessEndpoint,
                txId: String,
                address: String
            ): WitnessFetchResult = if (endpoint.id == "w1") {
                throw CancellationException("child cancelled")
            } else {
                WitnessFetchResult.Failed("down")
            }
        }
        val startMs = System.currentTimeMillis()
        val res = KaspaWitnessFetcher.fetchVerifiedQuorum(
            txId = txId,
            address = ownAddr,
            expectedAmountSompi = 100_000_000L,
            client = cancellingClient,
            policy = KaspaWitnessPolicy(requiredQuorum = 1, witnesses = listOf(ep1, ep2)),
            retryDelayMs = 0L,
            totalTimeoutMs = 5_000L
        )
        assertTrue(res.isEmpty())
        assertTrue(System.currentTimeMillis() - startMs < 2_000L)
    }

    @Test
    fun fetcherRespectsBoundedMaxRetriesForGatewayHandoff() = runBlocking {
        val ep1 = KaspaWitnessEndpoint("w1", "https://w1.example.invalid", witnessPub1)
        val policy1 = KaspaWitnessPolicy(requiredQuorum = 1, witnesses = listOf(ep1))
        val valid = signReceipt(witnessPriv1, amountSompi = 250_000_000L)

        var calls = 0
        val delays = mutableListOf<Long>()
        val client = object : KaspaWitnessClient {
            override suspend fun fetchReceipt(
                endpoint: KaspaWitnessEndpoint,
                txId: String,
                address: String
            ): WitnessFetchResult {
                calls++
                return if (calls < 3) WitnessFetchResult.Retryable("HTTP 409")
                else WitnessFetchResult.Success(valid)
            }
        }

        // maxRetries = 2 allows 1 initial + 2 retries = 3 calls -> succeeds.
        val ok = KaspaWitnessFetcher.fetchVerifiedQuorum(
            txId = txId,
            address = ownAddr,
            expectedAmountSompi = 250_000_000L,
            client = client,
            policy = policy1,
            retryDelayMs = 25L,
            totalTimeoutMs = 2_000L,
            maxRetries = 2,
            delayFn = { delays += it }
        )
        assertEquals(listOf(valid), ok)
        assertEquals(3, calls)
        assertEquals(listOf(25L, 25L), delays)

        // maxRetries = 0 performs only 1 call with 0 delays -> fails cleanly.
        calls = 0
        delays.clear()
        val noRetry = KaspaWitnessFetcher.fetchVerifiedQuorum(
            txId = txId,
            address = ownAddr,
            expectedAmountSompi = 250_000_000L,
            client = client,
            policy = policy1,
            retryDelayMs = 25L,
            totalTimeoutMs = 2_000L,
            maxRetries = 0,
            delayFn = { delays += it }
        )
        assertTrue(noRetry.isEmpty())
        assertEquals(1, calls)
        assertTrue(delays.isEmpty())
    }
}
