package com.bitchat.android.kaspa

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import androidx.test.core.app.ApplicationProvider
import com.bitchat.android.kaspa.core.KaspaAddress
import com.bitchat.android.kaspa.core.KaspaMass
import com.bitchat.android.kaspa.core.KaspaTransactionId
import com.bitchat.android.kaspa.core.KaspaTransactionSigner
import com.bitchat.android.kaspa.core.KaspaWalletKey
import com.bitchat.android.kaspa.core.Outpoint
import com.bitchat.android.kaspa.core.RawInput
import com.bitchat.android.kaspa.core.RawOutputWithVersion
import com.bitchat.android.kaspa.core.RawTransaction
import com.bitchat.android.kaspa.core.ScriptPublicKey
import com.bitchat.android.kaspa.core.ScriptPublicKeyWithVersion
import com.bitchat.android.kaspa.core.UtxoData
import com.bitchat.android.kaspa.core.UtxoEntry
import com.google.gson.Gson
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File

@RunWith(RobolectricTestRunner::class)
class KaspaPaymentLedgerTest {

    private val wallet = KaspaWalletKey.fromWalletSeedHex("11".repeat(32))!!
    private val recipient = KaspaWalletKey.fromWalletSeedHex("22".repeat(32))!!.address
    private val gson = Gson()

    private fun sampleRecord(
        txId: String = "a0".repeat(32),
        status: PaymentStatus = PaymentStatus.SIGNED_OFFLINE,
        createdAtMs: Long = 1_000L,
        changeUtxo: UtxoEntry? = UtxoEntry(
            address = wallet.address,
            outpoint = Outpoint(txId, 1),
            utxoEntry = UtxoData(500_000_000L, ScriptPublicKey(KaspaAddress.getScriptPublicKey(wallet.address)), 0L, false)
        ),
        endReason: PaymentEndReason? = null
    ) = PaymentRecord(
        id = "id-$txId",
        txId = txId,
        fromAddress = wallet.address,
        toAddress = recipient,
        amountSompi = 100_000_000L,
        feeSompi = 2_000L,
        status = status,
        rawTxJson = """{"version":0,"inputs":[],"outputs":[]}""",
        inputOutpoints = listOf("${"99".repeat(32)}:0"),
        createdAtMs = createdAtMs,
        updatedAtMs = createdAtMs,
        endReason = endReason,
        changeUtxo = changeUtxo
    )

    @Test
    fun transitionIsAtomicAndRollsBackOnThrowingEdit() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val db = KaspaDatabase.createInMemoryForTests(ctx)
        var clock = 1_000L
        val ledger = KaspaPaymentLedger(db, nowMs = { clock })
        val created = ledger.create(sampleRecord())

        try {
            ledger.transition(created.txId, PaymentStatus.SENT) { rec ->
                // Mutate DB inside same transaction then throw -> whole SQLite transaction must abort!
                db.insertPaymentInTransaction(
                    sampleRecord(txId = "b1".repeat(32), createdAtMs = 2_000L)
                )
                throw IllegalStateException("boom inside edit")
            }
            fail("Expected exception")
        } catch (_: IllegalStateException) {
            // expected
        }

        val current = ledger.getPaymentByTxId(created.txId)!!
        assertEquals(PaymentStatus.SIGNED_OFFLINE, current.status)
        assertEquals(1_000L, current.updatedAtMs)
        assertNull(ledger.getPaymentByTxId("b1".repeat(32)))
    }

    @Test
    fun invalidTransitionsAndMissingReasonsThrowWithoutModifyingRow() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val db = KaspaDatabase.createInMemoryForTests(ctx)
        var clock = 1_000L
        val ledger = KaspaPaymentLedger(db, nowMs = { clock })

        val tx1 = "c1".repeat(32)
        ledger.create(sampleRecord(txId = tx1))
        ledger.markLeftPhone(tx1, atMs = 2_000L)
        ledger.transition(tx1, PaymentStatus.SENT)
        clock = 5_000L
        val accepted = ledger.transition(tx1, PaymentStatus.ACCEPTED)
        assertEquals(5_000L, accepted.acceptedAtMs)
        assertNull(accepted.rawTxJson)
        assertNotNull(accepted.changeUtxo) // change_json is never deleted

        // ACCEPTED -> SENT is invalid and must leave DB unchanged.
        try {
            ledger.transition(tx1, PaymentStatus.SENT)
            fail("Expected invalid transition failure")
        } catch (_: IllegalStateException) {
            // expected
        }
        assertEquals(PaymentStatus.ACCEPTED, ledger.getPaymentByTxId(tx1)!!.status)

        // CONFIRMED -> ACCEPTED is invalid.
        clock = 6_000L
        val confirmed = ledger.transition(tx1, PaymentStatus.CONFIRMED)
        assertEquals(5_000L, confirmed.acceptedAtMs) // preserves first ACCEPTED timestamp
        try {
            ledger.transition(tx1, PaymentStatus.ACCEPTED)
            fail("Expected invalid transition failure")
        } catch (_: IllegalStateException) {
            // expected
        }
        assertEquals(PaymentStatus.CONFIRMED, ledger.getPaymentByTxId(tx1)!!.status)

        // Terminal states require an endReason.
        val tx2 = "c2".repeat(32)
        ledger.create(sampleRecord(txId = tx2))
        try {
            ledger.transition(tx2, PaymentStatus.FAILED, reason = null)
            fail("Expected IllegalArgumentException when reason missing")
        } catch (_: IllegalArgumentException) {
            // expected
        }
        assertEquals(PaymentStatus.SIGNED_OFFLINE, ledger.getPaymentByTxId(tx2)!!.status)

        // Normal terminal states reject further transition, EXCEPT UNCERTAIN -> ACCEPTED/CONFIRMED.
        ledger.transition(tx2, PaymentStatus.EXPIRED, reason = PaymentEndReason.SPENT_ELSEWHERE)
        try {
            ledger.transition(tx2, PaymentStatus.ACCEPTED)
            fail("Expected SPENT_ELSEWHERE -> ACCEPTED to throw")
        } catch (_: IllegalStateException) {
            // expected
        }

        val tx3 = "c3".repeat(32)
        ledger.create(sampleRecord(txId = tx3))
        ledger.transition(tx3, PaymentStatus.EXPIRED, reason = PaymentEndReason.UNCERTAIN)
        clock = 9_000L
        val lateLanded = ledger.transition(tx3, PaymentStatus.ACCEPTED)
        assertEquals(PaymentStatus.ACCEPTED, lateLanded.status)
        assertNull(lateLanded.endReason)
        assertEquals(9_000L, lateLanded.acceptedAtMs)
    }

    @Test
    fun leftPhoneRulesPreserveAndOnlyClearBeforeHandoff() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val db = KaspaDatabase.createInMemoryForTests(ctx)
        val ledger = KaspaPaymentLedger(db, nowMs = { 5_000L })

        val tx1 = "d1".repeat(32)
        ledger.create(sampleRecord(txId = tx1))
        ledger.markLeftPhone(tx1, atMs = 2_000L)
        assertEquals(2_000L, ledger.getPaymentByTxId(tx1)!!.leftPhoneAtMs)

        // Before handoff: clearLeftPhoneNeverConnected clears both leftPhoneAtMs and broadcastAtMs.
        val cleared = ledger.clearLeftPhoneNeverConnected(tx1)
        assertNull(cleared.leftPhoneAtMs)
        assertNull(cleared.broadcastAtMs)

        // After handoff: clearing is rejected and leftPhoneAtMs stays set.
        ledger.markLeftPhone(tx1, atMs = 3_000L)
        ledger.markHandedOff(tx1, atMs = 3_500L)
        try {
            ledger.clearLeftPhoneNeverConnected(tx1)
            fail("Expected clearLeftPhoneNeverConnected to fail after handoff")
        } catch (_: IllegalStateException) {
            // expected
        }
        val stored = ledger.getPaymentByTxId(tx1)!!
        assertEquals(3_000L, stored.leftPhoneAtMs)
        assertEquals(3_500L, stored.handedOffAtMs)
    }

    @Test
    fun createRejectsActiveDuplicatesAndPreservesLeftHistoryWhenRecreatingTerminalTxId() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val db = KaspaDatabase.createInMemoryForTests(ctx)
        val clock = 1_000L
        val ledger = KaspaPaymentLedger(db, nowMs = { clock })

        val txActive = "e1".repeat(32)
        ledger.create(sampleRecord(txId = txActive, status = PaymentStatus.SENT, createdAtMs = 1_000L))
        try {
            ledger.create(sampleRecord(txId = txActive, status = PaymentStatus.SIGNED_OFFLINE, createdAtMs = 2_000L))
            fail("Expected recreating an active txId to fail")
        } catch (_: IllegalStateException) {
            // expected
        }

        // Terminal txId that previously left phone (REJECTED_AFTER_LEAVING / handed off) can be re-signed without crashing,
        // while permanently keeping prior leftPhoneAtMs / handedOffAtMs.
        val txEscaped = "e2".repeat(32)
        ledger.create(
            sampleRecord(
                txId = txEscaped,
                status = PaymentStatus.FAILED,
                createdAtMs = 1_000L,
                endReason = PaymentEndReason.REJECTED_AFTER_LEAVING
            ).copy(leftPhoneAtMs = 1_100L, handedOffAtMs = 1_200L)
        )
        val recreatedEscaped = ledger.create(
            sampleRecord(
                txId = txEscaped,
                status = PaymentStatus.SIGNED_OFFLINE,
                createdAtMs = 2_000L,
                endReason = null
            )
        )
        assertEquals(PaymentStatus.SIGNED_OFFLINE, recreatedEscaped.status)
        assertEquals(1_100L, recreatedEscaped.leftPhoneAtMs)
        assertEquals(1_200L, recreatedEscaped.handedOffAtMs)

        val txClean = "e3".repeat(32)
        ledger.create(
            sampleRecord(
                txId = txClean,
                status = PaymentStatus.FAILED,
                createdAtMs = 1_000L,
                endReason = PaymentEndReason.CLEAN_REJECT
            )
        )
        val recreated = ledger.create(
            sampleRecord(
                txId = txClean,
                status = PaymentStatus.SIGNED_OFFLINE,
                createdAtMs = 2_000L,
                endReason = null
            )
        )
        assertEquals(PaymentStatus.SIGNED_OFFLINE, recreated.status)
        assertNull(recreated.endReason)
        assertEquals(2_000L, ledger.getPaymentByTxId(txClean)!!.createdAtMs)
    }

    @Test
    fun migrationFromV5PreservesCanMakeNewPaymentBalanceAndChangeForEveryState() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val dbFile = File(ctx.filesDir, "v5_migration_test.db").also { if (it.exists()) it.delete() }
        val ourSpk = KaspaAddress.getScriptPublicKey(wallet.address)
        val recSpk = KaspaAddress.getScriptPublicKey(recipient)

        val v5 = SQLiteDatabase.openOrCreateDatabase(dbFile, null)
        v5.execSQL(
            """
            CREATE TABLE cached_utxos (outpoint_key TEXT PRIMARY KEY, address TEXT NOT NULL, json TEXT NOT NULL, updated_at_ms INTEGER NOT NULL);
            """.trimIndent()
        )
        v5.execSQL(
            """
            CREATE TABLE held_outpoints (outpoint_key TEXT PRIMARY KEY, address TEXT NOT NULL, reason TEXT NOT NULL, tx_id TEXT NOT NULL, created_at_ms INTEGER NOT NULL, expires_at_ms INTEGER);
            """.trimIndent()
        )
        v5.execSQL(
            """
            CREATE TABLE pending_change_utxos (outpoint_key TEXT PRIMARY KEY, address TEXT NOT NULL, json TEXT NOT NULL, created_at_ms INTEGER NOT NULL, spent_by_tx_id TEXT);
            """.trimIndent()
        )
        v5.execSQL(
            """
            CREATE TABLE payment_records (
                id TEXT PRIMARY KEY, tx_id TEXT UNIQUE NOT NULL, from_address TEXT NOT NULL, to_address TEXT NOT NULL,
                amount_sompi INTEGER NOT NULL, fee_sompi INTEGER NOT NULL, status TEXT NOT NULL, status_detail TEXT,
                raw_tx_json TEXT, input_outpoints_json TEXT NOT NULL, recipient_name TEXT, tip_post_id TEXT,
                tip_recipient_pubkey TEXT, tip_published INTEGER NOT NULL DEFAULT 0, created_at_ms INTEGER NOT NULL,
                updated_at_ms INTEGER NOT NULL, broadcast_at_ms INTEGER
            );
            """.trimIndent()
        )
        v5.execSQL("CREATE TABLE wallet_state_cache (address TEXT PRIMARY KEY, cached_balance_sompi INTEGER NOT NULL, cached_fee_rate INTEGER NOT NULL, has_received_funds INTEGER NOT NULL, updated_at_ms INTEGER NOT NULL, last_tx_count INTEGER);")
        v5.execSQL("CREATE TABLE verified_tip_receipts (event_id TEXT PRIMARY KEY, tx_id TEXT NOT NULL, post_id TEXT NOT NULL, recipient_pubkey TEXT NOT NULL, recipient_address TEXT NOT NULL, amount_sompi INTEGER NOT NULL, verified INTEGER NOT NULL, checked_at_ms INTEGER NOT NULL, sender_pubkey TEXT);")
        v5.execSQL("CREATE TABLE received_payments (tx_id TEXT NOT NULL, address TEXT NOT NULL, amount_sompi INTEGER NOT NULL, sender_address TEXT, block_time_ms INTEGER NOT NULL, is_accepted INTEGER NOT NULL DEFAULT 0, PRIMARY KEY (address, tx_id));")

        // Seed v5 cached_utxos
        val liveInput = UtxoEntry(wallet.address, Outpoint("aa".repeat(32), 0), UtxoData(1_000_000_000L, ScriptPublicKey(ourSpk), 5000, false))
        val freeCoin = UtxoEntry(wallet.address, Outpoint("bb".repeat(32), 0), UtxoData(400_000_000L, ScriptPublicKey(ourSpk), 5001, false))
        for (u in listOf(liveInput, freeCoin)) {
            v5.insert("cached_utxos", null, ContentValues().apply {
                put("outpoint_key", "${u.outpoint.transactionId}:${u.outpoint.index}")
                put("address", wallet.address)
                put("json", gson.toJson(u))
                put("updated_at_ms", 1_000L)
            })
        }

        // Build a real signed RawTransaction for queued payment so raw_tx_json fallback migration can locate its change output
        val rawQueuedTx = KaspaTransactionSigner.signTransaction(
            rawTx = RawTransaction(
                inputs = listOf(RawInput(liveInput.outpoint, "")),
                outputs = listOf(
                    RawOutputWithVersion(300_000_000L, ScriptPublicKeyWithVersion(recSpk, 0)),
                    RawOutputWithVersion(699_000_000L, ScriptPublicKeyWithVersion(ourSpk, 0))
                )
            ),
            utxos = listOf(liveInput),
            privateKey = wallet.privateKey
        )
        val queuedTxId = KaspaTransactionId.compute(rawQueuedTx).lowercase()
        val queuedRawJson = gson.toJson(rawQueuedTx)

        // Pending change row for SENT tx (covers pending_change_utxos copy path)
        val sentTxId = "12".repeat(32)
        val sentChange = UtxoEntry(wallet.address, Outpoint(sentTxId, 1), UtxoData(250_000_000L, ScriptPublicKey(ourSpk), 0L, false))
        v5.insert("pending_change_utxos", null, ContentValues().apply {
            put("outpoint_key", "$sentTxId:1")
            put("address", wallet.address)
            put("json", gson.toJson(sentChange))
            put("created_at_ms", 2_000L)
            putNull("spent_by_tx_id")
        })
        v5.insert("held_outpoints", null, ContentValues().apply {
            put("outpoint_key", "${liveInput.outpoint.transactionId}:0")
            put("address", wallet.address)
            put("reason", "SIGNED_OFFLINE")
            put("tx_id", queuedTxId)
            put("created_at_ms", 1_000L)
            putNull("expires_at_ms")
        })

        fun insertV5Payment(
            txId: String,
            status: PaymentStatus,
            detail: String? = null,
            rawTx: String? = null,
            broadcastAt: Long? = null,
            updatedAt: Long = 10_000L
        ) {
            v5.insert("payment_records", null, ContentValues().apply {
                put("id", "id-$txId")
                put("tx_id", txId)
                put("from_address", wallet.address)
                put("to_address", recipient)
                put("amount_sompi", 100_000_000L)
                put("fee_sompi", 2_000L)
                put("status", status.name)
                if (detail != null) put("status_detail", detail) else putNull("status_detail")
                if (rawTx != null) put("raw_tx_json", rawTx) else putNull("raw_tx_json")
                put("input_outpoints_json", gson.toJson(listOf("${liveInput.outpoint.transactionId}:0")))
                put("tip_published", 0)
                put("created_at_ms", 5_000L)
                put("updated_at_ms", updatedAt)
                if (broadcastAt != null) put("broadcast_at_ms", broadcastAt) else putNull("broadcast_at_ms")
            })
        }

        val unknownTx = "13".repeat(32)
        val notConfTx = "14".repeat(32)
        val acceptedTx = "15".repeat(32)
        val confirmedTx = "16".repeat(32)
        val expSpentElsewhere = "17".repeat(32)
        val expSpentElsewhereNew = "23".repeat(32)
        val expUncertain = "18".repeat(32)
        val expNeverLeft = "19".repeat(32)
        val failDependency = "20".repeat(32)
        val failClean = "21".repeat(32)
        val failAfterLeave = "22".repeat(32)

        insertV5Payment(queuedTxId, PaymentStatus.SIGNED_OFFLINE, rawTx = queuedRawJson, broadcastAt = null)
        insertV5Payment(sentTxId, PaymentStatus.SENT, broadcastAt = 6_000L)
        insertV5Payment(unknownTx, PaymentStatus.OUTCOME_UNKNOWN, broadcastAt = 6_500L)
        insertV5Payment(notConfTx, PaymentStatus.NOT_CONFIRMED, broadcastAt = 7_000L)
        insertV5Payment(acceptedTx, PaymentStatus.ACCEPTED, broadcastAt = 8_000L, updatedAt = 8_500L)
        insertV5Payment(confirmedTx, PaymentStatus.CONFIRMED, broadcastAt = 9_000L, updatedAt = 9_500L)
        insertV5Payment(expSpentElsewhere, PaymentStatus.EXPIRED, detail = KaspaWalletEngine.LEGACY_SPENT_ELSEWHERE_MESSAGE, broadcastAt = 6_000L)
        insertV5Payment(expSpentElsewhereNew, PaymentStatus.EXPIRED, detail = KaspaWalletEngine.SPENT_ELSEWHERE_MESSAGE, broadcastAt = 6_000L)
        insertV5Payment(expUncertain, PaymentStatus.EXPIRED, detail = KaspaWalletEngine.UNCERTAIN_EXPIRY_MESSAGE, broadcastAt = 6_000L)
        insertV5Payment(expNeverLeft, PaymentStatus.EXPIRED, detail = "Offline expire", broadcastAt = null)
        insertV5Payment(failDependency, PaymentStatus.FAILED, detail = KaspaWalletEngine.DEPENDENCY_FAILED_MESSAGE, broadcastAt = null)
        insertV5Payment(failClean, PaymentStatus.FAILED, detail = "Mass exceeded", broadcastAt = null)
        insertV5Payment(failAfterLeave, PaymentStatus.FAILED, detail = "Rejected later", broadcastAt = 6_100L)

        v5.version = 5
        v5.close()

        // Capture legacy canMakeNewPayment before upgrade using identical field rules
        val migratedDb = KaspaDatabase.openAtPathForTests(ctx, dbFile.absolutePath)
        try {
            val byTx = migratedDb.getPayments(100).associateBy { it.txId }
            assertEquals(13, byTx.size)

            // change_json populated both from pending_change_utxos and fallback from raw_tx_json
            assertEquals(699_000_000L, byTx[queuedTxId]!!.changeUtxo?.utxoEntry?.amount)
            assertEquals(1, byTx[queuedTxId]!!.changeUtxo?.outpoint?.index)
            assertEquals(sentChange, byTx[sentTxId]!!.changeUtxo)

            // left_phone_at_ms copied from broadcast_at_ms
            assertNull(byTx[queuedTxId]!!.leftPhoneAtMs)
            assertEquals(6_000L, byTx[sentTxId]!!.leftPhoneAtMs)
            assertEquals(6_500L, byTx[unknownTx]!!.leftPhoneAtMs)

            // accepted_at_ms copied from updated_at_ms for ACCEPTED/CONFIRMED only
            assertNull(byTx[sentTxId]!!.acceptedAtMs)
            assertEquals(8_500L, byTx[acceptedTx]!!.acceptedAtMs)
            assertEquals(9_500L, byTx[confirmedTx]!!.acceptedAtMs)

            // end_reason backfilled accurately & matches canMakeNewPayment
            assertEquals(PaymentEndReason.SPENT_ELSEWHERE, byTx[expSpentElsewhere]!!.endReason)
            assertEquals(PaymentEndReason.SPENT_ELSEWHERE, byTx[expSpentElsewhereNew]!!.endReason)
            assertEquals(PaymentEndReason.UNCERTAIN, byTx[expUncertain]!!.endReason)
            assertEquals(PaymentEndReason.NEVER_LEFT, byTx[expNeverLeft]!!.endReason)
            assertEquals(PaymentEndReason.DEPENDENCY, byTx[failDependency]!!.endReason)
            assertEquals(PaymentEndReason.CLEAN_REJECT, byTx[failClean]!!.endReason)
            assertEquals(PaymentEndReason.REJECTED_AFTER_LEAVING, byTx[failAfterLeave]!!.endReason)

            assertTrue(KaspaPaymentLifecycle.canMakeNewPayment(byTx[expSpentElsewhere]!!))
            assertTrue(KaspaPaymentLifecycle.canMakeNewPayment(byTx[expSpentElsewhereNew]!!))
            assertFalse(KaspaPaymentLifecycle.canMakeNewPayment(byTx[expUncertain]!!))
            assertTrue(KaspaPaymentLifecycle.canMakeNewPayment(byTx[expNeverLeft]!!))
            assertTrue(KaspaPaymentLifecycle.canMakeNewPayment(byTx[failDependency]!!))
            assertTrue(KaspaPaymentLifecycle.canMakeNewPayment(byTx[failClean]!!))
            assertFalse(KaspaPaymentLifecycle.canMakeNewPayment(byTx[failAfterLeave]!!))
            assertFalse(KaspaPaymentLifecycle.canMakeNewPayment(byTx[sentTxId]!!))
            assertFalse(KaspaPaymentLifecycle.canMakeNewPayment(byTx[acceptedTx]!!))

            // Verify engine snapshot balance over migrated DB:
            // freeCoin (0.4B) + sentChange (0.25B) + queuedTxId's raw_tx_json-migrated SIGNED_OFFLINE change (0.699B) = 1_349_000_000L
            // (liveInput is held by queuedTxId).
            val dummyApi = object : KaspaApi {
                override suspend fun getBalance(address: String) = throw UnsupportedOperationException()
                override suspend fun getUtxos(address: String) = emptyList<UtxoEntry>()
                override suspend fun getFeeEstimate() = throw UnsupportedOperationException()
                override suspend fun getVirtualDaaScore(): Long? = null
                override suspend fun getTransaction(txId: String) = null
                override suspend fun getTransactionAcceptance(txId: String) = null
                override suspend fun getTransactions(address: String, limit: Int) = emptyList<com.bitchat.android.kaspa.core.TransactionResponse>()
                override suspend fun getTransactionsCount(address: String) = com.bitchat.android.kaspa.core.TransactionsCountResponse(0)
                override suspend fun postTransaction(transaction: RawTransaction) = throw UnsupportedOperationException()
            }
            val engine = KaspaWalletEngine(migratedDb, dummyApi, { wallet })
            engine.loadInitialSnapshotSynchronously()
            // Fail-closed after v5->v9 migration: unchecked cached freeCoin is excluded until verified,
            // while own pending change outputs remain spendable.
            assertEquals(250_000_000L + 699_000_000L, engine.state.value.balanceSompi)

            migratedDb.putUtxoCovenantCheck(wallet.address, KaspaWalletEngine.outpointKey(freeCoin.outpoint), isPlainKas = true, nowMs = 10_000L)
            engine.loadInitialSnapshotSynchronously()
            assertEquals(400_000_000L + 250_000_000L + 699_000_000L, engine.state.value.balanceSompi)

            // v5->v7 upgrade dropped legacy tables after copying data.
            val legacyTables = mutableSetOf<String>()
            migratedDb.readableDatabase.rawQuery(
                "SELECT name FROM sqlite_master WHERE type='table' AND name IN ('held_outpoints', 'pending_change_utxos')",
                null
            ).use { c ->
                while (c.moveToNext()) legacyTables += c.getString(0)
            }
            assertTrue("Expected legacy hold/change tables to be dropped in v7", legacyTables.isEmpty())
        } finally {
            migratedDb.close()
            dbFile.delete()
        }
    }

    @Test
    fun upgradeFromV6AndFreshV7OmitLegacyHoldAndChangeTablesWhilePreservingPayments() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val dbFile = File.createTempFile("kaspa_v6_to_v7_", ".db")
        dbFile.delete()

        val v6 = SQLiteDatabase.openOrCreateDatabase(dbFile, null)
        v6.execSQL("CREATE TABLE cached_utxos (outpoint_key TEXT PRIMARY KEY, address TEXT NOT NULL, json TEXT NOT NULL, updated_at_ms INTEGER NOT NULL);")
        v6.execSQL("CREATE TABLE held_outpoints (outpoint_key TEXT PRIMARY KEY, address TEXT NOT NULL, reason TEXT NOT NULL, tx_id TEXT NOT NULL, created_at_ms INTEGER NOT NULL, expires_at_ms INTEGER);")
        v6.execSQL("CREATE TABLE pending_change_utxos (outpoint_key TEXT PRIMARY KEY, address TEXT NOT NULL, json TEXT NOT NULL, created_at_ms INTEGER NOT NULL, spent_by_tx_id TEXT);")
        v6.execSQL(
            """
            CREATE TABLE payment_records (
                id TEXT PRIMARY KEY,
                tx_id TEXT UNIQUE NOT NULL,
                from_address TEXT NOT NULL,
                to_address TEXT NOT NULL,
                amount_sompi INTEGER NOT NULL,
                fee_sompi INTEGER NOT NULL,
                status TEXT NOT NULL,
                status_detail TEXT,
                raw_tx_json TEXT,
                input_outpoints_json TEXT NOT NULL,
                recipient_name TEXT,
                tip_post_id TEXT,
                tip_recipient_pubkey TEXT,
                tip_published INTEGER NOT NULL DEFAULT 0,
                created_at_ms INTEGER NOT NULL,
                updated_at_ms INTEGER NOT NULL,
                broadcast_at_ms INTEGER,
                end_reason TEXT,
                left_phone_at_ms INTEGER,
                handed_off_at_ms INTEGER,
                accepted_at_ms INTEGER,
                change_json TEXT
            );
            """.trimIndent()
        )
        v6.execSQL("CREATE TABLE wallet_state_cache (address TEXT PRIMARY KEY, balance_sompi INTEGER NOT NULL, cached_fee_rate INTEGER NOT NULL, has_received_funds INTEGER NOT NULL, last_synced_ms INTEGER NOT NULL, last_tx_count INTEGER);")
        v6.execSQL("CREATE TABLE verified_tip_receipts (event_id TEXT PRIMARY KEY, tx_id TEXT NOT NULL, post_id TEXT NOT NULL, recipient_pubkey TEXT NOT NULL, recipient_address TEXT NOT NULL, amount_sompi INTEGER NOT NULL, verified INTEGER NOT NULL, checked_at_ms INTEGER NOT NULL, sender_pubkey TEXT);")
        v6.execSQL("CREATE TABLE received_payments (tx_id TEXT NOT NULL, address TEXT NOT NULL, amount_sompi INTEGER NOT NULL, sender_address TEXT, block_time_ms INTEGER NOT NULL, is_accepted INTEGER NOT NULL DEFAULT 0, PRIMARY KEY (address, tx_id));")

        val txId = "31".repeat(32)
        v6.insert("payment_records", null, ContentValues().apply {
            put("id", "v6-id")
            put("tx_id", txId)
            put("from_address", wallet.address)
            put("to_address", recipient)
            put("amount_sompi", 123_000_000L)
            put("fee_sompi", 1_000L)
            put("status", PaymentStatus.FAILED.name)
            put("input_outpoints_json", gson.toJson(listOf("${"88".repeat(32)}:0")))
            put("tip_published", 0)
            put("created_at_ms", 1_000L)
            put("updated_at_ms", 2_000L)
            put("end_reason", PaymentEndReason.CLEAN_REJECT.name)
        })
        v6.version = 6
        v6.close()

        val upgraded = KaspaDatabase.openAtPathForTests(ctx, dbFile.absolutePath)
        try {
            val upgradedTables = mutableSetOf<String>()
            upgraded.readableDatabase.rawQuery("SELECT name FROM sqlite_master WHERE type='table'", null).use { c ->
                while (c.moveToNext()) upgradedTables += c.getString(0)
            }
            assertFalse("held_outpoints" in upgradedTables)
            assertFalse("pending_change_utxos" in upgradedTables)
            assertTrue("utxo_covenant_checks" in upgradedTables)
            val kept = upgraded.getPaymentByTxId(txId)!!
            assertEquals(PaymentStatus.FAILED, kept.status)
            assertEquals(PaymentEndReason.CLEAN_REJECT, kept.endReason)
        } finally {
            upgraded.close()
            dbFile.delete()
        }

        val fresh = KaspaDatabase.createInMemoryForTests(ctx)
        val freshTables = mutableSetOf<String>()
        fresh.readableDatabase.rawQuery("SELECT name FROM sqlite_master WHERE type='table'", null).use { c ->
            while (c.moveToNext()) freshTables += c.getString(0)
        }
        assertFalse("held_outpoints" in freshTables)
        assertFalse("pending_change_utxos" in freshTables)
        assertTrue("payment_records" in freshTables)
        assertTrue("utxo_covenant_checks" in freshTables)
        fresh.close()
    }

    @Test
    fun sameStatusTransitionPreservesTerminalEndReasonAndClearLeftValidatesStatusTransition() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val db = KaspaDatabase.createInMemoryForTests(ctx)
        try {
            val ledger = KaspaPaymentLedger(db, nowMs = { 5_000L })

            val txExp = "f1".repeat(32)
            ledger.create(sampleRecord(txId = txExp))
            ledger.transition(txExp, PaymentStatus.EXPIRED, reason = PaymentEndReason.UNCERTAIN)
            // Re-applying with a different endReason must fail without altering UNCERTAIN.
            try {
                ledger.transition(txExp, PaymentStatus.EXPIRED, reason = PaymentEndReason.SPENT_ELSEWHERE)
                fail("Expected same-status terminal reason overwrite to throw")
            } catch (_: IllegalStateException) {
                // expected
            }
            assertEquals(PaymentEndReason.UNCERTAIN, ledger.getPaymentByTxId(txExp)!!.endReason)
            // Idempotent same-reason transition still succeeds.
            val sameReason = ledger.transition(txExp, PaymentStatus.EXPIRED, reason = PaymentEndReason.UNCERTAIN)
            assertEquals(PaymentEndReason.UNCERTAIN, sameReason.endReason)

            val txFail = "f2".repeat(32)
            ledger.create(sampleRecord(txId = txFail))
            ledger.transition(txFail, PaymentStatus.FAILED, reason = PaymentEndReason.REJECTED_AFTER_LEAVING)
            try {
                ledger.transition(txFail, PaymentStatus.FAILED, reason = PaymentEndReason.CLEAN_REJECT)
                fail("Expected same-status FAILED reason overwrite to throw")
            } catch (_: IllegalStateException) {
                // expected
            }
            assertEquals(PaymentEndReason.REJECTED_AFTER_LEAVING, ledger.getPaymentByTxId(txFail)!!.endReason)

            // clearLeftPhoneNeverConnected must reject an edit that attempts an invalid status regression.
            val txConfirmed = "f3".repeat(32)
            ledger.create(sampleRecord(txId = txConfirmed, status = PaymentStatus.CONFIRMED))
            try {
                ledger.clearLeftPhoneNeverConnected(txConfirmed) {
                    it.copy(status = PaymentStatus.SENT)
                }
                fail("Expected invalid status transition in clearLeftPhoneNeverConnected to throw")
            } catch (_: IllegalStateException) {
                // expected
            }
            assertEquals(PaymentStatus.CONFIRMED, ledger.getPaymentByTxId(txConfirmed)!!.status)
        } finally {
            db.close()
        }
    }

    @Test
    fun v9ToV10MigrationAddsRelayColumnsAndPreservesRelayVerifiedAcrossAccepted() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val dbFile = File.createTempFile("kaspa_v9_to_v10_", ".db").apply { deleteOnExit() }
        dbFile.delete()

        val txId = "d9".repeat(32)
        val txRefute = "da".repeat(32)
        val v9 = SQLiteDatabase.openOrCreateDatabase(dbFile, null)
        v9.execSQL("CREATE TABLE cached_utxos (outpoint_key TEXT PRIMARY KEY, address TEXT NOT NULL, json TEXT NOT NULL, updated_at_ms INTEGER NOT NULL);")
        v9.execSQL(
            """
            CREATE TABLE payment_records (
                id TEXT PRIMARY KEY, tx_id TEXT UNIQUE NOT NULL, from_address TEXT NOT NULL, to_address TEXT NOT NULL,
                amount_sompi INTEGER NOT NULL, fee_sompi INTEGER NOT NULL, status TEXT NOT NULL, status_detail TEXT,
                raw_tx_json TEXT, input_outpoints_json TEXT NOT NULL, recipient_name TEXT, tip_post_id TEXT,
                tip_recipient_pubkey TEXT, tip_published INTEGER NOT NULL DEFAULT 0, created_at_ms INTEGER NOT NULL,
                updated_at_ms INTEGER NOT NULL, broadcast_at_ms INTEGER, end_reason TEXT, left_phone_at_ms INTEGER,
                handed_off_at_ms INTEGER, accepted_at_ms INTEGER, change_json TEXT
            );
            """.trimIndent()
        )
        v9.execSQL("CREATE TABLE wallet_state_cache (address TEXT PRIMARY KEY, cached_balance_sompi INTEGER NOT NULL, cached_fee_rate INTEGER NOT NULL, has_received_funds INTEGER NOT NULL, updated_at_ms INTEGER NOT NULL, last_tx_count INTEGER);")
        v9.execSQL("CREATE TABLE verified_tip_receipts (event_id TEXT PRIMARY KEY, tx_id TEXT NOT NULL, post_id TEXT NOT NULL, recipient_pubkey TEXT NOT NULL, recipient_address TEXT NOT NULL, amount_sompi INTEGER NOT NULL, verified INTEGER NOT NULL, checked_at_ms INTEGER NOT NULL, sender_pubkey TEXT, superseded_event_id TEXT);")
        v9.execSQL("CREATE TABLE received_payments (tx_id TEXT NOT NULL, address TEXT NOT NULL, amount_sompi INTEGER NOT NULL, sender_address TEXT, block_time_ms INTEGER NOT NULL, is_accepted INTEGER NOT NULL DEFAULT 0, PRIMARY KEY (address, tx_id));")
        v9.execSQL("CREATE TABLE utxo_covenant_checks (address TEXT NOT NULL, outpoint_key TEXT NOT NULL, is_plain_kas INTEGER NOT NULL, checked_at_ms INTEGER NOT NULL, PRIMARY KEY (address, outpoint_key));")

        fun insertV9Row(id: String) {
            v9.insert("payment_records", null, ContentValues().apply {
                put("id", id)
                put("tx_id", id)
                put("from_address", wallet.address)
                put("to_address", recipient)
                put("amount_sompi", 150_000_000L)
                put("fee_sompi", 2_000L)
                put("status", PaymentStatus.SIGNED_OFFLINE.name)
                put("input_outpoints_json", gson.toJson(listOf("${"81".repeat(32)}:0")))
                put("tip_published", 0)
                put("created_at_ms", 1_000L)
                put("updated_at_ms", 1_000L)
            })
        }
        insertV9Row(txId)
        insertV9Row(txRefute)
        v9.version = 9
        v9.close()

        val upgraded = KaspaDatabase.openAtPathForTests(ctx, dbFile.absolutePath)
        try {
            assertEquals(10, upgraded.readableDatabase.version)
            val ledger = KaspaPaymentLedger(upgraded, nowMs = { 5_000L })

            val initial = upgraded.getPaymentByTxId(txId)!!
            assertEquals(PaymentStatus.SIGNED_OFFLINE, initial.status)
            assertNull(initial.relayVerifiedAtMs)
            assertFalse(initial.relayRefuted)
            assertFalse(initial.isRelayVerified)
            assertNull(initial.handedOffAtMs)

            // markRelayVerified persists relayVerifiedAtMs and sets handedOffAtMs without altering status or updatedAtMs.
            val relayVerified = ledger.markRelayVerified(txId, atMs = 4_000L)!!
            assertEquals(4_000L, relayVerified.relayVerifiedAtMs)
            assertEquals(4_000L, relayVerified.handedOffAtMs)
            assertEquals(1_000L, relayVerified.updatedAtMs)
            assertTrue(relayVerified.isRelayVerified)

            // Transitioning through SENT -> ACCEPTED preserves relayVerifiedAtMs (no UI downgrade),
            // and CONFIRMED clears it cleanly.
            val sent = ledger.transition(txId, PaymentStatus.SENT)
            assertTrue(sent.isRelayVerified)
            assertEquals(4_000L, sent.relayVerifiedAtMs)

            val accepted = ledger.transition(txId, PaymentStatus.ACCEPTED)
            assertTrue(accepted.isRelayVerified)
            assertEquals(4_000L, accepted.relayVerifiedAtMs)
            assertFalse(accepted.relayRefuted)

            val confirmed = ledger.transition(txId, PaymentStatus.CONFIRMED)
            assertFalse(confirmed.isRelayVerified)
            assertNull(confirmed.relayVerifiedAtMs)
            assertFalse(confirmed.relayRefuted)

            // Revocation clears relayVerifiedAtMs and latches relayRefuted across disk reads.
            ledger.markRelayVerified(txRefute, atMs = 4_500L)
            val revoked = ledger.revokeRelayVerification(txRefute)!!
            assertNull(revoked.relayVerifiedAtMs)
            assertTrue(revoked.relayRefuted)
            assertFalse(revoked.isRelayVerified)
            assertNull(ledger.markRelayVerified(txRefute, atMs = 5_000L))
        } finally {
            upgraded.close()
            dbFile.delete()
        }
    }
}
