package com.bitchat.android.kaspa

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteException
import androidx.test.core.app.ApplicationProvider
import mockwebserver3.MockResponse
import mockwebserver3.MockWebServer
import okhttp3.OkHttpClient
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
import com.bitchat.android.kaspa.core.TransactionInput
import com.bitchat.android.kaspa.core.TransactionOutput
import com.bitchat.android.kaspa.core.TransactionResponse
import com.bitchat.android.kaspa.core.TransactionsCountResponse
import com.bitchat.android.kaspa.core.UtxoCovenant
import com.bitchat.android.kaspa.core.UtxoData
import com.bitchat.android.kaspa.core.UtxoEntry
import com.google.gson.Gson
import com.google.gson.JsonSyntaxException
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import java.io.File
import java.io.IOException
import java.net.SocketTimeoutException
import java.net.UnknownHostException

@RunWith(RobolectricTestRunner::class)
class KaspaCovenantProtectionTest {

    private val wallet = KaspaWalletKey.fromWalletSeedHex("11".repeat(32))!!
    private val walletB = KaspaWalletKey.fromWalletSeedHex("33".repeat(32))!!
    private val recipientAddr = KaspaWalletKey.fromWalletSeedHex("22".repeat(32))!!.address
    private val ownSpk = KaspaAddress.getScriptPublicKey(wallet.address)
    private val otherSpk = KaspaAddress.getScriptPublicKey(recipientAddr)
    private val gson = Gson()

    private class ControllableKaspaApi(
        var utxos: MutableList<UtxoEntry> = mutableListOf(),
        var offlineError: Exception? = null,
        var getTransactionHandler: ((String) -> TransactionResponse?)? = null,
        var postHandler: ((RawTransaction) -> PostTransactionResponse)? = null
    ) : KaspaApi {
        val txs = mutableMapOf<String, TransactionResponse>()
        val getTransactionCalls = mutableMapOf<String, Int>()
        val postedTxs = mutableListOf<RawTransaction>()
        var onGetUtxos: (() -> Unit)? = null

        override suspend fun getBalance(address: String): BalanceResponse {
            offlineError?.let { throw it }
            return BalanceResponse(address, utxos.filter { it.address.equals(address, ignoreCase = true) }.sumOf { it.utxoEntry.amount })
        }

        override suspend fun getUtxos(address: String): List<UtxoEntry> {
            onGetUtxos?.invoke()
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
            getTransactionHandler?.let { return it(clean) }
            return txs[clean]
        }

        override suspend fun getTransactionAcceptance(txId: String): TransactionAcceptanceResponse? =
            txs[txId.lowercase()]?.let { TransactionAcceptanceResponse(it.isAccepted, it.transactionId) }

        override suspend fun getTransactions(address: String, limit: Int): List<TransactionResponse> = emptyList()

        override suspend fun getTransactionsCount(address: String): TransactionsCountResponse = TransactionsCountResponse(0)

        override suspend fun postTransaction(transaction: RawTransaction): PostTransactionResponse {
            offlineError?.let { throw it }
            postHandler?.let { return it(transaction) }
            val txId = KaspaTransactionId.compute(transaction).lowercase()
            postedTxs += transaction
            txs[txId] = TransactionResponse(txId, emptyList(), emptyList(), 1_000L, null, isAccepted = false)
            return PostTransactionResponse(txId)
        }
    }

    private fun plainTx(txId: String, amount: Long, index: Int = 0, spk: String = ownSpk, addr: String = wallet.address) =
        TransactionResponse(
            transactionId = txId,
            inputsOrNull = emptyList(),
            outputs = listOf(
                TransactionOutput(
                    amount = amount,
                    scriptPublicKey = spk,
                    scriptPublicKeyAddress = addr,
                    index = index,
                    scriptPublicKeyType = "pubkey"
                )
            ),
            blockTime = 1_000L,
            payload = null,
            isAccepted = true
        )

    @Test
    fun gsonParsesOptionalVersionCovenantFieldsAndScriptPublicKeyType() {
        val spkOmitted = gson.fromJson("""{"scriptPublicKey":"$ownSpk"}""", ScriptPublicKey::class.java)
        assertNull(spkOmitted.version)
        assertTrue(spkOmitted.isPlainVersion0)

        val spkV0 = gson.fromJson("""{"scriptPublicKey":"$ownSpk","version":0}""", ScriptPublicKey::class.java)
        assertEquals(0, spkV0.version)
        assertTrue(spkV0.isPlainVersion0)

        val spkV1 = gson.fromJson("""{"scriptPublicKey":"$ownSpk","version":1}""", ScriptPublicKey::class.java)
        assertEquals(1, spkV1.version)
        assertFalse(spkV1.isPlainVersion0)

        val utxoSnake = gson.fromJson(
            """{"amount":100000,"scriptPublicKey":{"scriptPublicKey":"$ownSpk","version":0},"blockDaaScore":500,"isCoinbase":false,"covenant_id":"${"ab".repeat(32)}","covenant_authorizing_input":0}""",
            UtxoData::class.java
        )
        assertTrue(utxoSnake.hasCovenant)
        assertEquals("ab".repeat(32), utxoSnake.covenantId)
        assertEquals("0", utxoSnake.covenantAuthorizingInput)
        assertFalse(utxoSnake.isPlainOwnP2pk(ownSpk))

        val utxoNested = gson.fromJson(
            """{"amount":100000,"scriptPublicKey":{"scriptPublicKey":"$ownSpk"},"blockDaaScore":500,"isCoinbase":false,"covenant":{"covenant_id":"${"cd".repeat(32)}","authorizing_input":1}}""",
            UtxoData::class.java
        )
        assertTrue(utxoNested.hasCovenant)
        assertEquals("cd".repeat(32), utxoNested.covenant?.covenantId)
        assertEquals("1", utxoNested.covenant?.authorizingInput)
        assertFalse(utxoNested.isPlainOwnP2pk(ownSpk))

        val utxoPlain = gson.fromJson(
            """{"amount":100000,"scriptPublicKey":{"scriptPublicKey":"$ownSpk"},"blockDaaScore":500,"isCoinbase":false}""",
            UtxoData::class.java
        )
        assertFalse(utxoPlain.hasCovenant)
        assertTrue(utxoPlain.isPlainOwnP2pk(ownSpk))
        assertFalse(utxoPlain.isPlainOwnP2pk(otherSpk))

        val txOutCovenantInt = gson.fromJson(
            """{"amount":500000,"script_public_key":"$ownSpk","script_public_key_address":"${wallet.address}","script_public_key_type":"pubkey","index":0,"covenant_authorizing_input":0}""",
            TransactionOutput::class.java
        )
        assertTrue(txOutCovenantInt.hasCovenant)
        assertEquals("0", txOutCovenantInt.covenantAuthorizingInput)
        assertFalse(txOutCovenantInt.isPlainPubkeyScript(ownSpk))

        val txOutScriptHash = gson.fromJson(
            """{"amount":500000,"script_public_key":"$ownSpk","script_public_key_address":"${wallet.address}","script_public_key_type":"scripthash","index":0}""",
            TransactionOutput::class.java
        )
        assertFalse(txOutScriptHash.hasCovenant)
        assertFalse(txOutScriptHash.isPlainPubkeyScript(ownSpk))

        val txOutPlain = gson.fromJson(
            """{"amount":500000,"script_public_key":"$ownSpk","script_public_key_address":"${wallet.address}","script_public_key_type":"pubkey","index":0}""",
            TransactionOutput::class.java
        )
        assertFalse(txOutPlain.hasCovenant)
        assertTrue(txOutPlain.isPlainPubkeyScript(ownSpk))
    }

    @Test
    fun covenantCoinsFromBothUtxoFieldsAndTxLookupAreExcludedFromBalanceSelectionAndOfflineCache() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val db = KaspaDatabase.createInMemoryForTests(ctx)
        try {
            val plainTxId = "10".repeat(32)
            val txCovIdTx = "20".repeat(32)
            val txCovAuthTx = "30".repeat(32)
            val utxoFieldCovTx = "40".repeat(32)
            val nonZeroVersionTx = "50".repeat(32)

            val plainCoin = UtxoEntry(wallet.address, Outpoint(plainTxId, 0), UtxoData(500_000_000L, ScriptPublicKey(ownSpk), 5000L, false))
            // Live api.kaspa.org strips covenant fields from /utxos, so tx lookup detects these:
            val txCovIdCoin = UtxoEntry(wallet.address, Outpoint(txCovIdTx, 0), UtxoData(300_000_000L, ScriptPublicKey(ownSpk), 5001L, false))
            val txCovAuthCoin = UtxoEntry(wallet.address, Outpoint(txCovAuthTx, 1), UtxoData(200_000_000L, ScriptPublicKey(ownSpk), 5002L, false))
            // Future /utxos carrying covenant or non-v0 fields directly:
            val utxoFieldCovCoin = UtxoEntry(
                wallet.address,
                Outpoint(utxoFieldCovTx, 0),
                UtxoData(400_000_000L, ScriptPublicKey(ownSpk), 5003L, false, covenant = UtxoCovenant("aa".repeat(32), "0"))
            )
            val nonZeroVersionCoin = UtxoEntry(
                wallet.address,
                Outpoint(nonZeroVersionTx, 0),
                UtxoData(600_000_000L, ScriptPublicKey(ownSpk, version = 1), 5004L, false)
            )

            val api = ControllableKaspaApi(mutableListOf(plainCoin, txCovIdCoin, txCovAuthCoin, utxoFieldCovCoin, nonZeroVersionCoin))
            api.txs[plainTxId] = plainTx(plainTxId, 500_000_000L, index = 0)
            api.txs[txCovIdTx] = TransactionResponse(
                transactionId = txCovIdTx,
                inputsOrNull = emptyList(),
                outputs = listOf(
                    TransactionOutput(300_000_000L, ownSpk, wallet.address, index = 0, covenantId = "ff".repeat(32), scriptPublicKeyType = "pubkey")
                ),
                blockTime = 1_000L,
                payload = null,
                isAccepted = true
            )
            api.txs[txCovAuthTx] = TransactionResponse(
                transactionId = txCovAuthTx,
                inputsOrNull = emptyList(),
                outputs = listOf(
                    TransactionOutput(100_000_000L, otherSpk, recipientAddr, index = 0, scriptPublicKeyType = "pubkey"),
                    TransactionOutput(200_000_000L, ownSpk, wallet.address, index = 1, covenantAuthorizingInput = "0", scriptPublicKeyType = "pubkey")
                ),
                blockTime = 1_000L,
                payload = null,
                isAccepted = true
            )

            val engine = KaspaWalletEngine(db, api, { wallet }, lookupCheckDelayMs = 0L)
            engine.refresh().getOrThrow()

            // Only plainCoin is counted in balance, spendableUtxos, and offline cache
            assertEquals(500_000_000L, engine.state.value.balanceSompi)
            assertEquals(listOf(plainTxId), engine.state.value.spendableUtxos.map { it.outpoint.transactionId })
            assertEquals(listOf(plainTxId), db.getCachedUtxos(wallet.address).map { it.outpoint.transactionId })

            // Direct UTXO-field covenant and version!=0 make zero getTransaction calls and stay uncached (no permanent DB poisoning)
            assertEquals(0, api.getTransactionCalls[utxoFieldCovTx] ?: 0)
            assertEquals(0, api.getTransactionCalls[nonZeroVersionTx] ?: 0)
            assertNull(db.getUtxoCovenantCheck(wallet.address, "$utxoFieldCovTx:0"))
            assertNull(db.getUtxoCovenantCheck(wallet.address, "$nonZeroVersionTx:0"))
            assertEquals(false, db.getUtxoCovenantCheck(wallet.address, "$txCovIdTx:0"))
            assertEquals(false, db.getUtxoCovenantCheck(wallet.address, "$txCovAuthTx:1"))
            assertEquals(true, db.getUtxoCovenantCheck(wallet.address, "$plainTxId:0"))

            // Attempting to spend more than plainCoin fails even though covenant coins have plenty of sompi
            val tooLarge = engine.sendPayment(recipientAddr, 600_000_000L)
            assertTrue(tooLarge is SendOutcome.Failed)
            assertTrue(api.postedTxs.isEmpty())

            // Second refresh reuses cached plain + covenant verdicts with ZERO extra getTransaction calls
            val callsBefore = api.getTransactionCalls.toMap()
            engine.refresh().getOrThrow()
            assertEquals(callsBefore, api.getTransactionCalls)
            assertEquals(500_000_000L, engine.state.value.balanceSompi)
        } finally {
            db.close()
        }
    }

    @Test
    fun uncheckedCoinsAreExcludedOnlineAndOfflineAndCachePersistsAcrossReloadAndClearsOnWipe() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val dbFile = File.createTempFile("covenant_cache_persist_", ".db").apply { deleteOnExit() }
        dbFile.delete()
        val db1 = KaspaDatabase.openAtPathForTests(ctx, dbFile.absolutePath)
        try {
            val verifiedTxId = "61".repeat(32)
            val nullTxId = "62".repeat(32)
            val throwingTxId = "63".repeat(32)
            val sharedMultiTxId = "64".repeat(32)

            val verifiedCoin = UtxoEntry(wallet.address, Outpoint(verifiedTxId, 0), UtxoData(400_000_000L, ScriptPublicKey(ownSpk), 5000L, false))
            val nullCoin = UtxoEntry(wallet.address, Outpoint(nullTxId, 0), UtxoData(300_000_000L, ScriptPublicKey(ownSpk), 5001L, false))
            val throwingCoin = UtxoEntry(wallet.address, Outpoint(throwingTxId, 0), UtxoData(200_000_000L, ScriptPublicKey(ownSpk), 5002L, false))
            // Two UTXOs from one tx (positional outputs: index 0 plain, index 1 covenant) -> only 1 getTransaction call!
            val multiPlain = UtxoEntry(wallet.address, Outpoint(sharedMultiTxId, 0), UtxoData(100_000_000L, ScriptPublicKey(ownSpk), 5003L, false))
            val multiCov = UtxoEntry(wallet.address, Outpoint(sharedMultiTxId, 1), UtxoData(250_000_000L, ScriptPublicKey(ownSpk), 5003L, false))

            val api = ControllableKaspaApi(mutableListOf(verifiedCoin, nullCoin, throwingCoin, multiPlain, multiCov))
            api.txs[verifiedTxId] = plainTx(verifiedTxId, 400_000_000L)
            api.txs[sharedMultiTxId] = TransactionResponse(
                transactionId = sharedMultiTxId,
                inputsOrNull = emptyList(),
                outputs = listOf(
                    TransactionOutput(100_000_000L, ownSpk, wallet.address, index = null, scriptPublicKeyType = "pubkey"),
                    TransactionOutput(250_000_000L, ownSpk, wallet.address, index = null, covenantId = "ee".repeat(32), scriptPublicKeyType = "pubkey")
                ),
                blockTime = 1_000L,
                payload = null,
                isAccepted = true
            )
            api.getTransactionHandler = { id ->
                when (id) {
                    throwingTxId -> throw IOException("temporary lookup failure")
                    nullTxId -> null
                    else -> api.txs[id]
                }
            }

            val engine1 = KaspaWalletEngine(db1, api, { wallet }, lookupCheckDelayMs = 0L)
            engine1.refresh().getOrThrow()

            // Only verifiedCoin (4 KAS) + multiPlain (1 KAS) are counted and cached offline; nullCoin & throwingCoin stay unchecked
            assertEquals(500_000_000L, engine1.state.value.balanceSompi)
            assertEquals(setOf("$verifiedTxId:0", "$sharedMultiTxId:0"), db1.getCachedUtxos(wallet.address).map { KaspaWalletEngine.outpointKey(it.outpoint) }.toSet())
            assertNull(db1.getUtxoCovenantCheck(wallet.address, "$nullTxId:0"))
            assertNull(db1.getUtxoCovenantCheck(wallet.address, "$throwingTxId:0"))
            assertEquals(1, api.getTransactionCalls[sharedMultiTxId])

            // Offline signing uses ONLY verified coins (cannot touch unchecked coins even if injected into cached_utxos)
            db1.replaceCachedUtxos(wallet.address, listOf(verifiedCoin, nullCoin, throwingCoin), 2_000L)
            api.offlineError = UnknownHostException("offline")
            val offlineTooMuch = engine1.sendPayment(recipientAddr, 500_000_000L)
            assertTrue(offlineTooMuch is SendOutcome.Failed)

            val offlineOk = engine1.sendPayment(recipientAddr, 100_000_000L)
            assertTrue(offlineOk is SendOutcome.QueuedOffline)
            val queued = (offlineOk as SendOutcome.QueuedOffline).record
            assertEquals(listOf("$verifiedTxId:0"), queued.inputOutpoints)
            // Own change from offline send is immediately marked plain and spendable for chained offline send
            assertNotNull(queued.changeUtxo)
            assertEquals(true, db1.getUtxoCovenantCheck(wallet.address, KaspaWalletEngine.outpointKey(queued.changeUtxo!!.outpoint)))
            val chainedOffline = engine1.sendPayment(recipientAddr, 100_000_000L)
            assertTrue(chainedOffline is SendOutcome.QueuedOffline)
            db1.close()

            // Reopen DB in a fresh engine -> cached verdicts persist across restart with zero getTransaction calls
            val db2 = KaspaDatabase.openAtPathForTests(ctx, dbFile.absolutePath)
            try {
                assertEquals(true, db2.getUtxoCovenantCheck(wallet.address, "$verifiedTxId:0"))
                assertEquals(false, db2.getUtxoCovenantCheck(wallet.address, "$sharedMultiTxId:1"))

                val api2 = ControllableKaspaApi(mutableListOf(verifiedCoin, multiPlain, multiCov))
                val engine2 = KaspaWalletEngine(db2, api2, { wallet }, lookupCheckDelayMs = 0L)
                engine2.loadSnapshotFromDisk()
                assertEquals(true, engine2.state.value.spendableUtxos.isNotEmpty())

                // Refresh with already-checked coins makes ZERO getTransaction calls for them
                api2.utxos = mutableListOf(verifiedCoin, multiPlain, multiCov)
                engine2.refresh().getOrThrow()
                assertEquals(0, api2.getTransactionCalls[verifiedTxId] ?: 0)
                assertEquals(0, api2.getTransactionCalls[sharedMultiTxId] ?: 0)

                // Chunked lookup works cleanly beyond 500 keys
                val manyVerdicts = (0 until 650).associate { i -> "${"%064x".format(i + 1)}:0" to (i % 2 == 0) }
                db2.putUtxoCovenantChecks(wallet.address, manyVerdicts, 5_000L)
                val readBack = db2.getUtxoCovenantChecks(wallet.address, manyVerdicts.keys)
                assertEquals(650, readBack.size)
                assertEquals(true, readBack["${"%064x".format(1)}:0"])
                assertEquals(false, readBack["${"%064x".format(2)}:0"])

                // wipeAll() clears utxo_covenant_checks completely
                db2.wipeAll()
                assertNull(db2.getUtxoCovenantCheck(wallet.address, "$verifiedTxId:0"))
                assertTrue(db2.getUtxoCovenantChecks(wallet.address, manyVerdicts.keys).isEmpty())
            } finally {
                db2.close()
            }
        } finally {
            dbFile.delete()
        }
    }

    @Test
    fun databaseUpgradesFromV8ToV9AndCreatesCovenantChecksTable() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val dbFile = File.createTempFile("kaspa_v8_to_v9_", ".db").apply { deleteOnExit() }
        dbFile.delete()

        val v8 = SQLiteDatabase.openOrCreateDatabase(dbFile, null)
        v8.execSQL("CREATE TABLE cached_utxos (outpoint_key TEXT PRIMARY KEY, address TEXT NOT NULL, json TEXT NOT NULL, updated_at_ms INTEGER NOT NULL);")
        v8.execSQL(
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
        v8.execSQL("CREATE TABLE wallet_state_cache (address TEXT PRIMARY KEY, cached_balance_sompi INTEGER NOT NULL, cached_fee_rate INTEGER NOT NULL, has_received_funds INTEGER NOT NULL, updated_at_ms INTEGER NOT NULL, last_tx_count INTEGER);")
        v8.execSQL("CREATE TABLE verified_tip_receipts (event_id TEXT PRIMARY KEY, tx_id TEXT NOT NULL, post_id TEXT NOT NULL, recipient_pubkey TEXT NOT NULL, recipient_address TEXT NOT NULL, amount_sompi INTEGER NOT NULL, verified INTEGER NOT NULL, checked_at_ms INTEGER NOT NULL, sender_pubkey TEXT, superseded_event_id TEXT);")
        v8.execSQL("CREATE TABLE received_payments (tx_id TEXT NOT NULL, address TEXT NOT NULL, amount_sompi INTEGER NOT NULL, sender_address TEXT, block_time_ms INTEGER NOT NULL, is_accepted INTEGER NOT NULL DEFAULT 0, PRIMARY KEY (address, tx_id));")

        val oldCoin = UtxoEntry(wallet.address, Outpoint("77".repeat(32), 0), UtxoData(500_000_000L, ScriptPublicKey(ownSpk), 5000L, false))
        v8.insert("cached_utxos", null, ContentValues().apply {
            put("outpoint_key", "${"77".repeat(32)}:0")
            put("address", wallet.address)
            put("json", gson.toJson(oldCoin))
            put("updated_at_ms", 1_000L)
        })
        v8.version = 8
        v8.close()

        val upgraded = KaspaDatabase.openAtPathForTests(ctx, dbFile.absolutePath)
        try {
            assertTrue(upgraded.readableDatabase.version >= 9)
            assertNull(upgraded.getUtxoCovenantCheck(wallet.address, "${"77".repeat(32)}:0"))
            // Fail closed before first online check
            val engine = KaspaWalletEngine(upgraded, ControllableKaspaApi(), { wallet })
            engine.loadInitialSnapshotSynchronously()
            assertEquals(0L, engine.state.value.balanceSompi)
            assertTrue(engine.state.value.spendableUtxos.isEmpty())

            upgraded.putUtxoCovenantCheck(" ${wallet.address.uppercase()} ", " ${"77".repeat(32).uppercase()}:0 ", isPlainKas = true, nowMs = 2_000L)
            assertEquals(true, upgraded.getUtxoCovenantCheck(wallet.address, "${"77".repeat(32)}:0"))
            engine.loadInitialSnapshotSynchronously()
            assertEquals(500_000_000L, engine.state.value.balanceSompi)
        } finally {
            upgraded.close()
            dbFile.delete()
        }
    }

    @Test
    fun spendableLockedFailsClosedWhenAddressIsInvalid() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val db = KaspaDatabase.createInMemoryForTests(ctx)
        try {
            val engine = KaspaWalletEngine(db, ControllableKaspaApi(), { wallet })
            val coin = UtxoEntry("kaspa:notvalid", Outpoint("88".repeat(32), 0), UtxoData(100_000_000L, ScriptPublicKey(ownSpk), 5000L, false))
            db.putUtxoCovenantCheck("kaspa:notvalid", "${"88".repeat(32)}:0", isPlainKas = true, nowMs = 1_000L)
            assertTrue(engine.spendableLocked("kaspa:notvalid", listOf(coin), now = 1_000L).isEmpty())
            assertTrue(engine.spendableLocked("", listOf(coin), now = 1_000L).isEmpty())
        } finally {
            db.close()
        }
    }

    @Test
    fun receivedHistoryExcludesCovenantAndNonPubkeyOutputsAndFailsClosedOnInvalidAddress() {
        val senderAddr = recipientAddr
        val senderInput = TransactionInput("11".repeat(32), 0, senderAddr, 1_000_000_000L)

        val covOnlyTx = TransactionResponse(
            transactionId = "a1".repeat(32),
            inputsOrNull = listOf(senderInput),
            outputs = listOf(
                TransactionOutput(200_000_000L, ownSpk, wallet.address, 0, covenantId = "cc".repeat(32), scriptPublicKeyType = "pubkey")
            ),
            blockTime = 5_000L,
            payload = null,
            subnetworkId = "00".repeat(20),
            isAccepted = true
        )
        val covAuthOnlyTx = TransactionResponse(
            transactionId = "a2".repeat(32),
            inputsOrNull = listOf(senderInput),
            outputs = listOf(
                TransactionOutput(200_000_000L, ownSpk, wallet.address, 0, covenantAuthorizingInput = "0", scriptPublicKeyType = "pubkey")
            ),
            blockTime = 5_001L,
            payload = null,
            subnetworkId = "00".repeat(20),
            isAccepted = true
        )
        val nonPubkeyTypeTx = TransactionResponse(
            transactionId = "a3".repeat(32),
            inputsOrNull = listOf(senderInput),
            outputs = listOf(
                TransactionOutput(200_000_000L, ownSpk, wallet.address, 0, scriptPublicKeyType = "scripthash")
            ),
            blockTime = 5_002L,
            payload = null,
            subnetworkId = "00".repeat(20),
            isAccepted = true
        )
        val mixedTx = TransactionResponse(
            transactionId = "a4".repeat(32),
            inputsOrNull = listOf(senderInput),
            outputs = listOf(
                TransactionOutput(150_000_000L, ownSpk, wallet.address, 0, scriptPublicKeyType = "pubkey"),
                TransactionOutput(300_000_000L, ownSpk, wallet.address, 1, covenantId = "dd".repeat(32), scriptPublicKeyType = "pubkey")
            ),
            blockTime = 5_003L,
            payload = null,
            subnetworkId = "00".repeat(20),
            isAccepted = true
        )

        val res = KaspaWalletEngine.filterReceivedTransactionsWithStatus(
            address = wallet.address,
            txs = listOf(covOnlyTx, covAuthOnlyTx, nonPubkeyTypeTx, mixedTx),
            knownSentTxIds = emptySet()
        )
        assertEquals(listOf("a4".repeat(32)), res.records.map { it.txId })
        assertEquals(150_000_000L, res.records.single().amountSompi)

        val invalidRes = KaspaWalletEngine.filterReceivedTransactionsWithStatus(
            address = "kaspa:notvalid",
            txs = listOf(mixedTx),
            knownSentTxIds = emptySet()
        )
        assertTrue(invalidRes.records.isEmpty())
    }

    @Test
    fun apiUnreachableClassifiesErrorsTogglesWithoutRefreshStartFlickerAndResetsOnWipeAndAddressSwitch() = runBlocking {
        // Pure reachability classifier checks
        assertTrue(KaspaWalletEngine.isApiReachabilityError(UnknownHostException("dns")))
        assertTrue(KaspaWalletEngine.isApiReachabilityError(SocketTimeoutException("timeout")))
        assertTrue(KaspaWalletEngine.isApiReachabilityError(IOException("io")))
        assertTrue(KaspaWalletEngine.isApiReachabilityError(KaspaHttpException(500, "ise")))
        assertTrue(KaspaWalletEngine.isApiReachabilityError(KaspaHttpException(503, "down")))
        assertTrue(KaspaWalletEngine.isApiReachabilityError(KaspaHttpException(408, "timeout")))
        assertTrue(KaspaWalletEngine.isApiReachabilityError(KaspaHttpException(429, "rate limit")))
        assertFalse(KaspaWalletEngine.isApiReachabilityError(JsonSyntaxException("html gateway page")))
        assertFalse(KaspaWalletEngine.isApiReachabilityError(TxIdMismatchException("mismatch")))
        assertFalse(KaspaWalletEngine.isApiReachabilityError(IllegalArgumentException("bad arg")))
        assertFalse(KaspaWalletEngine.isApiReachabilityError(IllegalStateException("bad state")))
        assertFalse(KaspaWalletEngine.isApiReachabilityError(SQLiteException("db error")))
        assertTrue(KaspaWalletEngine.isApiReachabilityError(SendOutcomeUnknownException("aa".repeat(32), KaspaHttpException(502, "bad gateway"))))
        val suppressedTimeout = KaspaHttpException(400, "orphan").apply {
            addSuppressed(SocketTimeoutException("retry timed out"))
        }
        assertTrue(KaspaWalletEngine.isApiReachabilityError(suppressedTimeout))
        val suppressed503 = KaspaHttpException(400, "orphan").apply {
            addSuppressed(KaspaHttpException(503, "upstream down"))
        }
        assertTrue(KaspaWalletEngine.isApiReachabilityError(suppressed503))
        assertFalse(KaspaWalletEngine.isApiReachabilityError(KaspaHttpException(400, "bad request")))
        assertFalse(KaspaWalletEngine.isApiReachabilityError(KaspaHttpException(404, "not found")))
        assertFalse(KaspaWalletEngine.isApiReachabilityError(KaspaHttpException(422, "unprocessable")))
        assertFalse(KaspaWalletEngine.isApiReachabilityError(CancellationException("cancelled")))

        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val db = KaspaDatabase.createInMemoryForTests(ctx)
        try {
            val coinTxId = "91".repeat(32)
            val coin2TxId = "92".repeat(32)
            val coin = UtxoEntry(wallet.address, Outpoint(coinTxId, 0), UtxoData(500_000_000L, ScriptPublicKey(ownSpk), 5000L, false))
            val coin2 = UtxoEntry(wallet.address, Outpoint(coin2TxId, 0), UtxoData(500_000_000L, ScriptPublicKey(ownSpk), 5001L, false))
            var activeWallet = wallet
            val api = ControllableKaspaApi(mutableListOf(coin, coin2))
            api.txs[coinTxId] = plainTx(coinTxId, 500_000_000L)
            api.txs[coin2TxId] = plainTx(coin2TxId, 500_000_000L)

            val engine = KaspaWalletEngine(db, api, { activeWallet }, lookupCheckDelayMs = 0L, orphanWaitDelayMs = 0L)
            engine.refresh().getOrThrow()
            assertFalse(engine.state.value.apiUnreachable)

            // 1. Outage during refresh sets apiUnreachable = true
            api.offlineError = KaspaHttpException(503, "Service Unavailable")
            assertTrue(engine.refresh().isFailure)
            assertTrue(engine.state.value.apiUnreachable)

            // 2. Starting next refresh must NOT clear apiUnreachable mid-flight (no flicker)
            var unreachableAtStartOfNextRefresh: Boolean? = null
            api.onGetUtxos = { unreachableAtStartOfNextRefresh = engine.state.value.apiUnreachable }
            api.offlineError = null
            engine.refresh().getOrThrow()
            assertEquals(true, unreachableAtStartOfNextRefresh)
            assertFalse(engine.state.value.apiUnreachable)
            api.onGetUtxos = null

            // 3. Clean 400 rejection on sendPayment does NOT set apiUnreachable
            api.postHandler = { throw KaspaHttpException(400, "Rejected: mass limit") }
            val rejected = engine.sendPayment(recipientAddr, 100_000_000L)
            assertTrue(rejected is SendOutcome.Failed)
            assertFalse(engine.state.value.apiUnreachable)

            // 4. 503 during sendPayment (postTransaction) sets apiUnreachable = true
            api.postHandler = { throw KaspaHttpException(503, "Upstream down") }
            val unknown = engine.sendPayment(recipientAddr, 100_000_000L)
            assertTrue(unknown is SendOutcome.OutcomeUnknown)
            assertTrue(engine.state.value.apiUnreachable)

            // 5. Polling 502 keeps apiUnreachable = true even if getUtxos succeeded
            api.postHandler = null
            api.getTransactionHandler = { throw KaspaHttpException(502, "Bad Gateway") }
            engine.refresh().getOrThrow()
            assertTrue(engine.state.value.apiUnreachable)

            // 6. flushOfflineQueueLocked 503 during refresh sets apiUnreachable = true even if getUtxos succeeded
            api.getTransactionHandler = null
            api.offlineError = UnknownHostException("offline")
            val queued = engine.sendPayment(recipientAddr, 100_000_000L)
            assertTrue(queued is SendOutcome.QueuedOffline)
            api.offlineError = null
            api.postHandler = { throw KaspaHttpException(503, "Flush upstream down") }
            engine.refresh().getOrThrow()
            assertTrue(engine.state.value.apiUnreachable)
            api.postHandler = null
            engine.refresh().getOrThrow()
            assertFalse(engine.state.value.apiUnreachable)

            // 7. Switching wallet address resets apiUnreachable = false
            api.offlineError = KaspaHttpException(503, "Service Unavailable")
            engine.refresh()
            assertTrue(engine.state.value.apiUnreachable)
            api.offlineError = null
            activeWallet = walletB
            engine.reloadFromDisk()
            assertFalse(engine.state.value.apiUnreachable)

            // 8. Wipe resets apiUnreachable = false
            activeWallet = wallet
            api.offlineError = UnknownHostException("unreachable")
            engine.refresh()
            assertTrue(engine.state.value.apiUnreachable)
            engine.wipe(db)
            assertFalse(engine.state.value.apiUnreachable)
        } finally {
            db.close()
        }
    }

    @Test
    fun addressScopedCacheIsolatesWalletsAndTransientGlitchOrPositionalMismatchDoesNotPoisonDb() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val db = KaspaDatabase.createInMemoryForTests(ctx)
        try {
            val sharedTxId = "b1".repeat(32)
            val key = "$sharedTxId:0"
            val spkB = KaspaAddress.getScriptPublicKey(walletB.address)

            // Cross-address isolation on the same KaspaDatabase
            db.putUtxoCovenantCheck(wallet.address, key, isPlainKas = false, nowMs = 1_000L)
            db.putUtxoCovenantCheck(walletB.address, key, isPlainKas = true, nowMs = 1_000L)
            assertEquals(false, db.getUtxoCovenantCheck(wallet.address, key))
            assertEquals(true, db.getUtxoCovenantCheck(walletB.address, key))

            val coinForB = UtxoEntry(walletB.address, Outpoint(sharedTxId, 0), UtxoData(300_000_000L, ScriptPublicKey(spkB), 5000L, false))
            val engineB = KaspaWalletEngine(db, ControllableKaspaApi(), { walletB })
            assertEquals(listOf(coinForB), engineB.spendableLocked(walletB.address, listOf(coinForB), now = 2_000L))

            // Transient /utxos glitch (wrong version=1) must NOT poison DB; recovers cleanly on next refresh
            val glitchTxId = "b2".repeat(32)
            val glitchedUtxo = UtxoEntry(wallet.address, Outpoint(glitchTxId, 0), UtxoData(400_000_000L, ScriptPublicKey(ownSpk, version = 1), 5000L, false))
            val cleanUtxo = UtxoEntry(wallet.address, Outpoint(glitchTxId, 0), UtxoData(400_000_000L, ScriptPublicKey(ownSpk, version = 0), 5000L, false))
            var clock = 10_000L
            val api = ControllableKaspaApi(mutableListOf(glitchedUtxo))
            api.txs[glitchTxId] = plainTx(glitchTxId, 400_000_000L, index = 0)
            val engine = KaspaWalletEngine(db, api, { wallet }, nowMs = { clock }, lookupCheckDelayMs = 0L)

            engine.refresh().getOrThrow()
            assertEquals(0L, engine.state.value.balanceSompi)
            assertNull(db.getUtxoCovenantCheck(wallet.address, "$glitchTxId:0"))

            api.utxos = mutableListOf(cleanUtxo)
            engine.refresh().getOrThrow()
            assertEquals(400_000_000L, engine.state.value.balanceSompi)
            assertEquals(true, db.getUtxoCovenantCheck(wallet.address, "$glitchTxId:0"))

            // Out-of-order positional TxOutput (index == null) with amount/script mismatch leaves coin unchecked without poisoning DB
            val posTxId = "b3".repeat(32)
            val posCoin = UtxoEntry(wallet.address, Outpoint(posTxId, 0), UtxoData(250_000_000L, ScriptPublicKey(ownSpk), 5001L, false))
            api.utxos = mutableListOf(posCoin)
            api.txs[posTxId] = TransactionResponse(
                transactionId = posTxId,
                inputsOrNull = emptyList(),
                outputs = listOf(
                    // Reordered: output[0] belongs to someone else with different amount, output[1] is ours
                    TransactionOutput(99_000_000L, otherSpk, recipientAddr, index = null, scriptPublicKeyType = "pubkey"),
                    TransactionOutput(250_000_000L, ownSpk, wallet.address, index = null, scriptPublicKeyType = "pubkey")
                ),
                blockTime = 1_000L,
                payload = null,
                isAccepted = true
            )
            engine.refresh().getOrThrow()
            assertEquals(0L, engine.state.value.balanceSompi)
            assertNull(db.getUtxoCovenantCheck(wallet.address, "$posTxId:0"))

            // Soft scriptPublicKeyType mismatch (no hard covenant) also fails closed without poisoning DB
            val softTxId = "b4".repeat(32)
            val softCoin = UtxoEntry(wallet.address, Outpoint(softTxId, 0), UtxoData(150_000_000L, ScriptPublicKey(ownSpk), 5002L, false))
            api.utxos = mutableListOf(softCoin)
            api.txs[softTxId] = TransactionResponse(
                transactionId = softTxId,
                inputsOrNull = emptyList(),
                outputs = listOf(
                    TransactionOutput(150_000_000L, ownSpk, wallet.address, index = 0, scriptPublicKeyType = "unknown_future_type")
                ),
                blockTime = 1_000L,
                payload = null,
                isAccepted = true
            )
            engine.refresh().getOrThrow()
            assertEquals(0L, engine.state.value.balanceSompi)
            assertNull(db.getUtxoCovenantCheck(wallet.address, "$softTxId:0"))

            // Once backoff expires and API returns normal "pubkey", soft-signal coin recovers automatically
            clock += KaspaWalletEngine.MIN_POLL_BACKOFF_MS + 1_000L
            api.txs[softTxId] = plainTx(softTxId, 150_000_000L, index = 0)
            engine.refresh().getOrThrow()
            assertEquals(150_000_000L, engine.state.value.balanceSompi)
            assertEquals(true, db.getUtxoCovenantCheck(wallet.address, "$softTxId:0"))
        } finally {
            db.close()
        }
    }

    @Test
    fun incrementalPersistenceCapBackoffAndSendSkipWhenVerifiedCoinsCover() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val db = KaspaDatabase.createInMemoryForTests(ctx)
        try {
            var clock = 100_000L

            // 1. Incremental per-tx persistence: cancelling mid-loop still keeps earlier verified tx verdicts
            val tx1 = "c1".repeat(32)
            val tx2 = "c2".repeat(32)
            val tx3 = "c3".repeat(32)
            val c1 = UtxoEntry(wallet.address, Outpoint(tx1, 0), UtxoData(900_000_000L, ScriptPublicKey(ownSpk), 5000L, false))
            val c2 = UtxoEntry(wallet.address, Outpoint(tx2, 0), UtxoData(800_000_000L, ScriptPublicKey(ownSpk), 5001L, false))
            val c3 = UtxoEntry(wallet.address, Outpoint(tx3, 0), UtxoData(700_000_000L, ScriptPublicKey(ownSpk), 5002L, false))
            val api = ControllableKaspaApi(mutableListOf(c1, c2, c3))
            api.txs[tx1] = plainTx(tx1, 900_000_000L)
            api.txs[tx2] = plainTx(tx2, 800_000_000L)
            api.getTransactionHandler = { id ->
                if (id == tx3) throw CancellationException("navigated away")
                api.txs[id]
            }
            val engine = KaspaWalletEngine(db, api, { wallet }, nowMs = { clock }, lookupCheckDelayMs = 0L)
            var cancelled = false
            try {
                engine.refresh()
            } catch (_: CancellationException) {
                cancelled = true
            }
            assertTrue(cancelled)
            assertEquals(true, db.getUtxoCovenantCheck(wallet.address, "$tx1:0"))
            assertEquals(true, db.getUtxoCovenantCheck(wallet.address, "$tx2:0"))
            assertNull(db.getUtxoCovenantCheck(wallet.address, "$tx3:0"))

            // 2. Cap MAX_COVENANT_TX_LOOKUPS_PER_PASS = 16, prioritized largest-amount first
            db.wipeAll()
            api.getTransactionHandler = null
            api.getTransactionCalls.clear()
            api.txs.clear()
            val twentyCoins = (1..20).map { i ->
                val id = "%064x".format(i + 100)
                val amt = i * 10_000_000L
                api.txs[id] = plainTx(id, amt)
                UtxoEntry(wallet.address, Outpoint(id, 0), UtxoData(amt, ScriptPublicKey(ownSpk), 5000L + i, false))
            }
            api.utxos = twentyCoins.toMutableList()
            engine.refresh().getOrThrow()
            assertEquals(KaspaWalletEngine.MAX_COVENANT_TX_LOOKUPS_PER_PASS, api.getTransactionCalls.size)
            // Largest 16 (amounts 5..20 KAS) verified first; smallest 4 (1..4 KAS) deferred
            for (i in 5..20) {
                assertEquals(true, db.getUtxoCovenantCheck(wallet.address, "${"%064x".format(i + 100)}:0"))
            }
            for (i in 1..4) {
                assertNull(db.getUtxoCovenantCheck(wallet.address, "${"%064x".format(i + 100)}:0"))
            }
            // Second refresh checks the remaining 4
            engine.refresh().getOrThrow()
            assertEquals(20, api.getTransactionCalls.size)
            for (i in 1..4) {
                assertEquals(true, db.getUtxoCovenantCheck(wallet.address, "${"%064x".format(i + 100)}:0"))
            }

            // 3. Backoff on 404/null: not re-queried until backoff window expires
            val missingTx = "d1".repeat(32)
            val missingCoin = UtxoEntry(wallet.address, Outpoint(missingTx, 0), UtxoData(50_000_000L, ScriptPublicKey(ownSpk), 5100L, false))
            api.utxos = mutableListOf(missingCoin)
            engine.refresh().getOrThrow()
            assertEquals(1, api.getTransactionCalls[missingTx])

            clock += 1_000L // still within MIN_POLL_BACKOFF_MS (5s)
            engine.refresh().getOrThrow()
            assertEquals(1, api.getTransactionCalls[missingTx])

            clock += KaspaWalletEngine.MIN_POLL_BACKOFF_MS
            api.txs[missingTx] = plainTx(missingTx, 50_000_000L)
            engine.refresh().getOrThrow()
            assertEquals(2, api.getTransactionCalls[missingTx])
            assertEquals(true, db.getUtxoCovenantCheck(wallet.address, "$missingTx:0"))

            // 4. sendPayment skips covenant tx lookup when already-verified coins cover amount + fee
            val bigVerifiedTx = "d2".repeat(32)
            val dustUncheckedTx = "d3".repeat(32)
            val bigCoin = UtxoEntry(wallet.address, Outpoint(bigVerifiedTx, 0), UtxoData(500_000_000L, ScriptPublicKey(ownSpk), 5200L, false))
            val dustCoin = UtxoEntry(wallet.address, Outpoint(dustUncheckedTx, 0), UtxoData(5_000_000L, ScriptPublicKey(ownSpk), 5201L, false))
            db.putUtxoCovenantCheck(wallet.address, "$bigVerifiedTx:0", isPlainKas = true, nowMs = clock)
            api.utxos = mutableListOf(bigCoin, dustCoin)
            api.getTransactionCalls.clear()
            val sent = engine.sendPayment(recipientAddr, 100_000_000L, feeRateOverride = 100L)
            assertTrue(sent is SendOutcome.Sent)
            assertEquals(0, api.getTransactionCalls[dustUncheckedTx] ?: 0)
            assertNull(db.getUtxoCovenantCheck(wallet.address, "$dustUncheckedTx:0"))
        } finally {
            db.close()
        }
    }

    @Test
    fun mixedExplicitAndNullIndicesMalformedTxIdAndTestnetAddressesFailClosed() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val db = KaspaDatabase.createInMemoryForTests(ctx)
        try {
            val mixedTx = "e1".repeat(32)
            val malformedTx = "not-64-hex-chars"
            val mixedCoin = UtxoEntry(wallet.address, Outpoint(mixedTx, 0), UtxoData(300_000_000L, ScriptPublicKey(ownSpk), 5000L, false))
            val badIdCoin = UtxoEntry(wallet.address, Outpoint(malformedTx, 0), UtxoData(400_000_000L, ScriptPublicKey(ownSpk), 5001L, false))
            val api = ControllableKaspaApi(mutableListOf(mixedCoin, badIdCoin))
            api.txs[mixedTx] = TransactionResponse(
                transactionId = mixedTx,
                inputsOrNull = emptyList(),
                outputs = listOf(
                    TransactionOutput(300_000_000L, ownSpk, wallet.address, index = 0, scriptPublicKeyType = "pubkey"),
                    TransactionOutput(100_000_000L, otherSpk, recipientAddr, index = null, scriptPublicKeyType = "pubkey")
                ),
                blockTime = 1_000L,
                payload = null,
                isAccepted = true
            )
            val engine = KaspaWalletEngine(db, api, { wallet }, lookupCheckDelayMs = 0L)
            engine.refresh().getOrThrow()

            // Mixed explicit/null indices fail closed without poisoning DB
            assertEquals(0L, engine.state.value.balanceSompi)
            assertTrue(engine.state.value.spendableUtxos.isEmpty())
            assertNull(db.getUtxoCovenantCheck(wallet.address, "$mixedTx:0"))
            // Malformed txId never hits getTransactionOutputs
            assertEquals(0, api.getTransactionCalls[malformedTx] ?: 0)

            // Mainnet guard rejects kaspatest: addresses in spendableLocked and received history
            val testnetAddr = KaspaAddress.encode("kaspatest", 0.toByte(), ByteArray(32) { 0x11 })
            val testnetSpk = KaspaAddress.getScriptPublicKey(testnetAddr)
            val testnetCoin = UtxoEntry(testnetAddr, Outpoint("e2".repeat(32), 0), UtxoData(200_000_000L, ScriptPublicKey(testnetSpk), 5000L, false))
            db.putUtxoCovenantCheck(testnetAddr, "${"e2".repeat(32)}:0", isPlainKas = true, nowMs = 1_000L)
            assertTrue(engine.spendableLocked(testnetAddr, listOf(testnetCoin), now = 2_000L).isEmpty())

            val testnetTx = TransactionResponse(
                transactionId = "e3".repeat(32),
                inputsOrNull = listOf(TransactionInput("11".repeat(32), 0, recipientAddr, 500_000_000L)),
                outputs = listOf(TransactionOutput(200_000_000L, testnetSpk, testnetAddr, 0, scriptPublicKeyType = "pubkey")),
                blockTime = 5_000L,
                payload = null,
                subnetworkId = "00".repeat(20),
                isAccepted = true
            )
            assertTrue(
                KaspaWalletEngine.filterReceivedTransactionsWithStatus(
                    address = testnetAddr,
                    txs = listOf(testnetTx),
                    knownSentTxIds = emptySet()
                ).records.isEmpty()
            )
        } finally {
            db.close()
        }
    }

    @Test
    fun offlineDeviceSuppressesApiUnreachableDuringRefreshSendAndExternalReport() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val db = KaspaDatabase.createInMemoryForTests(ctx)
        try {
            val coinTx = "f1".repeat(32)
            val coin = UtxoEntry(wallet.address, Outpoint(coinTx, 0), UtxoData(500_000_000L, ScriptPublicKey(ownSpk), 5000L, false))
            db.replaceCachedUtxos(wallet.address, listOf(coin), 1_000L)
            db.putUtxoCovenantCheck(wallet.address, "$coinTx:0", isPlainKas = true, nowMs = 1_000L)

            var deviceOnline = false
            val api = ControllableKaspaApi(mutableListOf(coin), offlineError = UnknownHostException("airplane mode"))
            val engine = KaspaWalletEngine(
                db = db,
                api = api,
                walletProvider = { wallet },
                lookupCheckDelayMs = 0L,
                isDeviceOnline = { deviceOnline }
            )
            engine.loadInitialSnapshotSynchronously()

            assertTrue(engine.refresh().isFailure)
            assertFalse(engine.state.value.apiUnreachable)

            val queued = engine.sendPayment(recipientAddr, 100_000_000L)
            assertTrue(queued is SendOutcome.QueuedOffline)
            assertFalse(engine.state.value.apiUnreachable)

            engine.reportReachabilityError()
            assertFalse(engine.state.value.apiUnreachable)

            // Once device is back online, genuine server outage latches apiUnreachable = true
            deviceOnline = true
            api.offlineError = KaspaHttpException(503, "Service Unavailable")
            assertTrue(engine.refresh().isFailure)
            assertTrue(engine.state.value.apiUnreachable)
        } finally {
            db.close()
        }
    }

    @Test
    fun okHttpGetTransactionOutputsUsesOutputsOnlyQueryAndThrowsTxIdMismatchException() = runBlocking {
        val server = MockWebServer()
        server.start()
        val httpClient = OkHttpClient()
        try {
            val api = OkHttpKaspaApiClient(
                baseUrl = server.url("/").toString().trimEnd('/'),
                clientProvider = { httpClient },
                trackConnectionAdvisor = false
            )
            val queriedTxId = "f5".repeat(32)
            val wrongTxId = "f6".repeat(32)

            server.enqueue(
                MockResponse.Builder()
                    .code(200)
                    .addHeader("Connection", "close")
                    .body("""{"transaction_id":"$queriedTxId","outputs":[{"amount":100000,"script_public_key":"$ownSpk","script_public_key_address":"${wallet.address}","index":0,"script_public_key_type":"pubkey"}]}""")
                    .build()
            )
            val ok = api.getTransactionOutputs(queriedTxId)
            assertNotNull(ok)
            assertEquals(1, ok!!.outputs.size)
            val reqPath = server.takeRequest().url.toString()
            assertTrue("Expected outputs-only query params in $reqPath", reqPath.contains("inputs=false&outputs=true&resolve_previous_outpoints=no"))

            server.enqueue(
                MockResponse.Builder()
                    .code(200)
                    .addHeader("Connection", "close")
                    .body("""{"transaction_id":"$wrongTxId","outputs":[]}""")
                    .build()
            )
            var mismatch: Throwable? = null
            try {
                api.getTransactionOutputs(queriedTxId)
            } catch (e: Throwable) {
                mismatch = e
            }
            assertTrue("Expected TxIdMismatchException but got $mismatch", mismatch is TxIdMismatchException)
            assertFalse(KaspaWalletEngine.isApiReachabilityError(mismatch!!))
        } finally {
            httpClient.connectionPool.evictAll()
            server.close()
        }
    }
}
