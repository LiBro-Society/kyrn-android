package com.bitchat.android.kaspa

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.bitchat.android.kaspa.core.BalanceResponse
import com.bitchat.android.kaspa.core.FeeBucket
import com.bitchat.android.kaspa.core.FeeEstimateResponse
import com.bitchat.android.kaspa.core.KaspaAddress
import com.bitchat.android.kaspa.core.KaspaTransactionId
import com.bitchat.android.kaspa.core.KaspaWalletKey
import com.bitchat.android.kaspa.core.Outpoint
import com.bitchat.android.kaspa.core.PostTransactionResponse
import com.bitchat.android.kaspa.core.RawTransaction
import com.bitchat.android.kaspa.core.ScriptPublicKey
import com.bitchat.android.kaspa.core.TransactionAcceptanceResponse
import com.bitchat.android.kaspa.core.TransactionOutput
import com.bitchat.android.kaspa.core.TransactionResponse
import com.bitchat.android.kaspa.core.TransactionsCountResponse
import com.bitchat.android.kaspa.core.UtxoData
import com.bitchat.android.kaspa.core.UtxoEntry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.net.UnknownHostException

@RunWith(RobolectricTestRunner::class)
class KaspaWalletLedgerEdgeCasesTest {

    private class ScriptedApi(
        var utxos: MutableList<UtxoEntry> = mutableListOf(),
        var offlineError: Exception? = null,
        var getUtxosHook: (() -> Unit)? = null,
        var postHandler: ((RawTransaction) -> PostTransactionResponse)? = null
    ) : KaspaApi {
        val knownTxs = mutableMapOf<String, TransactionResponse>()
        val postedTxIds = mutableSetOf<String>()
        val getTransactionCalls = mutableMapOf<String, Int>()

        override suspend fun getBalance(address: String): BalanceResponse {
            offlineError?.let { throw it }
            return BalanceResponse(address, utxos.filter { it.address.equals(address, ignoreCase = true) }.sumOf { it.utxoEntry.amount })
        }

        override suspend fun getUtxos(address: String): List<UtxoEntry> {
            getUtxosHook?.invoke()
            offlineError?.let { throw it }
            return utxos.filter { it.address.equals(address, ignoreCase = true) }
        }

        override suspend fun getFeeEstimate(): FeeEstimateResponse {
            offlineError?.let { throw it }
            return FeeEstimateResponse(FeeBucket(100.0, 1.0), listOf(FeeBucket(100.0, 2.0)), listOf(FeeBucket(100.0, 5.0)))
        }

        override suspend fun getVirtualDaaScore(): Long = 10_000L

        override suspend fun getTransaction(txId: String): TransactionResponse? {
            val clean = txId.lowercase()
            getTransactionCalls[clean] = (getTransactionCalls[clean] ?: 0) + 1
            knownTxs[clean]?.let { return it }
            if (clean !in postedTxIds) {
                val matching = utxos.filter { it.outpoint.transactionId.equals(clean, ignoreCase = true) }
                if (matching.isNotEmpty()) {
                    return TransactionResponse(
                        transactionId = clean,
                        inputsOrNull = emptyList(),
                        outputs = matching.map { u ->
                            TransactionOutput(
                                amount = u.utxoEntry.amount,
                                scriptPublicKey = u.utxoEntry.scriptPublicKey.scriptPublicKey,
                                scriptPublicKeyAddress = u.address,
                                index = u.outpoint.index,
                                scriptPublicKeyType = "pubkey"
                            )
                        },
                        blockTime = 1_000L,
                        payload = null,
                        isAccepted = true
                    )
                }
            }
            return null
        }

        override suspend fun getTransactionAcceptance(txId: String): TransactionAcceptanceResponse? =
            knownTxs[txId.lowercase()]?.let { TransactionAcceptanceResponse(it.isAccepted, it.transactionId) }

        override suspend fun getTransactions(address: String, limit: Int): List<TransactionResponse> = knownTxs.values.toList()

        override suspend fun getTransactionsCount(address: String): TransactionsCountResponse = TransactionsCountResponse(knownTxs.size)

        override suspend fun postTransaction(transaction: RawTransaction): PostTransactionResponse {
            offlineError?.let { throw it }
            val txId = KaspaTransactionId.compute(transaction).lowercase()
            postedTxIds += txId
            postHandler?.let { return it(transaction) }
            knownTxs[txId] = TransactionResponse(txId, emptyList(), emptyList(), System.currentTimeMillis(), null, isAccepted = false)
            return PostTransactionResponse(txId)
        }
    }

    private val testSeedHex = "11".repeat(32)
    private val recipientAddr = KaspaWalletKey.fromWalletSeedHex("22".repeat(32))!!.address

    @Test
    fun `24h ceiling skipping an active own parent settles with UNCERTAIN instead of SPENT_ELSEWHERE`() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val db = KaspaDatabase.createInMemoryForTests(ctx)
        val wallet = KaspaWalletKey.fromWalletSeedHex(testSeedHex)!!
        val spk = KaspaAddress.getScriptPublicKey(wallet.address)
        val coin1 = UtxoEntry(wallet.address, Outpoint("11".repeat(32), 0), UtxoData(200_000_000L, ScriptPublicKey(spk), 5000, false))
        val coin2 = UtxoEntry(wallet.address, Outpoint("12".repeat(32), 0), UtxoData(100_000_000L, ScriptPublicKey(spk), 5001, false))
        val api = ScriptedApi(mutableListOf(coin1))
        var clock = 10_000_000L
        val engine = KaspaWalletEngine(db, api, { wallet }, nowMs = { clock }, lookupCheckDelayMs = 0L, orphanWaitDelayMs = 0L)
        engine.refresh().getOrThrow()

        val parent = (engine.sendPayment(recipientAddr, 100_000_000L) as SendOutcome.Sent).record
        clock += 1_000L
        api.utxos += coin2
        engine.refresh().getOrThrow()

        val child = (engine.sendPayment(recipientAddr, 150_000_000L) as SendOutcome.Sent).record
        val childBroadcastAt = child.broadcastAtMs!!

        // Parent becomes NOT_CONFIRMED (still an active own parent whose change isn't listed);
        // after 24h ceiling skips parent wait, child still has coin2 live -> must settle UNCERTAIN, never SPENT_ELSEWHERE.
        api.knownTxs.clear()
        api.utxos.clear()
        api.utxos += coin2
        KaspaPaymentLedger(db, nowMs = { clock }).putForTests(
            parent.copy(
                status = PaymentStatus.NOT_CONFIRMED,
                broadcastAtMs = childBroadcastAt + 60_000L,
                updatedAtMs = clock
            )
        )
        clock = childBroadcastAt + KaspaWalletEngine.NOT_CONFIRMED_EXPIRY_MS + 1_000L
        engine.refresh().getOrThrow()

        assertEquals(PaymentStatus.NOT_CONFIRMED, db.getPaymentByTxId(parent.txId)!!.status)
        val settled = db.getPaymentByTxId(child.txId)!!
        assertEquals(PaymentStatus.EXPIRED, settled.status)
        assertEquals(PaymentEndReason.UNCERTAIN, settled.endReason)
        assertEquals(KaspaWalletEngine.UNCERTAIN_EXPIRY_MESSAGE, settled.statusDetail)
        assertFalse(KaspaPaymentLifecycle.canMakeNewPayment(settled))
        assertEquals(KaspaWalletEngine.UNCERTAIN_EXPIRY_MESSAGE, KaspaPaymentLifecycle.statusDescription(settled))
        assertEquals(coin2.utxoEntry.amount, engine.state.value.balanceSompi)
    }

    @Test
    fun `wipe after postTransaction may have reached node returns OutcomeUnknown instead of Failed`() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val db = KaspaDatabase.createInMemoryForTests(ctx)
        val wallet = KaspaWalletKey.fromWalletSeedHex(testSeedHex)!!
        val spk = KaspaAddress.getScriptPublicKey(wallet.address)
        val coin = UtxoEntry(wallet.address, Outpoint("21".repeat(32), 0), UtxoData(1_000_000_000L, ScriptPublicKey(spk), 5000, false))
        val api = ScriptedApi(mutableListOf(coin))
        var clock = 20_000_000L
        val engine = KaspaWalletEngine(db, api, { wallet }, nowMs = { clock }, lookupCheckDelayMs = 0L, orphanWaitDelayMs = 0L)
        engine.refresh().getOrThrow()

        // Fire wipe right while postTransaction is running (node may already have received tx bytes).
        api.postHandler = { tx ->
            Thread {
                runBlocking { engine.wipe(database = db, lockTimeoutMs = 5L) }
            }.apply {
                start()
                join()
            }
            val id = KaspaTransactionId.compute(tx).lowercase()
            PostTransactionResponse(id)
        }

        val afterPostOutcome = engine.sendPayment(recipientAddr, 100_000_000L)
        assertTrue(
            "Expected OutcomeUnknown when wiped after postTransaction, got $afterPostOutcome",
            afterPostOutcome is SendOutcome.OutcomeUnknown
        )

        // Contrast: wipe before postTransaction is ever called still returns Failed("Wallet wiped").
        val coin2 = UtxoEntry(wallet.address, Outpoint("22".repeat(32), 0), UtxoData(1_000_000_000L, ScriptPublicKey(spk), 5001, false))
        api.utxos = mutableListOf(coin2)
        api.postHandler = null
        api.getUtxosHook = {
            Thread {
                runBlocking { engine.wipe(database = db, lockTimeoutMs = 5L) }
            }.apply {
                start()
                join()
            }
        }
        val beforePostOutcome = engine.sendPayment(recipientAddr, 100_000_000L)
        assertTrue(
            "Expected Failed when wiped before postTransaction, got $beforePostOutcome",
            beforePostOutcome is SendOutcome.Failed
        )
    }

    @Test
    fun `dependency failure preserves leftPhoneAtMs or handedOffAtMs and moves to EXPIRED UNCERTAIN`() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val db = KaspaDatabase.createInMemoryForTests(ctx)
        val wallet = KaspaWalletKey.fromWalletSeedHex(testSeedHex)!!
        val spk = KaspaAddress.getScriptPublicKey(wallet.address)
        val coin = UtxoEntry(wallet.address, Outpoint("31".repeat(32), 0), UtxoData(2_000_000_000L, ScriptPublicKey(spk), 5000, false))
        val api = ScriptedApi(mutableListOf(coin))
        var clock = 30_000_000L
        val ledger = KaspaPaymentLedger(db, nowMs = { clock })
        val engine = KaspaWalletEngine(db, api, { wallet }, nowMs = { clock }, lookupCheckDelayMs = 0L, orphanWaitDelayMs = 0L, ledger = ledger)
        engine.refresh().getOrThrow()

        api.offlineError = UnknownHostException("offline")
        val parent = (engine.sendPayment(recipientAddr, 100_000_000L) as SendOutcome.QueuedOffline).record
        clock += 1_000L
        val handedOffChild = (engine.sendPayment(recipientAddr, 100_000_000L) as SendOutcome.QueuedOffline).record
        clock += 1_000L
        val leftPhoneChild = (engine.sendPayment(recipientAddr, 100_000_000L) as SendOutcome.QueuedOffline).record
        clock += 1_000L
        val neverLeftChild = (engine.sendPayment(recipientAddr, 100_000_000L) as SendOutcome.QueuedOffline).record

        // Make all three children depend on parent's change (or parent failed directly -> test dependency cascades cleanly).
        ledger.putForTests(handedOffChild.copy(inputOutpoints = listOf("${parent.txId}:1")))
        ledger.putForTests(leftPhoneChild.copy(inputOutpoints = listOf("${parent.txId}:1")))
        ledger.putForTests(neverLeftChild.copy(inputOutpoints = listOf("${parent.txId}:1")))

        clock += 500L
        ledger.markHandedOff(handedOffChild.txId, atMs = clock)
        ledger.markLeftPhone(leftPhoneChild.txId, atMs = clock)

        // Parent cleanly rejects when back online -> dependent offline children are settled via markDependencyFailedLocked.
        api.offlineError = null
        api.postHandler = { tx ->
            val id = KaspaTransactionId.compute(tx).lowercase()
            if (id == parent.txId) throw KaspaHttpException(400, "Rejected: clean reject")
            PostTransactionResponse(id)
        }
        clock += 1_000L
        engine.refresh().getOrThrow()

        val handedOffAfter = db.getPaymentByTxId(handedOffChild.txId)!!
        assertEquals(PaymentStatus.EXPIRED, handedOffAfter.status)
        assertEquals(PaymentEndReason.UNCERTAIN, handedOffAfter.endReason)
        assertEquals(KaspaWalletEngine.UNCERTAIN_EXPIRY_MESSAGE, handedOffAfter.statusDetail)
        assertNotNull(handedOffAfter.handedOffAtMs)
        assertFalse(KaspaPaymentLifecycle.canMakeNewPayment(handedOffAfter))

        val leftPhoneAfter = db.getPaymentByTxId(leftPhoneChild.txId)!!
        assertEquals(PaymentStatus.EXPIRED, leftPhoneAfter.status)
        assertEquals(PaymentEndReason.UNCERTAIN, leftPhoneAfter.endReason)
        assertEquals(KaspaWalletEngine.UNCERTAIN_EXPIRY_MESSAGE, leftPhoneAfter.statusDetail)
        assertNotNull(leftPhoneAfter.leftPhoneAtMs)
        assertFalse(KaspaPaymentLifecycle.canMakeNewPayment(leftPhoneAfter))

        val neverLeftAfter = db.getPaymentByTxId(neverLeftChild.txId)!!
        assertEquals(PaymentStatus.FAILED, neverLeftAfter.status)
        assertEquals(PaymentEndReason.DEPENDENCY, neverLeftAfter.endReason)
        assertNull(neverLeftAfter.leftPhoneAtMs)
        assertNull(neverLeftAfter.handedOffAtMs)
        assertTrue(KaspaPaymentLifecycle.canMakeNewPayment(neverLeftAfter))
    }

    @Test
    fun `late landing polls UNCERTAIN rows at most once per hour for 7 days and moves found tx to ACCEPTED or CONFIRMED`() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val db = KaspaDatabase.createInMemoryForTests(ctx)
        val wallet = KaspaWalletKey.fromWalletSeedHex(testSeedHex)!!
        val spk = KaspaAddress.getScriptPublicKey(wallet.address)
        val baseCoin = UtxoEntry(wallet.address, Outpoint("40".repeat(32), 0), UtxoData(1_000_000_000L, ScriptPublicKey(spk), 5000, false))
        val api = ScriptedApi(mutableListOf(baseCoin))
        var clock = 1_000_000_000L
        val publishedTips = mutableListOf<String>()
        val ledger = KaspaPaymentLedger(db, nowMs = { clock })
        val engine = KaspaWalletEngine(
            db = db,
            api = api,
            walletProvider = { wallet },
            onTipAccepted = { rec ->
                publishedTips += rec.txId
                true
            },
            nowMs = { clock },
            lookupCheckDelayMs = 0L,
            ledger = ledger
        )

        val expUncertainId = "41".repeat(32)
        val failUncertainId = "42".repeat(32)
        val staleOver7dId = "43".repeat(32)
        val spkCoinInput1 = "${"51".repeat(32)}:0"
        val spkCoinInput2 = "${"52".repeat(32)}:0"
        val spkCoinInput3 = "${"53".repeat(32)}:0"

        val expChangeUtxo = UtxoEntry(
            address = wallet.address,
            outpoint = Outpoint(expUncertainId, 1),
            utxoEntry = UtxoData(50_000_000L, ScriptPublicKey(spk), blockDaaScore = 0L, isCoinbase = false)
        )
        ledger.putForTests(
            PaymentRecord(
                id = "exp-uncertain",
                txId = expUncertainId,
                fromAddress = wallet.address,
                toAddress = recipientAddr,
                amountSompi = 100_000_000L,
                feeSompi = 1_000L,
                status = PaymentStatus.EXPIRED,
                statusDetail = KaspaWalletEngine.UNCERTAIN_EXPIRY_MESSAGE,
                endReason = PaymentEndReason.UNCERTAIN,
                inputOutpoints = listOf(spkCoinInput1),
                tipPostId = "post-late",
                tipRecipientPubkey = "aa".repeat(32),
                changeUtxo = expChangeUtxo,
                createdAtMs = clock - 26 * 60 * 60_000L,
                updatedAtMs = clock - 1_000L,
                leftPhoneAtMs = clock - 25 * 60 * 60_000L,
                broadcastAtMs = clock - 25 * 60 * 60_000L
            )
        )
        ledger.putForTests(
            PaymentRecord(
                id = "fail-uncertain",
                txId = failUncertainId,
                fromAddress = wallet.address,
                toAddress = recipientAddr,
                amountSompi = 100_000_000L,
                feeSompi = 1_000L,
                status = PaymentStatus.FAILED,
                statusDetail = KaspaWalletEngine.UNCERTAIN_EXPIRY_MESSAGE,
                endReason = PaymentEndReason.UNCERTAIN,
                inputOutpoints = listOf(spkCoinInput2),
                createdAtMs = clock - 12 * 60 * 60_000L,
                updatedAtMs = clock - 1_000L,
                leftPhoneAtMs = clock - 12 * 60 * 60_000L,
                broadcastAtMs = clock - 12 * 60 * 60_000L
            )
        )
        ledger.putForTests(
            PaymentRecord(
                id = "stale-uncertain",
                txId = staleOver7dId,
                fromAddress = wallet.address,
                toAddress = recipientAddr,
                amountSompi = 100_000_000L,
                feeSompi = 1_000L,
                status = PaymentStatus.EXPIRED,
                statusDetail = KaspaWalletEngine.UNCERTAIN_EXPIRY_MESSAGE,
                endReason = PaymentEndReason.UNCERTAIN,
                inputOutpoints = listOf(spkCoinInput3),
                createdAtMs = clock - 8L * 24 * 60 * 60_000L,
                updatedAtMs = clock - 7L * 24 * 60 * 60_000L - 1_000L,
                leftPhoneAtMs = clock - 8L * 24 * 60 * 60_000L,
                broadcastAtMs = clock - 8L * 24 * 60 * 60_000L
            )
        )

        // First refresh checks recent UNCERTAIN rows once; stale (> 7d) row is skipped completely.
        engine.refresh().getOrThrow()
        assertEquals(1, api.getTransactionCalls[expUncertainId] ?: 0)
        assertEquals(1, api.getTransactionCalls[failUncertainId] ?: 0)
        assertEquals(0, api.getTransactionCalls[staleOver7dId] ?: 0)

        // Within 1 hour: rate-limited (no extra getTransaction calls even if tx now appears).
        clock += 30 * 60_000L
        api.knownTxs[expUncertainId] = TransactionResponse(expUncertainId, emptyList(), emptyList(), clock, null, isAccepted = true, acceptingBlockTime = null)
        api.knownTxs[failUncertainId] = TransactionResponse(failUncertainId, emptyList(), emptyList(), clock, null, isAccepted = true, acceptingBlockTime = clock)
        engine.refresh().getOrThrow()
        assertEquals(1, api.getTransactionCalls[expUncertainId] ?: 0)
        assertEquals(1, api.getTransactionCalls[failUncertainId] ?: 0)
        assertEquals(PaymentStatus.EXPIRED, db.getPaymentByTxId(expUncertainId)!!.status)
        assertEquals(PaymentStatus.FAILED, db.getPaymentByTxId(failUncertainId)!!.status)

        // Past 1 hour: picks up both late-landing txs -> ACCEPTED and CONFIRMED with endReason cleared and tip published.
        clock += 31 * 60_000L
        engine.refresh().getOrThrow()
        assertEquals(2, api.getTransactionCalls[expUncertainId] ?: 0)
        assertEquals(2, api.getTransactionCalls[failUncertainId] ?: 0)

        val landedAccepted = db.getPaymentByTxId(expUncertainId)!!
        assertEquals(PaymentStatus.ACCEPTED, landedAccepted.status)
        assertNull(landedAccepted.endReason)
        assertNull(landedAccepted.statusDetail)
        // late landing must not grant a fresh 30-minute pending-change grace window.
        assertEquals(landedAccepted.broadcastAtMs, landedAccepted.acceptedAtMs)
        assertTrue(clock - landedAccepted.acceptedAtMs!! > KaspaWalletEngine.CONFIRMED_PARENT_GRACE_MS)
        assertFalse(
            engine.state.value.spendableUtxos.any {
                KaspaWalletEngine.outpointKey(it.outpoint) == KaspaWalletEngine.outpointKey(expChangeUtxo.outpoint)
            }
        )
        assertTrue(landedAccepted.tipPublished)
        assertEquals(listOf(expUncertainId), publishedTips)

        val landedConfirmed = db.getPaymentByTxId(failUncertainId)!!
        assertEquals(PaymentStatus.CONFIRMED, landedConfirmed.status)
        assertNull(landedConfirmed.endReason)
        assertNull(landedConfirmed.statusDetail)
        assertEquals(landedConfirmed.broadcastAtMs, landedConfirmed.acceptedAtMs)
        assertTrue(clock - landedConfirmed.acceptedAtMs!! > KaspaWalletEngine.CONFIRMED_PARENT_GRACE_MS)
    }

    @Test
    fun `flush orphan wait keeps leftPhoneAtMs and broadcastAtMs so failing parent yields UNCERTAIN`() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val db = KaspaDatabase.createInMemoryForTests(ctx)
        try {
            val wallet = KaspaWalletKey.fromWalletSeedHex(testSeedHex)!!
            val spk = KaspaAddress.getScriptPublicKey(wallet.address)
            val coin = UtxoEntry(wallet.address, Outpoint("71".repeat(32), 0), UtxoData(300_000_000L, ScriptPublicKey(spk), 5000, false))
            val api = ScriptedApi(mutableListOf(coin))
            var clock = 40_000_000L
            val ledger = KaspaPaymentLedger(db, nowMs = { clock })
            val engine = KaspaWalletEngine(db, api, { wallet }, nowMs = { clock }, lookupCheckDelayMs = 0L, orphanWaitDelayMs = 0L, ledger = ledger)
            engine.refresh().getOrThrow()

            api.offlineError = UnknownHostException("offline")
            val parent = (engine.sendPayment(recipientAddr, 50_000_000L) as SendOutcome.QueuedOffline).record
            clock += 1_000L
            val child = (engine.sendPayment(recipientAddr, 50_000_000L) as SendOutcome.QueuedOffline).record

            // On reconnect, parent reaches mempool (SENT, change not listed in getUtxos yet);
            // child also calls postTransaction and gets 400 orphan.
            api.offlineError = null
            api.utxos.clear()
            api.postHandler = { tx ->
                val id = KaspaTransactionId.compute(tx).lowercase()
                if (id == parent.txId) {
                    PostTransactionResponse(id)
                } else {
                    throw KaspaHttpException(400, "transaction $id is an orphan where orphan is disallowed")
                }
            }
            clock += 5_000L
            engine.refresh().getOrThrow()

            val childWaiting = db.getPaymentByTxId(child.txId)!!
            assertEquals(PaymentStatus.SIGNED_OFFLINE, childWaiting.status)
            assertEquals("Waiting for parent transaction", childWaiting.statusDetail)
            assertNotNull("child leftPhoneAtMs must remain set after postTransaction", childWaiting.leftPhoneAtMs)
            assertNotNull("child broadcastAtMs must remain set after postTransaction", childWaiting.broadcastAtMs)

            // If parent later fails, child must become EXPIRED(UNCERTAIN) with pay-again disabled (never DEPENDENCY).
            ledger.putForTests(
                db.getPaymentByTxId(parent.txId)!!.copy(
                    status = PaymentStatus.FAILED,
                    endReason = PaymentEndReason.REJECTED_AFTER_LEAVING,
                    rawTxJson = null,
                    statusDetail = "Rejected",
                    updatedAtMs = clock
                )
            )
            clock += 5_000L
            engine.refresh().getOrThrow()

            val childAfter = db.getPaymentByTxId(child.txId)!!
            assertEquals(PaymentStatus.EXPIRED, childAfter.status)
            assertEquals(PaymentEndReason.UNCERTAIN, childAfter.endReason)
            assertFalse(KaspaPaymentLifecycle.canMakeNewPayment(childAfter))
        } finally {
            db.close()
        }
    }

    @Test
    fun `http 408 and 429 on send and flush move to OUTCOME_UNKNOWN with holds kept`() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val db = KaspaDatabase.createInMemoryForTests(ctx)
        try {
            val wallet = KaspaWalletKey.fromWalletSeedHex(testSeedHex)!!
            val spk = KaspaAddress.getScriptPublicKey(wallet.address)
            val coin1 = UtxoEntry(wallet.address, Outpoint("72".repeat(32), 0), UtxoData(500_000_000L, ScriptPublicKey(spk), 5000, false))
            val coin2 = UtxoEntry(wallet.address, Outpoint("73".repeat(32), 0), UtxoData(500_000_000L, ScriptPublicKey(spk), 5001, false))
            val api = ScriptedApi(mutableListOf(coin1, coin2))
            var clock = 50_000_000L
            val engine = KaspaWalletEngine(db, api, { wallet }, nowMs = { clock }, lookupCheckDelayMs = 0L, orphanWaitDelayMs = 0L)
            engine.refresh().getOrThrow()

            // Online send getting HTTP 408 must become OUTCOME_UNKNOWN with coin1 held.
            api.postHandler = { throw KaspaHttpException(408, "request timeout") }
            val outcome408 = engine.sendPayment(recipientAddr, 400_000_000L)
            assertTrue("Expected OutcomeUnknown for 408, got $outcome408", outcome408 is SendOutcome.OutcomeUnknown)
            val rec408 = (outcome408 as SendOutcome.OutcomeUnknown).record
            assertEquals(PaymentStatus.OUTCOME_UNKNOWN, rec408.status)
            assertFalse(KaspaPaymentLifecycle.canMakeNewPayment(rec408))

            // Offline queue + flush getting HTTP 429 must also move to OUTCOME_UNKNOWN with coin2 held.
            api.offlineError = UnknownHostException("offline")
            val queued = (engine.sendPayment(recipientAddr, 400_000_000L) as SendOutcome.QueuedOffline).record
            api.offlineError = null
            api.postHandler = { throw KaspaHttpException(429, "rate limited") }
            clock += 5_000L
            engine.refresh().getOrThrow()

            val flushed429 = db.getPaymentByTxId(queued.txId)!!
            assertEquals(PaymentStatus.OUTCOME_UNKNOWN, flushed429.status)
            assertFalse(KaspaPaymentLifecycle.canMakeNewPayment(flushed429))
            assertTrue(db.getActiveHeldKeys(clock).contains(KaspaWalletEngine.outpointKey(coin2.outpoint)))
        } finally {
            db.close()
        }
    }

    @Test
    fun `loadSnapshotFromDisk shows zero balance after offline sweep instead of stale cached balance`() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val db = KaspaDatabase.createInMemoryForTests(ctx)
        try {
            val wallet = KaspaWalletKey.fromWalletSeedHex(testSeedHex)!!
            val spk = KaspaAddress.getScriptPublicKey(wallet.address)
            val coin = UtxoEntry(wallet.address, Outpoint("74".repeat(32), 0), UtxoData(1_000_000_000L, ScriptPublicKey(spk), 5000, false))
            val api = ScriptedApi(mutableListOf(coin))
            var clock = 60_000_000L
            val engine1 = KaspaWalletEngine(db, api, { wallet }, nowMs = { clock }, lookupCheckDelayMs = 0L)
            engine1.refresh().getOrThrow()
            assertEquals(1_000_000_000L, db.getWalletState(wallet.address)!!.cachedBalanceSompi)

            // Sweep almost the entire coin offline so change is folded into fee (changeUtxo == null) and spendable becomes empty.
            api.offlineError = UnknownHostException("offline")
            val swept = (engine1.sendPayment(recipientAddr, 999_820_000L, feeRateOverride = 100L) as SendOutcome.QueuedOffline).record
            assertNull(swept.changeUtxo)
            assertEquals(0L, engine1.state.value.balanceSompi)

            // Restart on new engine offline: loadSnapshotFromDisk must report 0L, not 1_000_000_000L.
            val engine2 = KaspaWalletEngine(db, api, { wallet }, nowMs = { clock }, lookupCheckDelayMs = 0L)
            engine2.loadSnapshotFromDisk()
            assertEquals(0L, engine2.state.value.balanceSompi)
            assertTrue(engine2.state.value.spendableUtxos.isEmpty())
        } finally {
            db.close()
        }
    }

    @Test
    fun `child spending missing REJECTED_AFTER_LEAVING parent output and live coin settles UNCERTAIN`() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val db = KaspaDatabase.createInMemoryForTests(ctx)
        try {
            val wallet = KaspaWalletKey.fromWalletSeedHex(testSeedHex)!!
            val spk = KaspaAddress.getScriptPublicKey(wallet.address)
            val coinLive = UtxoEntry(wallet.address, Outpoint("75".repeat(32), 0), UtxoData(100_000_000L, ScriptPublicKey(spk), 5000, false))
            val api = ScriptedApi(mutableListOf(coinLive))
            var clock = 70_000_000L
            val ledger = KaspaPaymentLedger(db, nowMs = { clock })
            val engine = KaspaWalletEngine(db, api, { wallet }, nowMs = { clock }, lookupCheckDelayMs = 0L, orphanWaitDelayMs = 0L, ledger = ledger)

            val parentTxId = "76".repeat(32)
            ledger.putForTests(
                PaymentRecord(
                    id = "p-ral",
                    txId = parentTxId,
                    fromAddress = wallet.address,
                    toAddress = recipientAddr,
                    amountSompi = 100_000_000L,
                    feeSompi = 2_000L,
                    status = PaymentStatus.FAILED,
                    endReason = PaymentEndReason.REJECTED_AFTER_LEAVING,
                    statusDetail = "Rejected",
                    inputOutpoints = listOf("${"77".repeat(32)}:0"),
                    createdAtMs = clock - 10_000L,
                    updatedAtMs = clock - 5_000L,
                    broadcastAtMs = clock - 10_000L,
                    leftPhoneAtMs = clock - 10_000L
                )
            )
            val childTxId = "78".repeat(32)
            ledger.putForTests(
                PaymentRecord(
                    id = "c-ral",
                    txId = childTxId,
                    fromAddress = wallet.address,
                    toAddress = recipientAddr,
                    amountSompi = 150_000_000L,
                    feeSompi = 2_000L,
                    status = PaymentStatus.SENT,
                    inputOutpoints = listOf("$parentTxId:1", KaspaWalletEngine.outpointKey(coinLive.outpoint)),
                    createdAtMs = clock,
                    updatedAtMs = clock,
                    broadcastAtMs = clock,
                    leftPhoneAtMs = clock
                )
            )

            clock += KaspaWalletEngine.UNKNOWN_GRACE_PERIOD_MS + 1_000L
            engine.refresh().getOrThrow()

            val settled = db.getPaymentByTxId(childTxId)!!
            assertEquals(PaymentStatus.EXPIRED, settled.status)
            assertEquals(PaymentEndReason.UNCERTAIN, settled.endReason)
            assertFalse(KaspaPaymentLifecycle.canMakeNewPayment(settled))
        } finally {
            db.close()
        }
    }

    @Test
    fun `recreated terminal txId keeps handedOffAtMs when orphan settleNotFound runs`() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val db = KaspaDatabase.createInMemoryForTests(ctx)
        try {
            val wallet = KaspaWalletKey.fromWalletSeedHex(testSeedHex)!!
            val spk = KaspaAddress.getScriptPublicKey(wallet.address)
            val coin = UtxoEntry(wallet.address, Outpoint("79".repeat(32), 0), UtxoData(1_000_000_000L, ScriptPublicKey(spk), 5000, false))
            val api = ScriptedApi(mutableListOf(coin))
            var clock = 80_000_000L
            val ledger = KaspaPaymentLedger(db, nowMs = { clock })
            val engine = KaspaWalletEngine(db, api, { wallet }, nowMs = { clock }, lookupCheckDelayMs = 0L, orphanWaitDelayMs = 0L, ledger = ledger)
            engine.refresh().getOrThrow()

            // Deterministically queue the transaction offline, mark handed off, and fail it cleanly once.
            api.offlineError = UnknownHostException("offline")
            val firstQueued = (engine.sendPayment(recipientAddr, 100_000_000L, feeRateOverride = 100L) as SendOutcome.QueuedOffline).record
            ledger.markHandedOff(firstQueued.txId, atMs = clock + 1_000L)
            ledger.transition(firstQueued.txId, PaymentStatus.FAILED, reason = PaymentEndReason.CLEAN_REJECT) {
                it.copy(rawTxJson = null, statusDetail = "previous reject", updatedAtMs = clock + 2_000L)
            }

            // Re-send same payment online -> ledger.create recreates same txId preserving prior handedOffAtMs.
            // postTransaction drops coin from chain UTXOs and throws orphan rejection -> settleNotFoundLocked must see handedOffAtMs != null.
            api.offlineError = null
            clock += 5_000L
            api.postHandler = { tx ->
                api.utxos.clear()
                val id = KaspaTransactionId.compute(tx).lowercase()
                throw KaspaHttpException(400, "transaction $id is an orphan where orphan is disallowed")
            }
            val outcome = engine.sendPayment(recipientAddr, 100_000_000L, feeRateOverride = 100L)
            assertTrue("Expected OutcomeUnknown on orphan after inputs disappeared, got $outcome", outcome is SendOutcome.OutcomeUnknown)
            val rec = (outcome as SendOutcome.OutcomeUnknown).record
            assertEquals(PaymentStatus.NOT_CONFIRMED, rec.status)
            assertNotNull("handedOffAtMs must be preserved on settled record", rec.handedOffAtMs)
            assertNotNull(db.getPaymentByTxId(firstQueued.txId)!!.handedOffAtMs)
        } finally {
            db.close()
        }
    }

    @Test
    fun `notConfirmed row without rawTxJson and live inputs expires UNCERTAIN after 24h`() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val db = KaspaDatabase.createInMemoryForTests(ctx)
        try {
            val wallet = KaspaWalletKey.fromWalletSeedHex(testSeedHex)!!
            val spk = KaspaAddress.getScriptPublicKey(wallet.address)
            val coin = UtxoEntry(wallet.address, Outpoint("80".repeat(32), 0), UtxoData(500_000_000L, ScriptPublicKey(spk), 5000, false))
            val api = ScriptedApi(mutableListOf(coin))
            var clock = 90_000_000L
            val ledger = KaspaPaymentLedger(db, nowMs = { clock })
            val engine = KaspaWalletEngine(db, api, { wallet }, nowMs = { clock }, lookupCheckDelayMs = 0L, ledger = ledger)

            val txId = "81".repeat(32)
            ledger.putForTests(
                PaymentRecord(
                    id = "nc-no-raw",
                    txId = txId,
                    fromAddress = wallet.address,
                    toAddress = recipientAddr,
                    amountSompi = 100_000_000L,
                    feeSompi = 2_000L,
                    status = PaymentStatus.NOT_CONFIRMED,
                    statusDetail = SendOutcomeUnknownException.MESSAGE,
                    rawTxJson = null,
                    inputOutpoints = listOf(KaspaWalletEngine.outpointKey(coin.outpoint)),
                    createdAtMs = clock,
                    updatedAtMs = clock,
                    broadcastAtMs = clock,
                    leftPhoneAtMs = clock
                )
            )

            clock += 12 * 60 * 60_000L
            engine.refresh().getOrThrow()
            assertEquals(PaymentStatus.NOT_CONFIRMED, db.getPaymentByTxId(txId)!!.status)
            assertEquals(0L, engine.state.value.balanceSompi)

            clock += 12 * 60 * 60_000L + 1_000L
            engine.refresh().getOrThrow()
            val expired = db.getPaymentByTxId(txId)!!
            assertEquals(PaymentStatus.EXPIRED, expired.status)
            assertEquals(PaymentEndReason.UNCERTAIN, expired.endReason)
            assertFalse(KaspaPaymentLifecycle.canMakeNewPayment(expired))
            assertEquals(coin.utxoEntry.amount, engine.state.value.balanceSompi)
        } finally {
            db.close()
        }
    }

    @Test
    fun `three-deep offline chain with equal createdAtMs fails grandchild in single refresh`() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val db = KaspaDatabase.createInMemoryForTests(ctx)
        try {
            val wallet = KaspaWalletKey.fromWalletSeedHex(testSeedHex)!!
            val spk = KaspaAddress.getScriptPublicKey(wallet.address)
            val coin1 = UtxoEntry(wallet.address, Outpoint("82".repeat(32), 0), UtxoData(1_000_000_000L, ScriptPublicKey(spk), 5000, false))
            val coinExtra = UtxoEntry(wallet.address, Outpoint("83".repeat(32), 0), UtxoData(100_000_000L, ScriptPublicKey(spk), 5001, false))
            val api = ScriptedApi(mutableListOf(coin1))
            var clock = 100_000_000L
            val ledger = KaspaPaymentLedger(db, nowMs = { clock })
            val engine = KaspaWalletEngine(db, api, { wallet }, nowMs = { clock }, lookupCheckDelayMs = 0L, orphanWaitDelayMs = 0L, ledger = ledger)
            engine.refresh().getOrThrow()

            // Create 3-tx offline chain all with the exact same createdAtMs; re-insert grandchild before child
            // so DB rowid returns grandchild before child on created_at_ms tie.
            api.offlineError = UnknownHostException("offline")
            val parent = (engine.sendPayment(recipientAddr, 100_000_000L, feeRateOverride = 100L) as SendOutcome.QueuedOffline).record
            val child = (engine.sendPayment(recipientAddr, 100_000_000L, feeRateOverride = 100L) as SendOutcome.QueuedOffline).record
            val grandchild = (engine.sendPayment(recipientAddr, 100_000_000L, feeRateOverride = 100L) as SendOutcome.QueuedOffline).record
            // Give grandchild an extra coin dependency check as well and put rows so grandchild appears first.
            val gcWithExtra = grandchild.copy(inputOutpoints = grandchild.inputOutpoints + KaspaWalletEngine.outpointKey(coinExtra.outpoint))
            db.wipeAll()
            db.replaceCachedUtxos(wallet.address, listOf(coin1, coinExtra), clock)
            ledger.putForTests(gcWithExtra)
            ledger.putForTests(child)
            ledger.putForTests(parent)

            api.offlineError = null
            api.utxos = mutableListOf(coin1, coinExtra)
            api.postHandler = { tx ->
                val id = KaspaTransactionId.compute(tx).lowercase()
                if (id == parent.txId) {
                    throw KaspaHttpException(400, "Rejected: clean policy validation failure")
                }
                PostTransactionResponse(id)
            }

            engine.refresh().getOrThrow()

            assertEquals(PaymentStatus.FAILED, db.getPaymentByTxId(parent.txId)!!.status)
            assertEquals(PaymentStatus.FAILED, db.getPaymentByTxId(child.txId)!!.status)
            assertEquals(PaymentStatus.FAILED, db.getPaymentByTxId(grandchild.txId)!!.status)
            assertEquals(PaymentEndReason.DEPENDENCY, db.getPaymentByTxId(grandchild.txId)!!.endReason)
            assertEquals(coin1.utxoEntry.amount + coinExtra.utxoEntry.amount, engine.state.value.balanceSompi)
        } finally {
            db.close()
        }
    }

    @Test
    fun `concurrent markHandedOff during settleNotFoundLocked prevents SPENT_ELSEWHERE`() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val db = KaspaDatabase.createInMemoryForTests(ctx)
        try {
            val wallet = KaspaWalletKey.fromWalletSeedHex(testSeedHex)!!
            val spk = KaspaAddress.getScriptPublicKey(wallet.address)
            val coin = UtxoEntry(wallet.address, Outpoint("84".repeat(32), 0), UtxoData(1_000_000_000L, ScriptPublicKey(spk), 5000, false))
            val api = ScriptedApi(mutableListOf(coin))
            var clock = 110_000_000L
            val ledger = KaspaPaymentLedger(db, nowMs = { clock })
            val engine = KaspaWalletEngine(db, api, { wallet }, nowMs = { clock }, lookupCheckDelayMs = 0L, orphanWaitDelayMs = 0L, ledger = ledger)
            engine.refresh().getOrThrow()

            api.offlineError = UnknownHostException("offline")
            val queued = (engine.sendPayment(recipientAddr, 100_000_000L, feeRateOverride = 100L) as SendOutcome.QueuedOffline).record
            assertNull(queued.handedOffAtMs)

            // During flush, after postTransaction fails with non-orphan 400, simulate GatewayService marking
            // the payment handed off while api.getUtxos() is in-flight and the coin is already gone on chain.
            api.offlineError = null
            api.utxos.clear()
            var postCalled = false
            api.postHandler = {
                postCalled = true
                throw KaspaHttpException(400, "Rejected: double spent on chain")
            }
            api.getUtxosHook = {
                if (postCalled) {
                    engine.markPaymentHandedOff(queued.txId, clock + 500L)
                }
            }
            clock += 5_000L
            engine.refresh().getOrThrow()

            val after = db.getPaymentByTxId(queued.txId)!!
            assertNotNull(after.handedOffAtMs)
            assertEquals(PaymentStatus.NOT_CONFIRMED, after.status)
            assertFalse("handed-off payment must never reopen pay-again as SPENT_ELSEWHERE", KaspaPaymentLifecycle.canMakeNewPayment(after))
        } finally {
            db.close()
        }
    }

    @Test
    fun `late landing of REJECTED_AFTER_LEAVING expires conflicting active repeat payment`() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val db = KaspaDatabase.createInMemoryForTests(ctx)
        try {
            val wallet = KaspaWalletKey.fromWalletSeedHex(testSeedHex)!!
            val spk = KaspaAddress.getScriptPublicKey(wallet.address)
            val coin1 = UtxoEntry(wallet.address, Outpoint("85".repeat(32), 0), UtxoData(500_000_000L, ScriptPublicKey(spk), 5000, false))
            val api = ScriptedApi(mutableListOf())
            var clock = 120_000_000L
            val ledger = KaspaPaymentLedger(db, nowMs = { clock })
            val engine = KaspaWalletEngine(db, api, { wallet }, nowMs = { clock }, lookupCheckDelayMs = 0L, ledger = ledger)

            val tx1 = "86".repeat(32)
            val tx2 = "87".repeat(32)
            val key1 = KaspaWalletEngine.outpointKey(coin1.outpoint)
            ledger.putForTests(
                PaymentRecord(
                    id = "ral-tx1",
                    txId = tx1,
                    fromAddress = wallet.address,
                    toAddress = recipientAddr,
                    amountSompi = 100_000_000L,
                    feeSompi = 2_000L,
                    status = PaymentStatus.FAILED,
                    endReason = PaymentEndReason.REJECTED_AFTER_LEAVING,
                    inputOutpoints = listOf(key1),
                    createdAtMs = clock - 10_000L,
                    updatedAtMs = clock - 5_000L,
                    broadcastAtMs = clock - 10_000L,
                    leftPhoneAtMs = clock - 10_000L
                )
            )
            // Suppose a conflicting active payment tx2 also existed on the same input.
            ledger.putForTests(
                PaymentRecord(
                    id = "repeat-tx2",
                    txId = tx2,
                    fromAddress = wallet.address,
                    toAddress = recipientAddr,
                    amountSompi = 100_000_000L,
                    feeSompi = 2_000L,
                    status = PaymentStatus.SENT,
                    inputOutpoints = listOf(key1),
                    createdAtMs = clock,
                    updatedAtMs = clock,
                    broadcastAtMs = clock,
                    leftPhoneAtMs = clock
                )
            )

            // tx1 actually landed on chain -> late-landing promotes tx1 to ACCEPTED and expires conflicting tx2 as SPENT_ELSEWHERE.
            api.knownTxs[tx1] = TransactionResponse(tx1, emptyList(), emptyList(), clock, null, isAccepted = true)
            clock += 2_000L
            engine.refresh().getOrThrow()

            assertEquals(PaymentStatus.ACCEPTED, db.getPaymentByTxId(tx1)!!.status)
            val conflictAfter = db.getPaymentByTxId(tx2)!!
            assertEquals(PaymentStatus.EXPIRED, conflictAfter.status)
            assertEquals(PaymentEndReason.SPENT_ELSEWHERE, conflictAfter.endReason)
            assertTrue(KaspaPaymentLifecycle.canMakeNewPayment(conflictAfter))
        } finally {
            db.close()
        }
    }
}
