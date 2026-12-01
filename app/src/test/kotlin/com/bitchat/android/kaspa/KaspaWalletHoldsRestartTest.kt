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
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.net.UnknownHostException

@RunWith(RobolectricTestRunner::class)
class KaspaWalletHoldsRestartTest {

    private class FakeKaspaApi(
        var utxos: MutableList<UtxoEntry> = mutableListOf(),
        var offlineError: Exception? = null
    ) : KaspaApi {
        val knownTxs = mutableMapOf<String, TransactionResponse>()
        val postedTxIds = mutableSetOf<String>()

        override suspend fun getBalance(address: String): BalanceResponse {
            offlineError?.let { throw it }
            return BalanceResponse(address, utxos.filter { it.address.equals(address, ignoreCase = true) }.sumOf { it.utxoEntry.amount })
        }

        override suspend fun getUtxos(address: String): List<UtxoEntry> {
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
            knownTxs[txId] = TransactionResponse(txId, emptyList(), emptyList(), System.currentTimeMillis(), null, isAccepted = false)
            return PostTransactionResponse(txId)
        }
    }

    private val testSeedHex = "11".repeat(32)
    private val recipientAddr = KaspaWalletKey.fromWalletSeedHex("22".repeat(32))!!.address

    @Test
    fun `online send persists SENT holds and change across restart until ACCEPTED`() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val db = KaspaDatabase.createInMemoryForTests(ctx)
        val wallet = KaspaWalletKey.fromWalletSeedHex(testSeedHex)!!
        val spk = KaspaAddress.getScriptPublicKey(wallet.address)
        val coin = UtxoEntry(wallet.address, Outpoint("10".repeat(32), 0), UtxoData(1_000_000_000L, ScriptPublicKey(spk), 5000, false))
        val api = FakeKaspaApi(mutableListOf(coin))
        var clock = 1_000_000L
        val engine1 = KaspaWalletEngine(db, api, { wallet }, nowMs = { clock }, lookupCheckDelayMs = 0L)
        engine1.refresh().getOrThrow()

        val sent = (engine1.sendPayment(recipientAddr, 100_000_000L) as SendOutcome.Sent).record
        val expectedChange = 1_000_000_000L - 100_000_000L - sent.feeSompi
        val inputKey = KaspaWalletEngine.outpointKey(coin.outpoint)

        // Advance well past 120s TTL and simulate an app restart with a fresh KaspaWalletEngine over the same DB
        // while the node still lists the spent input and reports isAccepted = false.
        clock += 4 * 60_000L
        val engine2 = KaspaWalletEngine(db, api, { wallet }, nowMs = { clock }, lookupCheckDelayMs = 0L)
        engine2.loadSnapshotFromDisk()
        assertFalse(engine2.state.value.spendableUtxos.any { KaspaWalletEngine.outpointKey(it.outpoint) == inputKey })
        assertEquals(expectedChange, engine2.state.value.balanceSompi)

        engine2.refresh().getOrThrow()
        assertTrue(db.getActiveHeldKeys(clock).contains(inputKey))
        assertFalse(engine2.state.value.spendableUtxos.any { KaspaWalletEngine.outpointKey(it.outpoint) == inputKey })
        assertEquals(expectedChange, engine2.state.value.balanceSompi)

        // Once ACCEPTED arrives on chain -> SENT holds are released cleanly.
        api.knownTxs[sent.txId] = TransactionResponse(sent.txId, emptyList(), emptyList(), clock, null, isAccepted = true)
        api.utxos.clear()
        api.utxos += UtxoEntry(wallet.address, Outpoint(sent.txId, 1), UtxoData(expectedChange, ScriptPublicKey(spk), 5010, false))
        clock += 10_000L
        engine2.refresh().getOrThrow()

        assertEquals(PaymentStatus.ACCEPTED, db.getPaymentByTxId(sent.txId)!!.status)
        assertTrue(db.getActiveHeldKeys(clock).contains(inputKey))
        // Lagging REST replay of the already-spent input stays blocked because ACCEPTED holds remain active in ledger.
        assertFalse(engine2.spendableLocked(wallet.address, listOf(coin) + api.utxos, clock).any { KaspaWalletEngine.outpointKey(it.outpoint) == inputKey })
        assertEquals(expectedChange, engine2.state.value.balanceSompi)
    }

    @Test
    fun `already known queued tx on reconnect retains SENT holds until ACCEPTED`() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val db = KaspaDatabase.createInMemoryForTests(ctx)
        val wallet = KaspaWalletKey.fromWalletSeedHex(testSeedHex)!!
        val spk = KaspaAddress.getScriptPublicKey(wallet.address)
        val coin = UtxoEntry(wallet.address, Outpoint("20".repeat(32), 0), UtxoData(1_000_000_000L, ScriptPublicKey(spk), 5000, false))
        val api = FakeKaspaApi(mutableListOf(coin))
        var clock = 2_000_000L
        val engine1 = KaspaWalletEngine(db, api, { wallet }, nowMs = { clock }, lookupCheckDelayMs = 0L)
        engine1.refresh().getOrThrow()

        api.offlineError = UnknownHostException("offline")
        val queued = (engine1.sendPayment(recipientAddr, 100_000_000L) as SendOutcome.QueuedOffline).record
        val expectedChange = 1_000_000_000L - 100_000_000L - queued.feeSompi
        val inputKey = KaspaWalletEngine.outpointKey(coin.outpoint)

        // Node already knows tx (in mempool, not yet accepted) when device reconnects -> stays held in DB as SENT.
        api.offlineError = null
        api.knownTxs[queued.txId] = TransactionResponse(queued.txId, emptyList(), emptyList(), clock, null, isAccepted = false)
        clock += 4 * 60_000L
        val engine2 = KaspaWalletEngine(db, api, { wallet }, nowMs = { clock }, lookupCheckDelayMs = 0L)
        engine2.refresh().getOrThrow()

        assertEquals(PaymentStatus.SENT, db.getPaymentByTxId(queued.txId)!!.status)
        assertTrue(db.getActiveHeldKeys(clock).contains(inputKey))
        assertFalse(engine2.spendableLocked(wallet.address, api.utxos, clock).any { KaspaWalletEngine.outpointKey(it.outpoint) == inputKey })
        assertEquals(expectedChange, engine2.state.value.balanceSompi)

        // Acceptance keeps ACCEPTED holds in ledger so stale REST replay cannot double-spend the input.
        api.knownTxs[queued.txId] = TransactionResponse(queued.txId, emptyList(), emptyList(), clock, null, isAccepted = true)
        api.utxos.clear()
        api.utxos += UtxoEntry(wallet.address, Outpoint(queued.txId, 1), UtxoData(expectedChange, ScriptPublicKey(spk), 5010, false))
        clock += 5_000L
        engine2.refresh().getOrThrow()

        assertEquals(PaymentStatus.ACCEPTED, db.getPaymentByTxId(queued.txId)!!.status)
        assertTrue(db.getActiveHeldKeys(clock).contains(inputKey))
        assertFalse(engine2.spendableLocked(wallet.address, listOf(coin) + api.utxos, clock).any { KaspaWalletEngine.outpointKey(it.outpoint) == inputKey })
        assertEquals(expectedChange, engine2.state.value.balanceSompi)
    }

    @Test
    fun `spendableLocked matches identically across restart for every payment status and grace window`() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val dbFile = File.createTempFile("wallet_restart_", ".db").apply { deleteOnExit() }
        val wallet = KaspaWalletKey.fromWalletSeedHex(testSeedHex)!!
        val ownSpk = KaspaAddress.getScriptPublicKey(wallet.address)
        val otherSpk = KaspaAddress.getScriptPublicKey(recipientAddr)
        val now = 100_000_000L

        fun utxo(tag: Int, index: Int, amount: Long = 100_000_000L, spkHex: String = ownSpk) = UtxoEntry(
            address = wallet.address,
            outpoint = Outpoint("%02x".format(tag).repeat(32), index),
            utxoEntry = UtxoData(amount, ScriptPublicKey(spkHex), 5000, false)
        )

        val cases = listOf(
            Triple(PaymentStatus.SIGNED_OFFLINE, now - 1_000L, PaymentEndReason.NEVER_LEFT),
            Triple(PaymentStatus.SENT, now - 2_000L, null),
            Triple(PaymentStatus.OUTCOME_UNKNOWN, now - 3_000L, null),
            Triple(PaymentStatus.NOT_CONFIRMED, now - 4_000L, null),
            Triple(PaymentStatus.ACCEPTED, now - 5 * 60_000L, null), // within 30m grace
            Triple(PaymentStatus.ACCEPTED, now - KaspaWalletEngine.CONFIRMED_PARENT_GRACE_MS - 1_000L, null), // past 30m grace
            Triple(PaymentStatus.CONFIRMED, now - 5 * 60_000L, null), // within 30m grace
            Triple(PaymentStatus.CONFIRMED, now - KaspaWalletEngine.CONFIRMED_PARENT_GRACE_MS - 1_000L, null), // past 30m grace
            Triple(PaymentStatus.FAILED, now - 5_000L, PaymentEndReason.CLEAN_REJECT),
            Triple(PaymentStatus.EXPIRED, now - 6_000L, PaymentEndReason.SPENT_ELSEWHERE)
        )

        val freshOrCached = mutableListOf<UtxoEntry>()
        val foreignLive = utxo(0xfe, 0, amount = 90_000_000L, spkHex = otherSpk)
        freshOrCached += foreignLive

        val db1 = KaspaDatabase.openAtPathForTests(ctx, dbFile.absolutePath)
        val ledger1 = KaspaPaymentLedger(db1, nowMs = { now })
        cases.forEachIndexed { idx, (status, acceptedOrUpdatedAt, endReason) ->
            val tag = 0x30 + idx
            val input = utxo(tag, 0, amount = 200_000_000L + idx)
            freshOrCached += input
            db1.putUtxoCovenantCheck(wallet.address, KaspaWalletEngine.outpointKey(input.outpoint), isPlainKas = true, nowMs = now)
            val change = utxo(0x60 + idx, 1, amount = 50_000_000L + idx)
            val txId = "%02x".format(0x60 + idx).repeat(32)
            ledger1.putForTests(
                PaymentRecord(
                    id = "case-$idx",
                    txId = txId,
                    fromAddress = wallet.address,
                    toAddress = recipientAddr,
                    amountSompi = 100_000_000L,
                    feeSompi = 1_000L,
                    status = status,
                    inputOutpoints = listOf(KaspaWalletEngine.outpointKey(input.outpoint)),
                    createdAtMs = acceptedOrUpdatedAt,
                    updatedAtMs = acceptedOrUpdatedAt,
                    acceptedAtMs = if (status == PaymentStatus.ACCEPTED || status == PaymentStatus.CONFIRMED) acceptedOrUpdatedAt else null,
                    endReason = if (status == PaymentStatus.FAILED || status == PaymentStatus.EXPIRED) endReason else null,
                    changeUtxo = change
                )
            )
        }
        val engine1 = KaspaWalletEngine(db1, FakeKaspaApi(), { wallet }, nowMs = { now })
        val before = engine1.spendableLocked(wallet.address, freshOrCached, now)
        db1.close()

        val db2 = KaspaDatabase.openAtPathForTests(ctx, dbFile.absolutePath)
        val engine2 = KaspaWalletEngine(db2, FakeKaspaApi(), { wallet }, nowMs = { now })
        val after = engine2.spendableLocked(wallet.address, freshOrCached, now)
        db2.close()

        val beforeKeys = before.map { KaspaWalletEngine.outpointKey(it.outpoint) }.toSet()
        val afterKeys = after.map { KaspaWalletEngine.outpointKey(it.outpoint) }.toSet()
        assertEquals(beforeKeys, afterKeys)
        assertEquals(before.sumOf { it.utxoEntry.amount }, after.sumOf { it.utxoEntry.amount })

        val expectedSpendable = setOf(
            // Released inputs from FAILED (case 8) and EXPIRED (case 9)
            "${"%02x".format(0x38).repeat(32)}:0",
            "${"%02x".format(0x39).repeat(32)}:0",
            // Pending changes from SIGNED_OFFLINE (0), SENT (1), OUTCOME_UNKNOWN (2), ACCEPTED within 30m (4), CONFIRMED within 30m (6)
            "${"%02x".format(0x60).repeat(32)}:1",
            "${"%02x".format(0x61).repeat(32)}:1",
            "${"%02x".format(0x62).repeat(32)}:1",
            "${"%02x".format(0x64).repeat(32)}:1",
            "${"%02x".format(0x66).repeat(32)}:1"
        )
        assertEquals(expectedSpendable, beforeKeys)
    }

    @Test
    fun `failing child restores parent change spendability via ledger with no restore code`() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val dbFile = File.createTempFile("wallet_child_", ".db").apply { deleteOnExit() }
        val wallet = KaspaWalletKey.fromWalletSeedHex(testSeedHex)!!
        val ownSpk = KaspaAddress.getScriptPublicKey(wallet.address)
        val now = 200_000_000L

        val parentInput = UtxoEntry(wallet.address, Outpoint("c0".repeat(32), 0), UtxoData(1_000_000_000L, ScriptPublicKey(ownSpk), 5000, false))
        val parentTxId = "d0".repeat(32)
        val parentChange = UtxoEntry(wallet.address, Outpoint(parentTxId, 1), UtxoData(800_000_000L, ScriptPublicKey(ownSpk), 0L, false))
        val childTxId = "e0".repeat(32)
        val childChange = UtxoEntry(wallet.address, Outpoint(childTxId, 1), UtxoData(500_000_000L, ScriptPublicKey(ownSpk), 0L, false))

        val db1 = KaspaDatabase.openAtPathForTests(ctx, dbFile.absolutePath)
        val ledger = KaspaPaymentLedger(db1, nowMs = { now })
        ledger.create(
            PaymentRecord(
                id = "parent",
                txId = parentTxId,
                fromAddress = wallet.address,
                toAddress = recipientAddr,
                amountSompi = 199_000_000L,
                feeSompi = 1_000_000L,
                status = PaymentStatus.SENT,
                inputOutpoints = listOf(KaspaWalletEngine.outpointKey(parentInput.outpoint)),
                changeUtxo = parentChange,
                createdAtMs = now,
                updatedAtMs = now,
                broadcastAtMs = now
            )
        )
        ledger.create(
            PaymentRecord(
                id = "child",
                txId = childTxId,
                fromAddress = wallet.address,
                toAddress = recipientAddr,
                amountSompi = 299_000_000L,
                feeSompi = 1_000_000L,
                status = PaymentStatus.SIGNED_OFFLINE,
                inputOutpoints = listOf(KaspaWalletEngine.outpointKey(parentChange.outpoint)),
                changeUtxo = childChange,
                createdAtMs = now,
                updatedAtMs = now
            )
        )
        val engine1 = KaspaWalletEngine(db1, FakeKaspaApi(), { wallet }, nowMs = { now })
        // While child is SIGNED_OFFLINE, parent's change is held by child and child's change is spendable.
        assertEquals(
            listOf(KaspaWalletEngine.outpointKey(childChange.outpoint)),
            engine1.spendableLocked(wallet.address, emptyList(), now).map { KaspaWalletEngine.outpointKey(it.outpoint) }
        )

        // Transition child to FAILED directly in ledger -> parent change becomes spendable again with zero restore code.
        ledger.transition(childTxId, PaymentStatus.FAILED, reason = PaymentEndReason.CLEAN_REJECT) {
            it.copy(rawTxJson = null, statusDetail = "Rejected")
        }
        db1.close()

        val db2 = KaspaDatabase.openAtPathForTests(ctx, dbFile.absolutePath)
        val engine2 = KaspaWalletEngine(db2, FakeKaspaApi(), { wallet }, nowMs = { now })
        val recovered = engine2.spendableLocked(wallet.address, emptyList(), now)
        db2.close()

        assertEquals(
            listOf(KaspaWalletEngine.outpointKey(parentChange.outpoint)),
            recovered.map { KaspaWalletEngine.outpointKey(it.outpoint) }
        )
    }
}
