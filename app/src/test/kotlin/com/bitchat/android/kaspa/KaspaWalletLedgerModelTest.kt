package com.bitchat.android.kaspa

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import com.bitchat.android.kaspa.core.BalanceResponse
import com.bitchat.android.kaspa.core.FeeBucket
import com.bitchat.android.kaspa.core.FeeEstimateResponse
import com.bitchat.android.kaspa.core.KaspaAddress
import com.bitchat.android.kaspa.core.KaspaTransactionId
import com.bitchat.android.kaspa.core.KaspaTransactionSigner
import com.bitchat.android.kaspa.core.KaspaWalletKey
import com.bitchat.android.kaspa.core.Outpoint
import com.bitchat.android.kaspa.core.PostTransactionResponse
import com.bitchat.android.kaspa.core.RawInput
import com.bitchat.android.kaspa.core.RawOutputWithVersion
import com.bitchat.android.kaspa.core.RawTransaction
import com.bitchat.android.kaspa.core.ScriptPublicKey
import com.bitchat.android.kaspa.core.ScriptPublicKeyWithVersion
import com.bitchat.android.kaspa.core.TransactionAcceptanceResponse
import com.bitchat.android.kaspa.core.TransactionOutput
import com.bitchat.android.kaspa.core.TransactionResponse
import com.bitchat.android.kaspa.core.TransactionsCountResponse
import com.bitchat.android.kaspa.core.UtxoData
import com.bitchat.android.kaspa.core.UtxoEntry
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.net.SocketTimeoutException
import java.net.UnknownHostException
import kotlin.random.Random

/**
 * Property-based model test over 300 seeded random sequences against a fake Kaspa chain
 * (UTXO set, mempool with orphan rejection, accept step, REST lag, 24h mempool eviction,
 * and an external wallet racing on the same keys).
 */
@RunWith(RobolectricTestRunner::class)
class KaspaWalletLedgerModelTest {

    private enum class PostMode {
        OK,
        DUPLICATE_OR_OK,
        ORPHAN_REJECT,
        CLEAN_400,
        LOST_500_ADMITTED,
        LOST_500_DROPPED,
        TIMEOUT_ADMITTED,
        NO_CONNECTION
    }

    private class FakeChainApi(
        private val wallet: KaspaWalletKey.DerivedWallet,
        private val recipientAddr: String,
        private val nowMs: () -> Long
    ) : KaspaApi {
        val liveUtxos = linkedMapOf<String, UtxoEntry>()
        val initialFundingTxs = linkedMapOf<String, TransactionResponse>()
        val mempool = linkedMapOf<String, RawTransaction>()
        val mempoolEnteredAt = mutableMapOf<String, Long>()
        val acceptedTxs = linkedMapOf<String, RawTransaction>()
        val acceptedAtMs = mutableMapOf<String, Long>()
        val acceptedBlockTime = mutableMapOf<String, Long?>()
        val spentOnChain = mutableSetOf<String>()
        val spentOnChainBy = mutableMapOf<String, String>()
        val spentInMempoolBy = mutableMapOf<String, String>()
        val everAdmittedToChainOrMempool = mutableSetOf<String>()
        val seenPostTxIds = mutableSetOf<String>()
        val allTxsSubmittedByAnySource = linkedMapOf<String, List<String>>()

        var networkDown = false
        var nextPostMode: PostMode = PostMode.OK
        var laggedUtxos: List<UtxoEntry>? = null
        val lagHiddenAcceptedTxIds = mutableSetOf<String>()

        fun reset(initialCoins: List<UtxoEntry>) {
            liveUtxos.clear()
            initialFundingTxs.clear()
            initialCoins.forEach { liveUtxos[outpointKey(it.outpoint)] = it }
            initialCoins.groupBy { it.outpoint.transactionId.lowercase() }.forEach { (txId, coins) ->
                initialFundingTxs[txId] = TransactionResponse(
                    transactionId = txId,
                    inputsOrNull = emptyList(),
                    outputs = coins.map { u ->
                        TransactionOutput(
                            amount = u.utxoEntry.amount,
                            scriptPublicKey = u.utxoEntry.scriptPublicKey.scriptPublicKey,
                            scriptPublicKeyAddress = u.address,
                            index = u.outpoint.index,
                            scriptPublicKeyType = "pubkey"
                        )
                    },
                    blockTime = nowMs(),
                    payload = null,
                    isAccepted = true
                )
            }
            mempool.clear()
            mempoolEnteredAt.clear()
            acceptedTxs.clear()
            acceptedAtMs.clear()
            acceptedBlockTime.clear()
            spentOnChain.clear()
            spentOnChainBy.clear()
            spentInMempoolBy.clear()
            everAdmittedToChainOrMempool.clear()
            seenPostTxIds.clear()
            allTxsSubmittedByAnySource.clear()
            networkDown = false
            nextPostMode = PostMode.OK
            laggedUtxos = null
            lagHiddenAcceptedTxIds.clear()
        }

        fun snapshotLagIfNeeded() {
            if (laggedUtxos == null) {
                laggedUtxos = liveUtxos.values.toList()
            }
        }

        fun clearLag() {
            laggedUtxos = null
            lagHiddenAcceptedTxIds.clear()
        }

        fun currentUtxosForCheck(address: String): List<UtxoEntry> =
            (laggedUtxos ?: liveUtxos.values.toList()).filter { it.address.equals(address, ignoreCase = true) }

        fun acceptMempoolTx(txId: String, withBlockTime: Boolean, lagRest: Boolean): Boolean {
            val clean = txId.lowercase()
            val tx = mempool[clean] ?: return false
            val inputKeys = tx.inputs.map { outpointKey(it.previousOutpoint) }
            if (!inputKeys.all { it in liveUtxos }) return false
            if (lagRest) {
                snapshotLagIfNeeded()
                lagHiddenAcceptedTxIds += clean
            } else {
                lagHiddenAcceptedTxIds.remove(clean)
            }
            mempool.remove(clean)
            mempoolEnteredAt.remove(clean)
            acceptedTxs[clean] = tx
            acceptedAtMs[clean] = nowMs()
            acceptedBlockTime[clean] = if (withBlockTime) nowMs() else null
            everAdmittedToChainOrMempool += clean
            inputKeys.forEach { k ->
                liveUtxos.remove(k)
                spentOnChain += k
                spentOnChainBy[k] = clean
                spentInMempoolBy.remove(k)
            }
            val createdOurCoins = mutableListOf<UtxoEntry>()
            val ourSpk = KaspaAddress.getScriptPublicKey(wallet.address)
            tx.outputs.forEachIndexed { idx, out ->
                if (out.scriptPublicKey.scriptPublicKey.equals(ourSpk, ignoreCase = true)) {
                    val u = UtxoEntry(
                        address = wallet.address,
                        outpoint = Outpoint(clean, idx),
                        utxoEntry = UtxoData(out.amount, ScriptPublicKey(ourSpk), 5010L, false)
                    )
                    liveUtxos[outpointKey(u.outpoint)] = u
                    createdOurCoins += u
                }
            }
            if (!lagRest && laggedUtxos != null) {
                val inputKeySet = inputKeys.toSet()
                val updated = laggedUtxos!!.filterNot { outpointKey(it.outpoint) in inputKeySet }.toMutableList()
                val existingKeys = updated.map { outpointKey(it.outpoint) }.toHashSet()
                createdOurCoins.forEach { coin ->
                    if (existingKeys.add(outpointKey(coin.outpoint))) {
                        updated += coin
                    }
                }
                laggedUtxos = updated
            }
            return true
        }

        fun expireOldMempool(olderThanMs: Long) {
            val toDrop = mempoolEnteredAt.entries
                .filter { nowMs() - it.value >= olderThanMs }
                .map { it.key }
            for (txId in toDrop) {
                val tx = mempool.remove(txId) ?: continue
                mempoolEnteredAt.remove(txId)
                tx.inputs.forEach { inp ->
                    val k = outpointKey(inp.previousOutpoint)
                    if (spentInMempoolBy[k] == txId) spentInMempoolBy.remove(k)
                }
            }
        }

        fun externalSpend(coin: UtxoEntry, acceptImmediately: Boolean): Boolean {
            val key = outpointKey(coin.outpoint)
            if (key !in liveUtxos) return false
            if (key in spentInMempoolBy) return false
            val recSpk = KaspaAddress.getScriptPublicKey(recipientAddr)
            val extRaw = RawTransaction(
                inputs = listOf(RawInput(coin.outpoint, "")),
                outputs = listOf(RawOutputWithVersion(coin.utxoEntry.amount - 2_000L, ScriptPublicKeyWithVersion(recSpk, 0))),
                gas = 0L,
                payload = null
            )
            val signed = KaspaTransactionSigner.signTransaction(extRaw, listOf(coin), wallet.privateKey)
            val extTxId = KaspaTransactionId.compute(signed).lowercase()
            mempool[extTxId] = signed
            mempoolEnteredAt[extTxId] = nowMs()
            spentInMempoolBy[key] = extTxId
            everAdmittedToChainOrMempool += extTxId
            if (acceptImmediately) {
                acceptMempoolTx(extTxId, withBlockTime = true, lagRest = false)
            }
            return true
        }

        private fun canEnterMempool(tx: RawTransaction): Pair<Boolean, String?> {
            val txId = KaspaTransactionId.compute(tx).lowercase()
            if (txId in acceptedTxs) return false to "transaction $txId was already accepted"
            if (txId in mempool) return false to "transaction $txId is already in the mempool"
            val inputKeys = tx.inputs.map { outpointKey(it.previousOutpoint) }
            for (k in inputKeys) {
                if (k in spentOnChain) {
                    return false to "transaction $txId is an orphan where orphan is disallowed (input $k already spent)"
                }
                val otherMem = spentInMempoolBy[k]
                if (otherMem != null && otherMem != txId) {
                    return false to "Rejected: input $k double spent by $otherMem"
                }
                if (k !in liveUtxos) {
                    return false to "transaction $txId is an orphan where orphan is disallowed"
                }
            }
            return true to null
        }

        private fun admitToMempool(tx: RawTransaction) {
            val txId = KaspaTransactionId.compute(tx).lowercase()
            mempool[txId] = tx
            mempoolEnteredAt[txId] = nowMs()
            everAdmittedToChainOrMempool += txId
            val keys = tx.inputs.map { outpointKey(it.previousOutpoint) }
            allTxsSubmittedByAnySource[txId] = keys
            keys.forEach { k -> spentInMempoolBy[k] = txId }
        }

        override suspend fun getBalance(address: String): BalanceResponse {
            if (networkDown) throw UnknownHostException("offline")
            val items = currentUtxosForCheck(address)
            return BalanceResponse(address, items.sumOf { it.utxoEntry.amount })
        }

        override suspend fun getUtxos(address: String): List<UtxoEntry> {
            if (networkDown) throw UnknownHostException("offline")
            return currentUtxosForCheck(address)
        }

        override suspend fun getFeeEstimate(): FeeEstimateResponse {
            if (networkDown) throw UnknownHostException("offline")
            return FeeEstimateResponse(FeeBucket(100.0, 1.0), listOf(FeeBucket(100.0, 2.0)), listOf(FeeBucket(100.0, 5.0)))
        }

        override suspend fun getVirtualDaaScore(): Long? = 10_000L

        override suspend fun getTransaction(txId: String): TransactionResponse? {
            if (networkDown) throw UnknownHostException("offline")
            val clean = txId.lowercase()
            if (clean in lagHiddenAcceptedTxIds) return null
            initialFundingTxs[clean]?.let { return it }
            val accepted = acceptedTxs[clean]
            if (accepted != null) {
                val txOutputs = accepted.outputs.mapIndexed { idx, out ->
                    TransactionOutput(
                        amount = out.amount,
                        scriptPublicKey = out.scriptPublicKey.scriptPublicKey,
                        scriptPublicKeyAddress = KaspaAddress.addressFromScriptPublicKey(out.scriptPublicKey.scriptPublicKey),
                        index = idx,
                        scriptPublicKeyType = "pubkey"
                    )
                }
                return TransactionResponse(clean, emptyList(), txOutputs, nowMs(), null, isAccepted = true, acceptingBlockTime = acceptedBlockTime[clean])
            }
            // REST lookup never sees transactions sitting in the mempool.
            return null
        }

        override suspend fun getTransactionAcceptance(txId: String): TransactionAcceptanceResponse? =
            getTransaction(txId)?.let { TransactionAcceptanceResponse(it.isAccepted, it.transactionId) }

        override suspend fun getTransactions(address: String, limit: Int): List<TransactionResponse> =
            acceptedTxs.keys.mapNotNull {
                if (it in lagHiddenAcceptedTxIds) null
                else TransactionResponse(it, emptyList(), emptyList(), nowMs(), null, isAccepted = true, acceptingBlockTime = acceptedBlockTime[it])
            }

        override suspend fun getTransactionsCount(address: String): TransactionsCountResponse =
            TransactionsCountResponse(acceptedTxs.size)

        override suspend fun postTransaction(transaction: RawTransaction): PostTransactionResponse {
            val txId = KaspaTransactionId.compute(transaction).lowercase()
            val mode = nextPostMode
            if (networkDown || mode == PostMode.NO_CONNECTION) {
                throw UnknownHostException("offline")
            }
            seenPostTxIds += txId
            if (txId in acceptedTxs) {
                // after 120s, re-posting an accepted transaction returns the orphan rejection instead of already-accepted.
                val accAt = acceptedAtMs[txId] ?: nowMs()
                if (nowMs() - accAt > 120_000L) {
                    throw KaspaHttpException(400, "transaction $txId is an orphan where orphan is disallowed")
                }
                throw KaspaHttpException(400, "transaction $txId was already accepted")
            }
            if (txId in mempool) {
                throw KaspaHttpException(400, "transaction $txId is already in the mempool")
            }
            if (mode == PostMode.CLEAN_400) {
                throw KaspaHttpException(400, "Rejected: clean policy validation failure")
            }
            if (mode == PostMode.ORPHAN_REJECT) {
                throw KaspaHttpException(400, "transaction $txId is an orphan where orphan is disallowed")
            }
            val (valid, errMsg) = canEnterMempool(transaction)
            if (!valid) {
                throw KaspaHttpException(400, errMsg ?: "Rejected")
            }
            when (mode) {
                PostMode.LOST_500_DROPPED -> throw KaspaHttpException(500, "Upstream gateway 500")
                PostMode.LOST_500_ADMITTED -> {
                    admitToMempool(transaction)
                    throw KaspaHttpException(502, "Lost response after admit")
                }
                PostMode.TIMEOUT_ADMITTED -> {
                    admitToMempool(transaction)
                    throw SocketTimeoutException("read timed out")
                }
                PostMode.OK, PostMode.DUPLICATE_OR_OK -> {
                    admitToMempool(transaction)
                    if (mode == PostMode.DUPLICATE_OR_OK) {
                        throw KaspaHttpException(400, "transaction $txId is already in the mempool")
                    }
                    return PostTransactionResponse(txId)
                }
                else -> error("unreachable")
            }
        }
    }

    @Test
    fun seededRandomModel300RunsPreservesAllFourLedgerInvariants() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val db = KaspaDatabase.createInMemoryForTests(ctx)
        val wallet = KaspaWalletKey.fromWalletSeedHex("11".repeat(32))!!
        val recipient = KaspaWalletKey.fromWalletSeedHex("22".repeat(32))!!.address
        val spk = KaspaAddress.getScriptPublicKey(wallet.address)

        try {
            for (seed in 1L..MODEL_RUN_COUNT) {
                db.wipeAll()
                val rng = Random(seed)
                var clock = 1_000_000L
                val initialClock = clock
                val chain = FakeChainApi(wallet, recipient) { clock }
                val initialCoins = (0 until 3).map { i ->
                    UtxoEntry(
                        wallet.address,
                        Outpoint("%02x".format(seed.toInt() and 0xff).repeat(31) + "%02x".format(i), 0),
                        UtxoData(1_000_000_000L, ScriptPublicKey(spk), 5000L, false)
                    )
                }
                chain.reset(initialCoins)
                var ledger = KaspaPaymentLedger(db, nowMs = { clock })
                var engine = KaspaWalletEngine(db, chain, { wallet }, nowMs = { clock }, lookupCheckDelayMs = 0L, orphanWaitDelayMs = 0L, ledger = ledger)
                engine.refresh().getOrThrow()

                val delayedCouriers = mutableListOf<RawTransaction>()
                val modes = PostMode.values()
                repeat(STEPS_PER_RUN) { step ->
                    when (rng.nextInt(11)) {
                        0, 1 -> {
                            // Online send with random answer
                            chain.networkDown = false
                            chain.nextPostMode = modes[rng.nextInt(modes.size)]
                            val amt = listOf(10_000_000L, 50_000_000L, 120_000_000L)[rng.nextInt(3)]
                            engine.sendPayment(recipient, amt)
                            chain.nextPostMode = PostMode.OK
                        }
                        2 -> {
                            // Offline queue send
                            chain.networkDown = true
                            val amt = listOf(10_000_000L, 40_000_000L)[rng.nextInt(2)]
                            engine.sendPayment(recipient, amt)
                            chain.networkDown = false
                        }
                        3 -> {
                            // Refresh / flush offline queue & polls (with random post answer if flushing)
                            chain.networkDown = rng.nextInt(5) == 0
                            chain.nextPostMode = modes[rng.nextInt(modes.size)]
                            engine.refresh()
                            chain.nextPostMode = PostMode.OK
                            chain.networkDown = false
                        }
                        4 -> {
                            // Accept a ready mempool transaction (optionally with REST lag)
                            val ready = chain.mempool.keys.filter { id ->
                                chain.mempool[id]!!.inputs.all { outpointKey(it.previousOutpoint) in chain.liveUtxos }
                            }
                            if (ready.isNotEmpty()) {
                                val pick = ready[rng.nextInt(ready.size)]
                                chain.acceptMempoolTx(pick, withBlockTime = rng.nextBoolean(), lagRest = rng.nextBoolean())
                            }
                        }
                        5 -> {
                            // Clear REST lag
                            chain.clearLag()
                        }
                        6 -> {
                            // External wallet spend on a live unspent UTXO
                            val liveList = chain.liveUtxos.values.toList()
                            if (liveList.isNotEmpty()) {
                                val coin = liveList[rng.nextInt(liveList.size)]
                                chain.externalSpend(coin, acceptImmediately = rng.nextBoolean())
                            }
                        }
                        7 -> {
                            // advance clock while keeping total elapsed <= 5 days before final catch-up,
                            // decoupled from mempool eviction.
                            var delta = listOf(10_000L, 6 * 60_000L, 35 * 60_000L, 65 * 60_000L, 25 * 60 * 60_000L)[rng.nextInt(5)]
                            if (clock - initialClock + delta > 5 * KaspaWalletEngine.NOT_CONFIRMED_EXPIRY_MS) {
                                delta = 6 * 60_000L
                            }
                            clock += delta
                        }
                        8 -> {
                            // assert spendableLocked is identical before and after restart over same DB.
                            val currentUtxos = chain.currentUtxosForCheck(wallet.address)
                            val cachedUtxos = db.getCachedUtxos(wallet.address)
                            val spendableBefore = engine.spendableLocked(wallet.address, currentUtxos, clock).map { outpointKey(it.outpoint) }
                            val cachedBefore = engine.spendableLocked(wallet.address, cachedUtxos, clock).map { outpointKey(it.outpoint) }
                            ledger = KaspaPaymentLedger(db, nowMs = { clock })
                            engine = KaspaWalletEngine(db, chain, { wallet }, nowMs = { clock }, lookupCheckDelayMs = 0L, orphanWaitDelayMs = 0L, ledger = ledger)
                            engine.loadSnapshotFromDisk()
                            val spendableAfter = engine.spendableLocked(wallet.address, currentUtxos, clock).map { outpointKey(it.outpoint) }
                            val cachedAfter = engine.spendableLocked(wallet.address, db.getCachedUtxos(wallet.address), clock).map { outpointKey(it.outpoint) }
                            assertEquals("seed=$seed step=$step restart spendableLocked mismatch", spendableBefore, spendableAfter)
                            assertEquals("seed=$seed step=$step restart cached spendableLocked mismatch", cachedBefore, cachedAfter)
                        }
                        9 -> {
                            // deliver a delayed courier handoff if queued, and hand off an offline payment immediately or later.
                            if (delayedCouriers.isNotEmpty() && rng.nextBoolean()) {
                                val delayedRaw = delayedCouriers.removeAt(0)
                                runCatching {
                                    chain.networkDown = false
                                    chain.nextPostMode = PostMode.OK
                                    chain.postTransaction(delayedRaw)
                                }
                            }
                            val offline = db.getPaymentsByStatus(PaymentStatus.SIGNED_OFFLINE)
                                .filter { it.fromAddress.equals(wallet.address, ignoreCase = true) }
                            if (offline.isNotEmpty()) {
                                val pick = offline[rng.nextInt(offline.size)]
                                ledger.markHandedOff(pick.txId, atMs = clock)
                                pick.rawTxJson?.let { db.deserializeRawTx(it) }?.let { raw ->
                                    if (rng.nextBoolean()) {
                                        runCatching {
                                            chain.networkDown = false
                                            chain.nextPostMode = PostMode.OK
                                            chain.postTransaction(raw)
                                        }
                                    } else {
                                        delayedCouriers += raw
                                    }
                                }
                            }
                        }
                        10 -> {
                            // evict expired mempool txs in its own step, independent of clock jumps.
                            chain.expireOldMempool(KaspaWalletEngine.NOT_CONFIRMED_EXPIRY_MS)
                        }
                    }

                    assertStepInvariants(seed, step, db, engine, chain, wallet.address, clock)
                }

                // End-of-run catch-up (Phase A): flush delayed couriers, clear lag, drain ready mempool/queued/unknown chains, advance 1h for late landing, and refresh.
                while (delayedCouriers.isNotEmpty()) {
                    val delayedRaw = delayedCouriers.removeAt(0)
                    runCatching {
                        chain.networkDown = false
                        chain.nextPostMode = PostMode.OK
                        chain.postTransaction(delayedRaw)
                    }
                }
                chain.clearLag()
                chain.networkDown = false
                chain.nextPostMode = PostMode.OK
                for (iter in 0 until 10) {
                    var minedAny = false
                    repeat(8) {
                        val ready = chain.mempool.keys.filter { id ->
                            chain.mempool[id]!!.inputs.all { outpointKey(it.previousOutpoint) in chain.liveUtxos }
                        }
                        if (ready.isNotEmpty()) {
                            minedAny = true
                            ready.forEach { chain.acceptMempoolTx(it, withBlockTime = true, lagRest = false) }
                        }
                    }
                    if (!minedAny && iter > 0) break
                    clock += KaspaWalletEngine.UNCERTAIN_RECHECK_INTERVAL_MS + 1_000L
                    engine.refresh().getOrThrow()
                    if (chain.mempool.isEmpty() && iter > 0) break
                }
                // Phase B: settle any parent waits that outlived Phase A (for instance a newly ACCEPTED parent whose
                // 30m grace just started in Phase A, or a <24h NOT_CONFIRMED parent keeping dependent children waiting)
                // by draining any newly flushed mempool txs and advancing past NOT_CONFIRMED_EXPIRY_MS until settled.
                for (phaseBIter in 0 until 16) {
                    val stillActive = db.getPaymentsByStatus(
                        PaymentStatus.SIGNED_OFFLINE,
                        PaymentStatus.SENT,
                        PaymentStatus.OUTCOME_UNKNOWN,
                        PaymentStatus.NOT_CONFIRMED
                    ).any { it.fromAddress.equals(wallet.address, ignoreCase = true) }
                    if (chain.mempool.isEmpty() && !stillActive) break

                    if (chain.mempool.isNotEmpty()) {
                        for (mineRound in 0 until 8) {
                            val ready = chain.mempool.keys.filter { id ->
                                chain.mempool[id]!!.inputs.all { outpointKey(it.previousOutpoint) in chain.liveUtxos }
                            }
                            if (ready.isEmpty()) break
                            ready.forEach { chain.acceptMempoolTx(it, withBlockTime = true, lagRest = false) }
                        }
                        clock += 1_000L
                        engine.refresh().getOrThrow()
                    } else {
                        clock += KaspaWalletEngine.NOT_CONFIRMED_EXPIRY_MS + 1_000L
                        engine.refresh().getOrThrow()
                    }
                }

                // Verify Invariant 4 after catch-up polls: every tx accepted by chain must be ACCEPTED or CONFIRMED.
                val byTx = db.getAllPaymentsForAddress(wallet.address).associateBy { it.txId.lowercase() }
                for (acceptedId in chain.acceptedTxs.keys) {
                    val rec = byTx[acceptedId] ?: continue // external spend tx is not created in our send ledger
                    assertTrue(
                        "seed=$seed end: chain-accepted tx $acceptedId ended as ${rec.status} (${rec.endReason})",
                        rec.status == PaymentStatus.ACCEPTED || rec.status == PaymentStatus.CONFIRMED
                    )
                }
                assertStepInvariants(seed, STEPS_PER_RUN, db, engine, chain, wallet.address, clock)

                // Verify Invariant 5 after catch-up: every coin live on the fake chain is either spendable
                // or an input of a row whose transaction is in the fake mempool.
                val rowsAtEnd = db.getAllPaymentsForAddress(wallet.address)
                val spendableAtEnd = engine.state.value.spendableUtxos.map { outpointKey(it.outpoint) }.toSet()
                val engineSpendableAtEnd = engine.spendableLocked(wallet.address, chain.currentUtxosForCheck(wallet.address), clock)
                    .map { outpointKey(it.outpoint) }
                    .toSet()
                assertEquals(
                    "seed=$seed end inv5: snapshot spendable disagrees with engine spendable",
                    engineSpendableAtEnd,
                    spendableAtEnd
                )
                val mempoolRowInputs = rowsAtEnd
                    .filter { it.txId.lowercase() in chain.mempool }
                    .flatMap { it.inputOutpoints }
                    .map { it.trim().lowercase() }
                    .toSet()
                for (liveKey in chain.liveUtxos.keys) {
                    assertTrue(
                        "seed=$seed end inv5: live coin $liveKey is neither spendable nor an input of a mempool row",
                        liveKey in spendableAtEnd || liveKey in mempoolRowInputs
                    )
                }
            }
        } finally {
            db.close()
        }
    }

    @Test
    fun hasAnySpentAncestorInputCountsOnlySpendsByOtherTransactions() {
        val addr = KaspaWalletKey.fromWalletSeedHex("11".repeat(32))!!.address
        val to = KaspaWalletKey.fromWalletSeedHex("22".repeat(32))!!.address
        val parentTx = "aa".repeat(32)
        val childTx = "bb".repeat(32)
        val otherTx = "cc".repeat(32)
        val coin0 = "${"00".repeat(32)}:0"

        val parentRec = PaymentRecord(
            id = "p", txId = parentTx, fromAddress = addr, toAddress = to,
            amountSompi = 100_000_000L, feeSompi = 2_000L, status = PaymentStatus.ACCEPTED,
            inputOutpoints = listOf(coin0), createdAtMs = 1_000L, updatedAtMs = 1_000L
        )
        val childRec = PaymentRecord(
            id = "c", txId = childTx, fromAddress = addr, toAddress = to,
            amountSompi = 50_000_000L, feeSompi = 2_000L, status = PaymentStatus.FAILED,
            endReason = PaymentEndReason.CLEAN_REJECT,
            inputOutpoints = listOf("$parentTx:0"), createdAtMs = 2_000L, updatedAtMs = 2_000L
        )
        val byTx = mapOf(parentTx to parentRec, childTx to childRec)

        // Accepted parent spent coin0 itself: child could still land on parent:0 -> false.
        assertFalse(hasAnySpentAncestorInput(childRec, byTx, mapOf(coin0 to parentTx)))
        // Different transaction spent parent's input -> child cannot land -> true.
        assertTrue(hasAnySpentAncestorInput(childRec, byTx, mapOf(coin0 to otherTx)))
        // Different transaction spent child's own input -> true.
        assertTrue(hasAnySpentAncestorInput(childRec, byTx, mapOf("$parentTx:0" to otherTx)))
    }

    private fun assertStepInvariants(
        seed: Long,
        step: Int,
        db: KaspaDatabase,
        engine: KaspaWalletEngine,
        chain: FakeChainApi,
        address: String,
        clock: Long
    ) {
        val rows = db.getAllPaymentsForAddress(address)
        val active = rows.filter { it.status != PaymentStatus.FAILED && it.status != PaymentStatus.EXPIRED }

        // Invariant 1: no outpoint is an input of two payments that aren't FAILED or EXPIRED.
        val seenInputs = HashSet<String>()
        for (rec in active) {
            for (raw in rec.inputOutpoints) {
                val key = raw.trim().lowercase()
                assertTrue(
                    "seed=$seed step=$step inv1: duplicate active held input $key (tx=${rec.txId})",
                    seenInputs.add(key)
                )
            }
        }

        // Invariant 2: no coin offered as spendable is an input of an active payment.
        val spendableFromEngine = engine.spendableLocked(address, chain.currentUtxosForCheck(address), clock)
        for (coin in spendableFromEngine + engine.state.value.spendableUtxos) {
            val key = outpointKey(coin.outpoint)
            assertFalse(
                "seed=$seed step=$step inv2: spendable coin $key is held by an active payment",
                key in seenInputs
            )
        }

        // NOT_CONFIRMED, FAILED and EXPIRED change is never offered as pending change or spendable (unless already on chain).
        val pendingChangeKeys = KaspaPaymentLedger.pendingChangeFromRows(rows, emptySet(), emptySet(), clock)
            .map { outpointKey(it.outpoint) }
            .toSet()
        val spendableKeys = (spendableFromEngine + engine.state.value.spendableUtxos)
            .map { outpointKey(it.outpoint) }
            .toSet()
        for (rec in rows) {
            if (rec.status == PaymentStatus.NOT_CONFIRMED ||
                rec.status == PaymentStatus.FAILED ||
                rec.status == PaymentStatus.EXPIRED
            ) {
                val changeKey = rec.changeUtxo?.let { outpointKey(it.outpoint) } ?: continue
                assertFalse(
                    "seed=$seed step=$step ${rec.status} change $changeKey appeared in pendingChangeFromRows",
                    changeKey in pendingChangeKeys
                )
                if (rec.txId.lowercase() !in chain.acceptedTxs) {
                    assertFalse(
                        "seed=$seed step=$step unaccepted ${rec.status} change $changeKey appeared in spendable",
                        changeKey in spendableKeys
                    )
                }
            }
        }

        // Invariant 3: if canMakeNewPayment is true, the fake chain can never include that txId.
        for (rec in rows) {
            if (KaspaPaymentLifecycle.canMakeNewPayment(rec)) {
                val txLower = rec.txId.lowercase()
                assertFalse("seed=$seed step=$step inv3: pay-again tx $txLower is already in acceptedTxs", txLower in chain.acceptedTxs)
                assertFalse("seed=$seed step=$step inv3: pay-again tx $txLower is in mempool", txLower in chain.mempool)
                assertNull("seed=$seed step=$step inv3: pay-again tx $txLower still retains rawTxJson", rec.rawTxJson)
                val neverAdmitted = txLower !in chain.everAdmittedToChainOrMempool
                val hasSpentInput = hasAnySpentAncestorInput(rec, rows.associateBy { it.txId.lowercase() }, chain.spentOnChainBy)
                assertTrue(
                    "seed=$seed step=$step inv3: pay-again tx $txLower (${rec.endReason}) could still enter chain!",
                    neverAdmitted || hasSpentInput
                )
            }
        }

        // Invariant 4 (step-wise safety): an already chain-accepted tx never ends in a permanent non-uncertain failure.
        for (rec in rows) {
            if (rec.txId.lowercase() in chain.acceptedTxs) {
                if (rec.status == PaymentStatus.FAILED || rec.status == PaymentStatus.EXPIRED) {
                    assertTrue(
                        "seed=$seed step=$step inv4: accepted tx ${rec.txId} in ${rec.status} had pay-again reason ${rec.endReason}",
                        rec.endReason == PaymentEndReason.UNCERTAIN ||
                            rec.endReason == PaymentEndReason.REJECTED_AFTER_LEAVING
                    )
                }
            }
        }
    }

    private fun hasAnySpentAncestorInput(
        rec: PaymentRecord,
        byTx: Map<String, PaymentRecord>,
        spentOnChainBy: Map<String, String>,
        visited: MutableSet<String> = mutableSetOf()
    ): Boolean {
        val txLower = rec.txId.lowercase()
        if (!visited.add(txLower)) return false
        for (raw in rec.inputOutpoints) {
            val key = raw.trim().lowercase()
            val spender = spentOnChainBy[key]
            if (spender != null && spender != txLower) return true
            val parentTx = key.substringBefore(':', "")
            val parent = byTx[parentTx]
            if (parent != null && hasAnySpentAncestorInput(parent, byTx, spentOnChainBy, visited)) {
                return true
            }
        }
        return false
    }

    companion object {
        const val MODEL_RUN_COUNT = 300L
        const val STEPS_PER_RUN = 25

        private fun outpointKey(outpoint: Outpoint): String =
            "${outpoint.transactionId.lowercase()}:${outpoint.index}"
    }
}
