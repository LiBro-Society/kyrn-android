package app.kyrn.kaspa

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import app.kyrn.feed.FeedAccount
import app.kyrn.feed.FeedDatabase
import app.kyrn.feed.FeedKeys
import app.kyrn.feed.FeedNetwork
import app.kyrn.feed.FeedPost
import app.kyrn.kaspa.core.BalanceResponse
import app.kyrn.kaspa.core.FeeBucket
import app.kyrn.kaspa.core.FeeEstimateResponse
import app.kyrn.kaspa.core.KaspaAddress
import app.kyrn.kaspa.core.KaspaWalletKey
import app.kyrn.kaspa.core.PostTransactionResponse
import app.kyrn.kaspa.core.RawTransaction
import app.kyrn.kaspa.core.TransactionAcceptanceResponse
import app.kyrn.kaspa.core.TransactionInput
import app.kyrn.kaspa.core.TransactionOutput
import app.kyrn.kaspa.core.TransactionResponse
import app.kyrn.kaspa.core.TransactionsCountResponse
import app.kyrn.kaspa.core.UtxoEntry
import app.kyrn.nostr.NostrKeyCrypto
import app.kyrn.nostr.NostrEvent
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner

@RunWith(RobolectricTestRunner::class)
class KaspaTipReceiptVerifierTest {
    private class StubApi(
        var txs: MutableMap<String, TransactionResponse> = mutableMapOf()
    ) : KaspaApi {
        var getTxCalls = 0
        override suspend fun getBalance(address: String) = BalanceResponse(address, 0L)
        override suspend fun getUtxos(address: String) = emptyList<UtxoEntry>()
        override suspend fun getFeeEstimate() = FeeEstimateResponse(FeeBucket(100.0, 1.0), emptyList(), emptyList())
        override suspend fun getVirtualDaaScore(): Long? = null
        override suspend fun getTransaction(txId: String): TransactionResponse? {
            getTxCalls++
            return txs[txId.lowercase()]
        }
        override suspend fun getTransactionAcceptance(txId: String): TransactionAcceptanceResponse? =
            txs[txId.lowercase()]?.let { TransactionAcceptanceResponse(it.isAccepted, it.transactionId) }
        override suspend fun getTransactions(address: String, limit: Int) = emptyList<TransactionResponse>()
        override suspend fun getTransactionsCount(address: String) = TransactionsCountResponse(0)
        override suspend fun postTransaction(transaction: RawTransaction) = PostTransactionResponse("")
    }

    private fun setActiveAccount(ctx: Context, privHex: String) {
        FeedAccount.useInMemoryVaultsForTests(ctx)
        FeedAccount.resetForTests()
        val parsed = FeedKeys.parsePrivateKey(privHex) as FeedKeys.ParseResult.Ok
        assertTrue(FeedAccount.importKey(ctx, parsed))
    }

    @After
    fun tearDown() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        FeedAccount.resetForTests()
        FeedAccount.accountVaultProvider = null
        FeedAccount.walletVaultProvider = null
        FeedNetwork.offlineForTests = false
        KaspaTipReceiptVerifier.apiOverrideForTests = null
        KaspaTipReceiptVerifier.sharedRateLimiter.reset()
    }

    @Test
    fun acceptsVerifiedAcceptedOutputAndCachesResult() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val db = KaspaDatabase.createInMemoryForTests(ctx)
        val (senderPriv, senderPub) = NostrKeyCrypto.generateKeyPair()
        val (_, recipientPub) = NostrKeyCrypto.generateKeyPair()
        val recipientAddr = KaspaWalletKey.fromWalletSeedHex("22".repeat(32))!!.address
        val spk = KaspaAddress.getScriptPublicKey(recipientAddr)
        val txId = "ab".repeat(32)
        val postId = "cd".repeat(32)
        val api = StubApi(
            mutableMapOf(
                txId to TransactionResponse(
                    transactionId = txId,
                    inputsOrNull = emptyList(),
                    outputs = listOf(TransactionOutput(100_000_000L, spk, recipientAddr, 0)),
                    blockTime = 1_700_000_000_000L,
                    payload = null,
                    isAccepted = true
                )
            )
        )
        val verifier = KaspaTipReceiptVerifier(db, api, nowMs = { 1_000_000L }, rateLimiter = TipVerificationRateLimiter(20))
        val ev = NostrEvent.createKaspaTipReceipt(postId, recipientPub, recipientAddr, 100_000_000L, txId, "", senderPub, senderPriv, 1_700_000)

        val first = verifier.verify(ev) { if (it == recipientPub) recipientAddr else null }
        assertTrue(first is TipVerificationResult.Verified)
        assertEquals(1, api.getTxCalls)

        val second = verifier.verify(ev) { if (it == recipientPub) recipientAddr else null }
        assertTrue(second is TipVerificationResult.Verified)
        assertEquals(1, api.getTxCalls)
    }

    @Test
    fun rejectsUnacceptedSpoofedAddressAndUnderpaidReceipts() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val db = KaspaDatabase.createInMemoryForTests(ctx)
        val (senderPriv, senderPub) = NostrKeyCrypto.generateKeyPair()
        val (_, recipientPub) = NostrKeyCrypto.generateKeyPair()
        val recipientAddr = KaspaWalletKey.fromWalletSeedHex("22".repeat(32))!!.address
        val attackerAddr = KaspaWalletKey.fromWalletSeedHex("33".repeat(32))!!.address
        val postId = "cd".repeat(32)

        val api = StubApi()
        val verifier = KaspaTipReceiptVerifier(db, api, nowMs = { 1_000_000L }, rateLimiter = TipVerificationRateLimiter(20))

        val spoofAddrEv = NostrEvent.createKaspaTipReceipt(postId, recipientPub, attackerAddr, 100_000_000L, "11".repeat(32), "", senderPub, senderPriv, 1_700_001)
        assertTrue(verifier.verify(spoofAddrEv) { recipientAddr } is TipVerificationResult.Rejected)
        assertEquals(0, api.getTxCalls)

        val underpaidTxId = "44".repeat(32)
        api.txs[underpaidTxId] = TransactionResponse(
            transactionId = underpaidTxId,
            inputsOrNull = emptyList(),
            outputs = listOf(TransactionOutput(1_000L, KaspaAddress.getScriptPublicKey(recipientAddr), recipientAddr, 0)),
            blockTime = 1_700_000_000_000L,
            payload = null,
            isAccepted = true
        )
        val underpaidEv = NostrEvent.createKaspaTipReceipt(postId, recipientPub, recipientAddr, 100_000_000L, underpaidTxId, "", senderPub, senderPriv, 1_700_002)
        assertTrue(verifier.verify(underpaidEv) { recipientAddr } is TipVerificationResult.Rejected)

        val unacceptedTxId = "55".repeat(32)
        api.txs[unacceptedTxId] = api.txs[underpaidTxId]!!.copy(transactionId = unacceptedTxId, isAccepted = false, outputs = listOf(TransactionOutput(100_000_000L, KaspaAddress.getScriptPublicKey(recipientAddr), recipientAddr, 0)))
        val unacceptedEv = NostrEvent.createKaspaTipReceipt(postId, recipientPub, recipientAddr, 100_000_000L, unacceptedTxId, "", senderPub, senderPriv, 1_700_003)
        assertTrue(verifier.verify(unacceptedEv) { recipientAddr } is TipVerificationResult.Deferred)
    }

    @Test
    fun rateLimiterCapsChecksPerMinute() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val db = KaspaDatabase.createInMemoryForTests(ctx)
        val (senderPriv, senderPub) = NostrKeyCrypto.generateKeyPair()
        val (_, recipientPub) = NostrKeyCrypto.generateKeyPair()
        val recipientAddr = KaspaWalletKey.fromWalletSeedHex("22".repeat(32))!!.address
        val postId = "cd".repeat(32)
        val api = StubApi()
        val verifier = KaspaTipReceiptVerifier(db, api, nowMs = { 1_000_000L }, rateLimiter = TipVerificationRateLimiter(2))

        val ev1 = NostrEvent.createKaspaTipReceipt(postId, recipientPub, recipientAddr, 100_000_000L, "01".repeat(32), "", senderPub, senderPriv, 100)
        val ev2 = NostrEvent.createKaspaTipReceipt(postId, recipientPub, recipientAddr, 100_000_000L, "02".repeat(32), "", senderPub, senderPriv, 101)
        val ev3 = NostrEvent.createKaspaTipReceipt(postId, recipientPub, recipientAddr, 100_000_000L, "03".repeat(32), "", senderPub, senderPriv, 102)

        verifier.verify(ev1) { recipientAddr }
        verifier.verify(ev2) { recipientAddr }
        val r3 = verifier.verify(ev3) { recipientAddr }
        assertTrue(r3 is TipVerificationResult.Deferred)
        assertEquals(2, api.getTxCalls)
    }

    @Test
    fun feedNetworkProcessInteractionOnlyCountsVerifiedTips() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        FeedNetwork.offlineForTests = true
        val feedDb = FeedDatabase.getInstance(ctx)
        feedDb.wipeAll()
        KaspaDatabase.getInstance(ctx).wipeAll()
        KaspaTipReceiptVerifier.sharedRateLimiter.reset()

        val (authorPriv, authorPub) = NostrKeyCrypto.generateKeyPair()
        val (tipperPriv, tipperPub) = NostrKeyCrypto.generateKeyPair()
        val authorAddr = KaspaWalletKey.fromWalletSeedHex("44".repeat(32))!!.address
        val profileEv = NostrEvent.createMetadata("""{"name":"author","kaspa_address":"$authorAddr"}""", authorPub, authorPriv, 1_000)
        feedDb.putProfileIfNewer(profileEv)

        val postEv = NostrEvent.createTextNote("hello kaspa", authorPub, authorPriv, emptyList(), 1_001)
        feedDb.putPost(FeedPost(postEv.id, authorPub, 1_001, "hello kaspa"), postEv)
        val fakeTxId = "99".repeat(32)
        val goodTxId = "88".repeat(32)
        val api = StubApi(
            mutableMapOf(
                goodTxId to TransactionResponse(
                    transactionId = goodTxId,
                    inputsOrNull = emptyList(),
                    outputs = listOf(TransactionOutput(200_000_000L, KaspaAddress.getScriptPublicKey(authorAddr), authorAddr, 0)),
                    blockTime = 1_700_000_000_000L,
                    payload = null,
                    isAccepted = true
                )
            )
        )
        KaspaTipReceiptVerifier.apiOverrideForTests = api

        val fakeReceipt = NostrEvent.createKaspaTipReceipt(postEv.id, authorPub, authorAddr, 200_000_000L, fakeTxId, "", tipperPub, tipperPriv, 1_002)
        FeedNetwork.processInteractionOrReplyEvent(ctx, fakeReceipt, null)
        assertEquals(0, feedDb.getPostStats(listOf(postEv.id), null).getValue(postEv.id).tipCount)

        val goodReceipt = NostrEvent.createKaspaTipReceipt(postEv.id, authorPub, authorAddr, 200_000_000L, goodTxId, "", tipperPub, tipperPriv, 1_003)
        FeedNetwork.processInteractionOrReplyEvent(ctx, goodReceipt, null)
        assertEquals(1, feedDb.getPostStats(listOf(postEv.id), null).getValue(postEv.id).tipCount)
    }

    @Test
    fun twoReceiptsWithSameTxIdCountOneTipAndOneAlert() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        FeedNetwork.offlineForTests = true
        val feedDb = FeedDatabase.getInstance(ctx)
        feedDb.wipeAll()
        KaspaDatabase.getInstance(ctx).wipeAll()
        KaspaTipReceiptVerifier.sharedRateLimiter.reset()

        val (authorPriv, authorPub) = NostrKeyCrypto.generateKeyPair()
        setActiveAccount(ctx, authorPriv)
        val (tipper1Priv, tipper1Pub) = NostrKeyCrypto.generateKeyPair()
        val (tipper2Priv, tipper2Pub) = NostrKeyCrypto.generateKeyPair()
        val authorAddr = KaspaWalletKey.fromWalletSeedHex("44".repeat(32))!!.address
        feedDb.putProfileIfNewer(
            NostrEvent.createMetadata("""{"name":"author","kaspa_address":"$authorAddr"}""", authorPub, authorPriv, 1_000)
        )

        val postEv = NostrEvent.createTextNote("hello kaspa", authorPub, authorPriv, emptyList(), 1_001)
        feedDb.putPost(FeedPost(postEv.id, authorPub, 1_001, "hello kaspa"), postEv)
        val sharedTxId = "77".repeat(32)
        val api = StubApi(
            mutableMapOf(
                sharedTxId to TransactionResponse(
                    transactionId = sharedTxId,
                    inputsOrNull = emptyList(),
                    outputs = listOf(TransactionOutput(200_000_000L, KaspaAddress.getScriptPublicKey(authorAddr), authorAddr, 0)),
                    blockTime = 1_700_000_000_000L,
                    payload = null,
                    isAccepted = true
                )
            )
        )
        KaspaTipReceiptVerifier.apiOverrideForTests = api

        val earlierEv = NostrEvent.createKaspaTipReceipt(postEv.id, authorPub, authorAddr, 200_000_000L, sharedTxId, "", tipper1Pub, tipper1Priv, 1_500)
        val laterEv = NostrEvent.createKaspaTipReceipt(postEv.id, authorPub, authorAddr, 200_000_000L, sharedTxId, "", tipper2Pub, tipper2Priv, 1_600)

        FeedNetwork.processTipReceiptBatch(ctx, listOf(laterEv, earlierEv), recordAsAlert = true)
        assertEquals(1, feedDb.getPostStats(listOf(postEv.id), null).getValue(postEv.id).tipCount)
        val alertsAfterBatch = feedDb.getAlerts()
        assertEquals(1, alertsAfterBatch.size)
        assertEquals(earlierEv.id, alertsAfterBatch.single().id)

        val backdatedSpoof = NostrEvent.createKaspaTipReceipt(postEv.id, authorPub, authorAddr, 200_000_000L, sharedTxId, "", tipper2Pub, tipper2Priv, 50)
        FeedNetwork.processInteractionOrReplyEvent(ctx, backdatedSpoof, null)
        FeedNetwork.processTipReceiptBatch(ctx, listOf(backdatedSpoof), recordAsAlert = true)
        assertEquals(1, feedDb.getPostStats(listOf(postEv.id), null).getValue(postEv.id).tipCount)
        assertEquals(listOf(earlierEv.id), feedDb.getAlerts().map { it.id })
    }

    @Test
    fun slowTipVerificationNetworkLookupDoesNotBlockConcurrentReceiptCheck() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        FeedNetwork.offlineForTests = true
        val feedDb = FeedDatabase.getInstance(ctx)
        feedDb.wipeAll()
        KaspaDatabase.getInstance(ctx).wipeAll()
        KaspaTipReceiptVerifier.sharedRateLimiter.reset()

        val (authorPriv, authorPub) = NostrKeyCrypto.generateKeyPair()
        val (tipperPriv, tipperPub) = NostrKeyCrypto.generateKeyPair()
        val authorAddr = KaspaWalletKey.fromWalletSeedHex("44".repeat(32))!!.address
        feedDb.putProfileIfNewer(
            NostrEvent.createMetadata("""{"name":"author","kaspa_address":"$authorAddr"}""", authorPub, authorPriv, 1_000)
        )

        val slowPost = NostrEvent.createTextNote("slow post", authorPub, authorPriv, emptyList(), 1_001)
        val fastPost = NostrEvent.createTextNote("fast post", authorPub, authorPriv, emptyList(), 1_002)
        feedDb.putPost(FeedPost(slowPost.id, authorPub, 1_001, "slow post"), slowPost)
        feedDb.putPost(FeedPost(fastPost.id, authorPub, 1_002, "fast post"), fastPost)
        val slowTxId = "a1".repeat(32)
        val fastTxId = "b2".repeat(32)
        val spk = KaspaAddress.getScriptPublicKey(authorAddr)
        val slowStarted = java.util.concurrent.CountDownLatch(1)
        val releaseSlow = java.util.concurrent.CountDownLatch(1)

        KaspaTipReceiptVerifier.apiOverrideForTests = object : KaspaApi {
            override suspend fun getBalance(address: String) = BalanceResponse(address, 0L)
            override suspend fun getUtxos(address: String) = emptyList<UtxoEntry>()
            override suspend fun getFeeEstimate() = FeeEstimateResponse(FeeBucket(100.0, 1.0), emptyList(), emptyList())
            override suspend fun getVirtualDaaScore(): Long? = null
            override suspend fun getTransaction(txId: String): TransactionResponse? {
                if (txId.equals(slowTxId, ignoreCase = true)) {
                    slowStarted.countDown()
                    releaseSlow.await(5, java.util.concurrent.TimeUnit.SECONDS)
                }
                return TransactionResponse(
                    transactionId = txId.lowercase(),
                    inputsOrNull = emptyList(),
                    outputs = listOf(TransactionOutput(100_000_000L, spk, authorAddr, 0)),
                    blockTime = 1_700_000_000_000L,
                    payload = null,
                    isAccepted = true
                )
            }
            override suspend fun getTransactionAcceptance(txId: String) = TransactionAcceptanceResponse(true, txId.lowercase())
            override suspend fun getTransactions(address: String, limit: Int) = emptyList<TransactionResponse>()
            override suspend fun getTransactionsCount(address: String) = TransactionsCountResponse(0)
            override suspend fun postTransaction(transaction: RawTransaction) = PostTransactionResponse("")
        }

        val slowEv = NostrEvent.createKaspaTipReceipt(slowPost.id, authorPub, authorAddr, 100_000_000L, slowTxId, "", tipperPub, tipperPriv, 1_500)
        val fastEv = NostrEvent.createKaspaTipReceipt(fastPost.id, authorPub, authorAddr, 100_000_000L, fastTxId, "", tipperPub, tipperPriv, 1_501)

        val t1 = Thread { FeedNetwork.processInteractionOrReplyEvent(ctx, slowEv, null) }
        t1.start()
        assertTrue(slowStarted.await(5, java.util.concurrent.TimeUnit.SECONDS))

        FeedNetwork.processInteractionOrReplyEvent(ctx, fastEv, null)
        assertEquals(1, feedDb.getPostStats(listOf(fastPost.id), null).getValue(fastPost.id).tipCount)

        releaseSlow.countDown()
        t1.join(5_000)
        assertEquals(1, feedDb.getPostStats(listOf(slowPost.id), null).getValue(slowPost.id).tipCount)
    }

    @Test
    fun signedReceiptProvesPayerUnsignedVerifiesWithoutSenderAndForgedSigRejected() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val db = KaspaDatabase.createInMemoryForTests(ctx)
        val (payerNostrPriv, payerNostrPub) = NostrKeyCrypto.generateKeyPair()
        val (_, recipientPub) = NostrKeyCrypto.generateKeyPair()
        val payerWallet = KaspaWalletKey.fromWalletSeedHex("11".repeat(32))!!
        val wrongWallet = KaspaWalletKey.fromWalletSeedHex("99".repeat(32))!!
        val recipientAddr = KaspaWalletKey.fromWalletSeedHex("22".repeat(32))!!.address
        val spk = KaspaAddress.getScriptPublicKey(recipientAddr)
        val postId = "cd".repeat(32)

        val signedTxId = "a1".repeat(32)
        val unsignedTxId = "b2".repeat(32)
        val forgedTxId = "c3".repeat(32)

        fun txWithInput(txId: String) = TransactionResponse(
            transactionId = txId,
            inputsOrNull = listOf(
                TransactionInput("01".repeat(32), 0, previousOutpointAddress = payerWallet.address, previousOutpointAmount = 200_000_000L)
            ),
            outputs = listOf(TransactionOutput(100_000_000L, spk, recipientAddr, 0)),
            blockTime = 1_700_000_000_000L,
            payload = null,
            isAccepted = true
        )

        val api = StubApi(
            mutableMapOf(
                signedTxId to txWithInput(signedTxId),
                unsignedTxId to txWithInput(unsignedTxId),
                forgedTxId to txWithInput(forgedTxId)
            )
        )
        val verifier = KaspaTipReceiptVerifier(db, api, nowMs = { 1_000_000L }, rateLimiter = TipVerificationRateLimiter(20))

        val validSig = KaspaTipReceiptVerifier.signPayerProof(payerNostrPub, signedTxId, payerWallet.privateKey)
        val signedEv = NostrEvent.createKaspaTipReceipt(
            postId, recipientPub, recipientAddr, 100_000_000L, signedTxId, "",
            payerNostrPub, payerNostrPriv, 1_700_010, kaspaSigHex = validSig
        )
        val signedRes = verifier.verify(signedEv) { if (it == recipientPub) recipientAddr else null }
        assertTrue(signedRes is TipVerificationResult.Verified)
        assertTrue((signedRes as TipVerificationResult.Verified).senderVerified)
        assertEquals(payerNostrPub.lowercase(), db.getVerifiedReceipt(signedEv.id)?.senderPubkey)

        val unsignedEv = NostrEvent.createKaspaTipReceipt(
            postId, recipientPub, recipientAddr, 100_000_000L, unsignedTxId, "",
            payerNostrPub, payerNostrPriv, 1_700_011
        )
        val unsignedRes = verifier.verify(unsignedEv) { if (it == recipientPub) recipientAddr else null }
        assertTrue(unsignedRes is TipVerificationResult.Verified)
        assertFalse((unsignedRes as TipVerificationResult.Verified).senderVerified)
        assertNull(db.getVerifiedReceipt(unsignedEv.id)?.senderPubkey)

        val forgedSig = KaspaTipReceiptVerifier.signPayerProof(payerNostrPub, forgedTxId, wrongWallet.privateKey)
        val forgedEv = NostrEvent.createKaspaTipReceipt(
            postId, recipientPub, recipientAddr, 100_000_000L, forgedTxId, "",
            payerNostrPub, payerNostrPriv, 1_700_012, kaspaSigHex = forgedSig
        )
        assertTrue(verifier.verify(forgedEv) { if (it == recipientPub) recipientAddr else null } is TipVerificationResult.Rejected)
    }

    @Test
    fun receiptForDifferentRecipientDoesNotCountOnPost() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        FeedNetwork.offlineForTests = true
        val feedDb = FeedDatabase.getInstance(ctx)
        feedDb.wipeAll()
        KaspaDatabase.getInstance(ctx).wipeAll()
        KaspaTipReceiptVerifier.sharedRateLimiter.reset()

        val (victimPriv, victimPub) = NostrKeyCrypto.generateKeyPair()
        val (attackerPriv, attackerPub) = NostrKeyCrypto.generateKeyPair()
        val attackerAddr = KaspaWalletKey.fromWalletSeedHex("55".repeat(32))!!.address
        feedDb.putProfileIfNewer(
            NostrEvent.createMetadata("""{"name":"attacker","kaspa_address":"$attackerAddr"}""", attackerPub, attackerPriv, 1_000)
        )
        val victimPost = NostrEvent.createTextNote("victim post", victimPub, victimPriv, emptyList(), 1_001)
        feedDb.putPost(FeedPost(victimPost.id, victimPub, 1_001, "victim post"), victimPost)

        val selfTipTxId = "d4".repeat(32)
        KaspaTipReceiptVerifier.apiOverrideForTests = StubApi(
            mutableMapOf(
                selfTipTxId to TransactionResponse(
                    transactionId = selfTipTxId,
                    inputsOrNull = emptyList(),
                    outputs = listOf(TransactionOutput(100_000_000L, KaspaAddress.getScriptPublicKey(attackerAddr), attackerAddr, 0)),
                    blockTime = 1_700_000_000_000L,
                    payload = null,
                    isAccepted = true
                )
            )
        )

        val spoofPostEv = NostrEvent.createKaspaTipReceipt(
            victimPost.id, attackerPub, attackerAddr, 100_000_000L, selfTipTxId, "", attackerPub, attackerPriv, 1_002
        )
        FeedNetwork.processInteractionOrReplyEvent(ctx, spoofPostEv, null)
        assertEquals(0, feedDb.getPostStats(listOf(victimPost.id), null).getValue(victimPost.id).tipCount)
    }

    @Test
    fun verifyRethrowsCancellationExceptionFromGetTransaction() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val db = KaspaDatabase.createInMemoryForTests(ctx)
        val (senderPriv, senderPub) = NostrKeyCrypto.generateKeyPair()
        val (_, recipientPub) = NostrKeyCrypto.generateKeyPair()
        val recipientAddr = KaspaWalletKey.fromWalletSeedHex("22".repeat(32))!!.address
        val postId = "cd".repeat(32)
        val txId = "e5".repeat(32)

        val cancellingApi = object : KaspaApi {
            override suspend fun getBalance(address: String) = BalanceResponse(address, 0L)
            override suspend fun getUtxos(address: String) = emptyList<UtxoEntry>()
            override suspend fun getFeeEstimate() = FeeEstimateResponse(FeeBucket(100.0, 1.0), emptyList(), emptyList())
            override suspend fun getVirtualDaaScore(): Long? = null
            override suspend fun getTransaction(txId: String): TransactionResponse? {
                throw kotlinx.coroutines.CancellationException("cancelled verify")
            }
            override suspend fun getTransactionAcceptance(txId: String): TransactionAcceptanceResponse? = null
            override suspend fun getTransactions(address: String, limit: Int) = emptyList<TransactionResponse>()
            override suspend fun getTransactionsCount(address: String) = TransactionsCountResponse(0)
            override suspend fun postTransaction(transaction: RawTransaction) = PostTransactionResponse("")
        }

        val verifier = KaspaTipReceiptVerifier(db, cancellingApi, nowMs = { 1_000_000L }, rateLimiter = TipVerificationRateLimiter(20))
        val ev = NostrEvent.createKaspaTipReceipt(postId, recipientPub, recipientAddr, 100_000_000L, txId, "", senderPub, senderPriv, 1_700_020)
        var cancelled = false
        try {
            verifier.verify(ev) { if (it == recipientPub) recipientAddr else null }
        } catch (_: kotlinx.coroutines.CancellationException) {
            cancelled = true
        }
        assertTrue("Expected CancellationException to propagate from verify", cancelled)
    }

    @Test
    fun signedReceiptBeatsBackdatedUnsignedInBatchAndSupersedesPriorUnsignedClaim() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        FeedNetwork.offlineForTests = true
        val feedDb = FeedDatabase.getInstance(ctx)
        val kaspaDb = KaspaDatabase.getInstance(ctx)
        feedDb.wipeAll()
        kaspaDb.wipeAll()
        KaspaTipReceiptVerifier.sharedRateLimiter.reset()

        val (authorPriv, authorPub) = NostrKeyCrypto.generateKeyPair()
        setActiveAccount(ctx, authorPriv)
        val (payerPriv, payerPub) = NostrKeyCrypto.generateKeyPair()
        val (attackerPriv, attackerPub) = NostrKeyCrypto.generateKeyPair()
        val payerWallet = KaspaWalletKey.fromWalletSeedHex("61".repeat(32))!!
        val authorAddr = KaspaWalletKey.fromWalletSeedHex("62".repeat(32))!!.address
        val spk = KaspaAddress.getScriptPublicKey(authorAddr)
        feedDb.putProfileIfNewer(
            NostrEvent.createMetadata("""{"name":"author","kaspa_address":"$authorAddr"}""", authorPub, authorPriv, 1_000)
        )
        val realPost = NostrEvent.createTextNote("real post", authorPub, authorPriv, emptyList(), 1_001)
        val wrongPost = NostrEvent.createTextNote("wrong post", authorPub, authorPriv, emptyList(), 1_002)
        feedDb.putPost(FeedPost(realPost.id, authorPub, 1_001, "real post"), realPost)
        feedDb.putPost(FeedPost(wrongPost.id, authorPub, 1_002, "wrong post"), wrongPost)

        val batchTxId = "f1".repeat(32)
        val supersedeTxId = "f2".repeat(32)
        fun txFor(txId: String) = TransactionResponse(
            transactionId = txId,
            inputsOrNull = listOf(TransactionInput("01".repeat(32), 0, previousOutpointAddress = payerWallet.address, previousOutpointAmount = 200_000_000L)),
            outputs = listOf(TransactionOutput(100_000_000L, spk, authorAddr, 0)),
            blockTime = 1_700_000_000_000L,
            payload = null,
            isAccepted = true
        )
        KaspaTipReceiptVerifier.apiOverrideForTests = StubApi(
            mutableMapOf(
                batchTxId to txFor(batchTxId),
                supersedeTxId to txFor(supersedeTxId)
            )
        )

        val backdatedUnsigned = NostrEvent.createKaspaTipReceipt(
            wrongPost.id, authorPub, authorAddr, 100_000_000L, batchTxId, "", attackerPub, attackerPriv, 1
        )
        val realSignedSig = KaspaTipReceiptVerifier.signPayerProof(payerPub, batchTxId, payerWallet.privateKey)
        val realSigned = NostrEvent.createKaspaTipReceipt(
            realPost.id, authorPub, authorAddr, 100_000_000L, batchTxId, "", payerPub, payerPriv, 2_000, kaspaSigHex = realSignedSig
        )
        FeedNetwork.processTipReceiptBatch(ctx, listOf(backdatedUnsigned, realSigned), recordAsAlert = true)
        assertEquals(1, feedDb.getPostStats(listOf(realPost.id), null).getValue(realPost.id).tipCount)
        assertEquals(0, feedDb.getPostStats(listOf(wrongPost.id), null).getValue(wrongPost.id).tipCount)
        assertEquals(payerPub.lowercase(), kaspaDb.getVerifiedReceiptByTxId(batchTxId)?.senderPubkey)

        val earlierUnsigned = NostrEvent.createKaspaTipReceipt(
            wrongPost.id, authorPub, authorAddr, 100_000_000L, supersedeTxId, "", attackerPub, attackerPriv, 10
        )
        FeedNetwork.processTipReceiptBatch(ctx, listOf(earlierUnsigned), recordAsAlert = true)
        assertEquals(1, feedDb.getPostStats(listOf(wrongPost.id), null).getValue(wrongPost.id).tipCount)
        assertNull(kaspaDb.getVerifiedReceiptByTxId(supersedeTxId)?.senderPubkey)

        val laterSig = KaspaTipReceiptVerifier.signPayerProof(payerPub, supersedeTxId, payerWallet.privateKey)
        val laterSigned = NostrEvent.createKaspaTipReceipt(
            realPost.id, authorPub, authorAddr, 100_000_000L, supersedeTxId, "", payerPub, payerPriv, 2_100, kaspaSigHex = laterSig
        )
        FeedNetwork.processTipReceiptBatch(ctx, listOf(laterSigned), recordAsAlert = true)
        assertEquals(2, feedDb.getPostStats(listOf(realPost.id), null).getValue(realPost.id).tipCount)
        assertEquals(0, feedDb.getPostStats(listOf(wrongPost.id), null).getValue(wrongPost.id).tipCount)
        assertEquals(payerPub.lowercase(), kaspaDb.getVerifiedReceiptByTxId(supersedeTxId)?.senderPubkey)
        assertEquals(laterSigned.id, kaspaDb.getVerifiedReceiptByTxId(supersedeTxId)?.eventId)
        assertEquals(earlierUnsigned.id, kaspaDb.getVerifiedReceiptByTxId(supersedeTxId)?.supersededEventId)
        assertFalse(feedDb.getAlerts().any { it.id == earlierUnsigned.id })
        assertTrue(feedDb.getAlerts().any { it.id == laterSigned.id && it.actorPubkey == payerPub.lowercase() })

        val secondSigned = NostrEvent.createKaspaTipReceipt(
            wrongPost.id, authorPub, authorAddr, 100_000_000L, supersedeTxId, "", payerPub, payerPriv, 2_200, kaspaSigHex = laterSig
        )
        FeedNetwork.processTipReceiptBatch(ctx, listOf(secondSigned), recordAsAlert = true)
        assertEquals(2, feedDb.getPostStats(listOf(realPost.id), null).getValue(realPost.id).tipCount)
        assertEquals(0, feedDb.getPostStats(listOf(wrongPost.id), null).getValue(wrongPost.id).tipCount)
        assertEquals(laterSigned.id, kaspaDb.getVerifiedReceiptByTxId(supersedeTxId)?.eventId)
        assertFalse(feedDb.getAlerts().any { it.id == secondSigned.id })

        FeedNetwork.processTipReceiptBatch(ctx, listOf(earlierUnsigned), recordAsAlert = true)
        assertEquals(2, feedDb.getPostStats(listOf(realPost.id), null).getValue(realPost.id).tipCount)
        assertEquals(0, feedDb.getPostStats(listOf(wrongPost.id), null).getValue(wrongPost.id).tipCount)
        assertEquals(laterSigned.id, kaspaDb.getVerifiedReceiptByTxId(supersedeTxId)?.eventId)
        assertFalse(feedDb.getAlerts().any { it.id == earlierUnsigned.id })
    }

    @Test
    fun cacheHitSignedReceiptStillCleansUpSupersededInteractionAndAlert() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        FeedNetwork.offlineForTests = true
        val feedDb = FeedDatabase.getInstance(ctx)
        val kaspaDb = KaspaDatabase.getInstance(ctx)
        feedDb.wipeAll()
        kaspaDb.wipeAll()
        KaspaTipReceiptVerifier.sharedRateLimiter.reset()

        val (authorPriv, authorPub) = NostrKeyCrypto.generateKeyPair()
        setActiveAccount(ctx, authorPriv)
        val (payerPriv, payerPub) = NostrKeyCrypto.generateKeyPair()
        val (attackerPriv, attackerPub) = NostrKeyCrypto.generateKeyPair()
        val payerWallet = KaspaWalletKey.fromWalletSeedHex("63".repeat(32))!!
        val authorAddr = KaspaWalletKey.fromWalletSeedHex("64".repeat(32))!!.address
        val spk = KaspaAddress.getScriptPublicKey(authorAddr)
        feedDb.putProfileIfNewer(
            NostrEvent.createMetadata("""{"name":"author","kaspa_address":"$authorAddr"}""", authorPub, authorPriv, 1_000)
        )
        val realPost = NostrEvent.createTextNote("real post", authorPub, authorPriv, emptyList(), 1_001)
        val wrongPost = NostrEvent.createTextNote("wrong post", authorPub, authorPriv, emptyList(), 1_002)
        feedDb.putPost(FeedPost(realPost.id, authorPub, 1_001, "real post"), realPost)
        feedDb.putPost(FeedPost(wrongPost.id, authorPub, 1_002, "wrong post"), wrongPost)

        val txId = "f5".repeat(32)
        KaspaTipReceiptVerifier.apiOverrideForTests = StubApi(
            mutableMapOf(
                txId to TransactionResponse(
                    transactionId = txId,
                    inputsOrNull = listOf(TransactionInput("01".repeat(32), 0, previousOutpointAddress = payerWallet.address, previousOutpointAmount = 200_000_000L)),
                    outputs = listOf(TransactionOutput(100_000_000L, spk, authorAddr, 0)),
                    blockTime = 1_700_000_000_000L,
                    payload = null,
                    isAccepted = true
                )
            )
        )

        val earlierUnsigned = NostrEvent.createKaspaTipReceipt(
            wrongPost.id, authorPub, authorAddr, 100_000_000L, txId, "", attackerPub, attackerPriv, 10
        )
        FeedNetwork.processTipReceiptBatch(ctx, listOf(earlierUnsigned), recordAsAlert = true)
        assertEquals(1, feedDb.getPostStats(listOf(wrongPost.id), null).getValue(wrongPost.id).tipCount)
        assertTrue(feedDb.getAlerts().any { it.id == earlierUnsigned.id })

        val sig = KaspaTipReceiptVerifier.signPayerProof(payerPub, txId, payerWallet.privateKey)
        val signedEv = NostrEvent.createKaspaTipReceipt(
            realPost.id, authorPub, authorAddr, 100_000_000L, txId, "", payerPub, payerPriv, 2_100, kaspaSigHex = sig
        )
        val claim = kaspaDb.tryClaimVerifiedReceiptWithSupersede(
            VerifiedTipReceiptCache(
                eventId = signedEv.id,
                txId = txId,
                postId = realPost.id,
                recipientPubkey = authorPub,
                recipientAddress = authorAddr,
                amountSompi = 100_000_000L,
                verified = true,
                checkedAtMs = 2_100_000L,
                senderPubkey = payerPub.lowercase()
            )
        )
        assertTrue(claim.won)
        assertEquals(earlierUnsigned.id, claim.supersededEventId)
        assertEquals(earlierUnsigned.id, kaspaDb.getVerifiedReceipt(signedEv.id)?.supersededEventId)

        FeedNetwork.processTipReceiptBatch(ctx, listOf(signedEv), recordAsAlert = true)
        assertEquals(0, feedDb.getPostStats(listOf(wrongPost.id), null).getValue(wrongPost.id).tipCount)
        assertEquals(1, feedDb.getPostStats(listOf(realPost.id), null).getValue(realPost.id).tipCount)
        assertFalse(feedDb.getAlerts().any { it.id == earlierUnsigned.id })
        assertTrue(feedDb.getAlerts().any { it.id == signedEv.id && it.actorPubkey == payerPub.lowercase() })
    }

    @Test
    fun malformedGsonNullTransactionIdAndOutputsFailClosedWithoutNpe() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val db = KaspaDatabase.createInMemoryForTests(ctx)
        val (senderPriv, senderPub) = NostrKeyCrypto.generateKeyPair()
        val (_, recipientPub) = NostrKeyCrypto.generateKeyPair()
        val recipientAddr = KaspaWalletKey.fromWalletSeedHex("22".repeat(32))!!.address
        val postId = "cd".repeat(32)
        val txId1 = "f3".repeat(32)
        val txId2 = "f4".repeat(32)
        val gson = com.google.gson.Gson()

        val nullIdTx = gson.fromJson("""{"transaction_id":null,"outputs":null,"is_accepted":true}""", TransactionResponse::class.java)
        val nullOutputsTx = gson.fromJson("""{"transaction_id":"$txId2","outputs":null,"is_accepted":true}""", TransactionResponse::class.java)
        val api = StubApi(mutableMapOf(txId1 to nullIdTx, txId2 to nullOutputsTx))
        val verifier = KaspaTipReceiptVerifier(db, api, nowMs = { 1_000_000L }, rateLimiter = TipVerificationRateLimiter(20))

        val ev1 = NostrEvent.createKaspaTipReceipt(postId, recipientPub, recipientAddr, 100_000_000L, txId1, "", senderPub, senderPriv, 1_700_030)
        assertTrue(verifier.verify(ev1) { recipientAddr } is TipVerificationResult.Rejected)

        val ev2 = NostrEvent.createKaspaTipReceipt(postId, recipientPub, recipientAddr, 100_000_000L, txId2, "", senderPub, senderPriv, 1_700_031)
        assertTrue(verifier.verify(ev2) { recipientAddr } is TipVerificationResult.Rejected)
        assertNull(nullOutputsTx.feeSompi)
    }

    @Test
    fun rejectsTipWhoseOnlyOutputToRecipientIsCovenantOrNonPubkey() = runBlocking {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        val db = KaspaDatabase.createInMemoryForTests(ctx)
        val (senderPriv, senderPub) = NostrKeyCrypto.generateKeyPair()
        val (_, recipientPub) = NostrKeyCrypto.generateKeyPair()
        val recipientAddr = KaspaWalletKey.fromWalletSeedHex("22".repeat(32))!!.address
        val spk = KaspaAddress.getScriptPublicKey(recipientAddr)
        val postId = "cd".repeat(32)
        val covIdTx = "c1".repeat(32)
        val covAuthTx = "c2".repeat(32)
        val nonPubkeyTx = "c3".repeat(32)
        val mixedTx = "c4".repeat(32)

        val api = StubApi(
            mutableMapOf(
                covIdTx to TransactionResponse(
                    transactionId = covIdTx,
                    inputsOrNull = emptyList(),
                    outputs = listOf(TransactionOutput(200_000_000L, spk, recipientAddr, 0, covenantId = "aa".repeat(32), scriptPublicKeyType = "pubkey")),
                    blockTime = 1_700_000_000_000L,
                    payload = null,
                    isAccepted = true
                ),
                covAuthTx to TransactionResponse(
                    transactionId = covAuthTx,
                    inputsOrNull = emptyList(),
                    outputs = listOf(TransactionOutput(200_000_000L, spk, recipientAddr, 0, covenantAuthorizingInput = "0", scriptPublicKeyType = "pubkey")),
                    blockTime = 1_700_000_000_000L,
                    payload = null,
                    isAccepted = true
                ),
                nonPubkeyTx to TransactionResponse(
                    transactionId = nonPubkeyTx,
                    inputsOrNull = emptyList(),
                    outputs = listOf(TransactionOutput(200_000_000L, spk, recipientAddr, 0, scriptPublicKeyType = "scripthash")),
                    blockTime = 1_700_000_000_000L,
                    payload = null,
                    isAccepted = true
                ),
                mixedTx to TransactionResponse(
                    transactionId = mixedTx,
                    inputsOrNull = emptyList(),
                    outputs = listOf(
                        TransactionOutput(100_000_000L, spk, recipientAddr, 0, scriptPublicKeyType = "pubkey"),
                        TransactionOutput(500_000_000L, spk, recipientAddr, 1, covenantId = "bb".repeat(32), scriptPublicKeyType = "pubkey")
                    ),
                    blockTime = 1_700_000_000_000L,
                    payload = null,
                    isAccepted = true
                )
            )
        )
        val verifier = KaspaTipReceiptVerifier(db, api, nowMs = { 1_000_000L }, rateLimiter = TipVerificationRateLimiter(20))

        val evCovId = NostrEvent.createKaspaTipReceipt(postId, recipientPub, recipientAddr, 100_000_000L, covIdTx, "", senderPub, senderPriv, 1_700_100)
        assertTrue(verifier.verify(evCovId) { recipientAddr } is TipVerificationResult.Rejected)

        val evCovAuth = NostrEvent.createKaspaTipReceipt(postId, recipientPub, recipientAddr, 100_000_000L, covAuthTx, "", senderPub, senderPriv, 1_700_101)
        assertTrue(verifier.verify(evCovAuth) { recipientAddr } is TipVerificationResult.Rejected)

        val evNonPub = NostrEvent.createKaspaTipReceipt(postId, recipientPub, recipientAddr, 100_000_000L, nonPubkeyTx, "", senderPub, senderPriv, 1_700_102)
        assertTrue(verifier.verify(evNonPub) { recipientAddr } is TipVerificationResult.Rejected)

        val evMixedTooHigh = NostrEvent.createKaspaTipReceipt(postId, recipientPub, recipientAddr, 200_000_000L, mixedTx, "", senderPub, senderPriv, 1_700_103)
        assertTrue(verifier.verify(evMixedTooHigh) { recipientAddr } is TipVerificationResult.Rejected)

        val evMixedPlain = NostrEvent.createKaspaTipReceipt(postId, recipientPub, recipientAddr, 100_000_000L, mixedTx, "", senderPub, senderPriv, 1_700_104)
        assertTrue(verifier.verify(evMixedPlain) { recipientAddr } is TipVerificationResult.Verified)
    }

    @Test
    fun sumOutputsToAddressSupportsV1EcdsaAndV8ScripthashRejectsCovenantsWrongTypesAndTestnet() {
        val v0Addr = KaspaWalletKey.fromWalletSeedHex("22".repeat(32))!!.address
        val v0Spk = KaspaAddress.getScriptPublicKey(v0Addr)
        val v1Addr = KaspaAddress.encode(KaspaAddress.MAINNET_PREFIX, 1.toByte(), ByteArray(33) { idx -> if (idx == 0) 0x02 else (idx + 1).toByte() })
        val v1Spk = KaspaAddress.getScriptPublicKey(v1Addr)
        val v8Addr = KaspaAddress.encode(KaspaAddress.MAINNET_PREFIX, 8.toByte(), ByteArray(32) { idx -> (idx + 7).toByte() })
        val v8Spk = KaspaAddress.getScriptPublicKey(v8Addr)
        val testnetAddr = KaspaAddress.encode("kaspatest", 0.toByte(), ByteArray(32) { 0x33 })
        val testnetSpk = KaspaAddress.getScriptPublicKey(testnetAddr)

        fun txWith(vararg outs: TransactionOutput) = TransactionResponse(
            transactionId = "aa".repeat(32),
            inputsOrNull = emptyList(),
            outputs = outs.toList(),
            blockTime = 1_000L,
            payload = null,
            isAccepted = true
        )

        assertEquals(
            250_000_000L,
            KaspaTipReceiptVerifier.sumOutputsToAddress(
                txWith(TransactionOutput(250_000_000L, v1Spk, v1Addr, 0, scriptPublicKeyType = "pubkeyecdsa")),
                v1Addr
            )
        )
        assertEquals(
            0L,
            KaspaTipReceiptVerifier.sumOutputsToAddress(
                txWith(TransactionOutput(250_000_000L, v1Spk, v1Addr, 0, covenantId = "ab".repeat(32), scriptPublicKeyType = "pubkeyecdsa")),
                v1Addr
            )
        )
        assertEquals(
            0L,
            KaspaTipReceiptVerifier.sumOutputsToAddress(
                txWith(TransactionOutput(250_000_000L, v1Spk, v1Addr, 0, scriptPublicKeyType = "pubkey")),
                v1Addr
            )
        )

        assertEquals(
            300_000_000L,
            KaspaTipReceiptVerifier.sumOutputsToAddress(
                txWith(TransactionOutput(300_000_000L, v8Spk, v8Addr, 0, scriptPublicKeyType = "scripthash")),
                v8Addr
            )
        )
        assertEquals(
            0L,
            KaspaTipReceiptVerifier.sumOutputsToAddress(
                txWith(TransactionOutput(300_000_000L, v8Spk, v8Addr, 0, covenantAuthorizingInput = "0", scriptPublicKeyType = "scripthash")),
                v8Addr
            )
        )
        assertEquals(
            0L,
            KaspaTipReceiptVerifier.sumOutputsToAddress(
                txWith(TransactionOutput(300_000_000L, v8Spk, v8Addr, 0, scriptPublicKeyType = "pubkey")),
                v8Addr
            )
        )

        assertEquals(
            0L,
            KaspaTipReceiptVerifier.sumOutputsToAddress(
                txWith(TransactionOutput(100_000_000L, v0Spk, v0Addr, 0, scriptPublicKeyType = "scripthash")),
                v0Addr
            )
        )

        assertEquals(
            0L,
            KaspaTipReceiptVerifier.sumOutputsToAddress(
                txWith(TransactionOutput(100_000_000L, testnetSpk, testnetAddr, 0, scriptPublicKeyType = "pubkey")),
                testnetAddr
            )
        )
    }
}
