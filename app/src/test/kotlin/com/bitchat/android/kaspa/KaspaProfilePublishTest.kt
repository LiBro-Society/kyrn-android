package com.bitchat.android.kaspa

import android.content.Context
import com.bitchat.android.feed.AccountBinding
import com.bitchat.android.feed.FeedAccount
import com.bitchat.android.feed.FeedDatabase
import com.bitchat.android.feed.FeedKeys
import com.bitchat.android.feed.FeedNetwork
import com.bitchat.android.feed.PortableBackup
import com.bitchat.android.feed.ProfileEdits
import com.bitchat.android.feed.ProfileFetch
import com.bitchat.android.feed.ProfileMetadata
import com.bitchat.android.feed.ProfilePublisher
import com.bitchat.android.identity.SecureIdentityStateManager
import com.bitchat.android.kaspa.core.BalanceResponse
import com.bitchat.android.kaspa.core.FeeBucket
import com.bitchat.android.kaspa.core.FeeEstimateResponse
import com.bitchat.android.kaspa.core.KaspaAddress
import com.bitchat.android.kaspa.core.KaspaWalletKey
import com.bitchat.android.kaspa.core.LocalKaspaAddress
import com.bitchat.android.kaspa.core.Outpoint
import com.bitchat.android.kaspa.core.PostTransactionResponse
import com.bitchat.android.kaspa.core.RawTransaction
import com.bitchat.android.kaspa.core.ScriptPublicKey
import com.bitchat.android.kaspa.core.TransactionAcceptanceResponse
import com.bitchat.android.kaspa.core.TransactionResponse
import com.bitchat.android.kaspa.core.TransactionsCountResponse
import com.bitchat.android.kaspa.core.UtxoData
import com.bitchat.android.kaspa.core.UtxoEntry
import com.bitchat.android.nostr.NostrCrypto
import com.bitchat.android.nostr.NostrEvent
import com.bitchat.android.nostr.NostrKind
import com.google.gson.JsonParser
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment

@RunWith(RobolectricTestRunner::class)
class KaspaProfilePublishTest {

    private lateinit var context: Context
    private lateinit var db: FeedDatabase

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        KaspaWalletRuntime.resetForTests()
        KaspaDatabase.getInstance(context).wipeAll()
        FeedNetwork.offlineForTests = true
        FeedNetwork.fetchLatestProfileOverrideForTests = null
        FeedAccount.secureProvider = { ctx ->
            SecureIdentityStateManager(
                ctx.getSharedPreferences("test_secure_prefs_profile_publish", Context.MODE_PRIVATE),
                testOnly = true
            )
        }
        context.getSharedPreferences("test_secure_prefs_profile_publish", Context.MODE_PRIVATE).edit().clear().commit()
        KaspaPreferenceManager.wipe(context)
        FeedAccount.resetForTests()
        db = FeedDatabase.getInstance(context)
        db.wipeAll()
    }

    @After
    fun tearDown() = runBlocking {
        KaspaWalletRuntime.resetForTests()
        KaspaDatabase.getInstance(context).wipeAll()
        FeedNetwork.fetchLatestProfileOverrideForTests = null
        FeedAccount.wipe(context)
        FeedAccount.resetForTests()
        context.getSharedPreferences("test_secure_prefs_profile_publish", Context.MODE_PRIVATE).edit().clear().commit()
        FeedAccount.secureProvider = null
        FeedNetwork.offlineForTests = false
        db.wipeAll()
    }

    @Test
    fun importedAccountWithExistingProfileKeepsAllFieldsAndAddsKaspaAddress() = runBlocking {
        val (priv, pub) = NostrCrypto.generateKeyPair()
        val parsed = FeedKeys.parsePrivateKey(priv) as FeedKeys.ParseResult.Ok
        assertTrue(FeedAccount.importKey(context, parsed))
        val inAppAddr = FeedAccount.walletAddress(context)!!

        val existingJson = """
            {"name":"alice","display_name":"Alice B","about":"bio here","picture":"https://example.com/a.png","lud16":"alice@ln.example","custom_tag":"keep-me"}
        """.trimIndent()
        val existingEv = NostrEvent.createMetadata(existingJson, pub, priv, createdAt = 1_700_000_000)
        FeedNetwork.fetchLatestProfileOverrideForTests = {
            ProfileFetch(event = existingEv, versionsSeen = 1, relaysConnected = 2, eoseReceived = 2)
        }

        val res = ProfilePublisher.publishKaspaAddress(context, inAppAddr)
        assertTrue(res is ProfilePublisher.KaspaPublishResult.Added)

        val pending = db.getPendingPublishes(pub).filter { it.event.kind == NostrKind.METADATA }
        assertEquals(1, pending.size)
        val publishedObj = JsonParser.parseString(pending.single().event.content).asJsonObject
        assertEquals("alice", publishedObj.get("name").asString)
        assertEquals("Alice B", publishedObj.get("display_name").asString)
        assertEquals("bio here", publishedObj.get("about").asString)
        assertEquals("https://example.com/a.png", publishedObj.get("picture").asString)
        assertEquals("alice@ln.example", publishedObj.get("lud16").asString)
        assertEquals("keep-me", publishedObj.get("custom_tag").asString)
        assertEquals(inAppAddr, publishedObj.get("kaspa_address").asString)
    }

    @Test
    fun profileLoadFailurePublishesNothingForImportedAccount() = runBlocking {
        val (priv, pub) = NostrCrypto.generateKeyPair()
        val parsed = FeedKeys.parsePrivateKey(priv) as FeedKeys.ParseResult.Ok
        assertTrue(FeedAccount.importKey(context, parsed))
        val inAppAddr = FeedAccount.walletAddress(context)!!

        // Simulate relays failing to respond (connected = 0, eose = 0)
        FeedNetwork.fetchLatestProfileOverrideForTests = {
            ProfileFetch(event = null, versionsSeen = 0, relaysConnected = 0, eoseReceived = 0)
        }

        val res = ProfilePublisher.publishKaspaAddress(context, inAppAddr)
        assertTrue(res is ProfilePublisher.KaspaPublishResult.LoadFailed)
        val pending = db.getPendingPublishes(pub).filter { it.event.kind == NostrKind.METADATA }
        assertTrue(pending.isEmpty())
    }

    @Test
    fun kaspaWalletKeyCachesInMemoryClearsOnWipeAndReturnsNullWhenWordlistFails() = runBlocking {
        assertTrue(FeedAccount.createNew(context))
        val first = FeedAccount.kaspaWalletKey(context)!!
        val second = FeedAccount.kaspaWalletKey(context)!!
        assertEquals(first.address, second.address)
        // Each caller gets its own copy of the key bytes, so zeroing one copy after signing
        // can't zero the cached key or another caller's copy.
        assertTrue(first.privateKey !== second.privateKey)
        assertTrue(first.privateKey.contentEquals(second.privateKey))
        first.privateKey.fill(0)
        assertFalse(second.privateKey.all { it == 0.toByte() })
        assertFalse(FeedAccount.kaspaWalletKey(context)!!.privateKey.all { it == 0.toByte() })

        assertTrue(FeedAccount.wipe(context))
        assertNull(FeedAccount.kaspaWalletKey(context))

        assertTrue(FeedAccount.createNew(context))
        try {
            com.bitchat.android.kaspa.core.Bip39.clearCacheForTests()
            com.bitchat.android.kaspa.core.Bip39.disableFileFallbackForTests = true
            FeedAccount.assetWordlistOpener = { throw java.io.IOException("missing asset") }
            assertNull(FeedAccount.kaspaWalletKey(context))
            assertNull(FeedAccount.walletAddress(context))
        } finally {
            com.bitchat.android.kaspa.core.Bip39.disableFileFallbackForTests = false
            com.bitchat.android.kaspa.core.Bip39.clearCacheForTests()
        }
    }

    @Test
    fun restoreBackupReloadsKaspaWalletRuntimeWithRestoredAddressBalanceAndFilteredPayments() = runBlocking {
        assertTrue(FeedAccount.createNew(context))
        val addrA = FeedAccount.walletAddress(context)!!

        val (privB, _) = NostrCrypto.generateKeyPair()
        val seedB = AccountBinding.generateWalletSeedHex()
        val addrB = KaspaWalletKey.fromWalletSeedHex(seedB)!!.address
        val spkB = ScriptPublicKey(KaspaAddress.getScriptPublicKey(addrB))

        val kaspaDb = KaspaDatabase.getInstance(context)
        kaspaDb.updateWalletState(addrA, 1_000_000_000L, 1L, true, 1_000L)
        KaspaPaymentLedger(kaspaDb).putForTests(
            PaymentRecord(
                id = "old-wallet-pay",
                txId = "1a".repeat(32),
                fromAddress = addrA,
                toAddress = addrB,
                amountSompi = 50_000_000L,
                feeSompi = 2_000L,
                status = PaymentStatus.CONFIRMED,
                createdAtMs = 1_000L,
                updatedAtMs = 1_000L
            )
        )
        kaspaDb.updateWalletState(addrB, 1_500_000_000L, 1L, true, 2_000L)
        KaspaPaymentLedger(kaspaDb).putForTests(
            PaymentRecord(
                id = "restored-wallet-pay",
                txId = "2b".repeat(32),
                fromAddress = addrB,
                toAddress = addrA,
                amountSompi = 75_000_000L,
                feeSompi = 2_000L,
                status = PaymentStatus.CONFIRMED,
                createdAtMs = 2_000L,
                updatedAtMs = 2_000L
            )
        )

        val fakeApi = object : KaspaApi {
            override suspend fun getBalance(address: String) = BalanceResponse(address, 2_500_000_000L)
            override suspend fun getUtxos(address: String): List<UtxoEntry> =
                if (address.equals(addrB, ignoreCase = true)) {
                    listOf(UtxoEntry(addrB, Outpoint("3c".repeat(32), 0), UtxoData(2_500_000_000L, spkB, 5000, false)))
                } else emptyList()
            override suspend fun getFeeEstimate() = FeeEstimateResponse(
                FeeBucket(1.0, 1.0),
                listOf(FeeBucket(1.0, 2.0)),
                listOf(FeeBucket(1.0, 5.0))
            )
            override suspend fun getVirtualDaaScore(): Long? = 10_000L
            override suspend fun getTransaction(txId: String): TransactionResponse? =
                if (txId.equals("3c".repeat(32), ignoreCase = true)) {
                    TransactionResponse(
                        transactionId = txId.lowercase(),
                        inputsOrNull = emptyList(),
                        outputs = listOf(
                            com.bitchat.android.kaspa.core.TransactionOutput(
                                amount = 2_500_000_000L,
                                scriptPublicKey = spkB.scriptPublicKey,
                                scriptPublicKeyAddress = addrB,
                                index = 0,
                                scriptPublicKeyType = "pubkey"
                            )
                        ),
                        blockTime = 1_000L,
                        payload = null,
                        isAccepted = true
                    )
                } else null
            override suspend fun getTransactionAcceptance(txId: String): TransactionAcceptanceResponse? = null
            override suspend fun getTransactions(address: String, limit: Int): List<TransactionResponse> = emptyList()
            override suspend fun getTransactionsCount(address: String) = TransactionsCountResponse(1)
            override suspend fun postTransaction(transaction: RawTransaction): PostTransactionResponse =
                throw UnsupportedOperationException("not used")
        }
        KaspaWalletRuntime.apiForTests = fakeApi

        val engine = KaspaWalletRuntime.engine(context)
        assertEquals(addrA, engine.state.value.address)
        assertEquals(1_000_000_000L, engine.state.value.balanceSompi)
        assertEquals(listOf("old-wallet-pay"), engine.state.value.payments.map { it.id })

        val backupB = PortableBackup.RestoreResult.Ok(privB, seedB, 1_700_050_000L)
        assertTrue(FeedAccount.restoreBackup(context, backupB))

        // Immediately after restoreBackup returns, old address & payments must already be gone
        assertEquals(addrB, engine.state.value.address)
        assertEquals(listOf("restored-wallet-pay"), engine.state.value.payments.map { it.id })

        // Background refresh triggered by reloadAfterRestore brings live balance for restored wallet
        var deadline = 0
        while (deadline < 80 && engine.state.value.balanceSompi != 2_500_000_000L) {
            delay(25)
            deadline++
        }
        assertEquals(addrB, engine.state.value.address)
        assertEquals(2_500_000_000L, engine.state.value.balanceSompi)
        assertEquals(listOf("restored-wallet-pay"), engine.state.value.payments.map { it.id })
    }

    @Test
    fun removeClearsLocalKaspaAddressAndSharingState() = runBlocking {
        assertTrue(FeedAccount.createNew(context))
        val addr = FeedAccount.walletAddress(context)!!
        assertTrue(KaspaPreferenceManager.saveAddress(context, addr))
        KaspaPreferenceManager.setShare(context, true)
        assertEquals(addr, LocalKaspaAddress.value)

        assertTrue(FeedAccount.remove(context))

        assertNull(LocalKaspaAddress.value)
        assertNull(KaspaPreferenceManager.addressFlow.value)
        assertFalse(KaspaPreferenceManager.shareFlow.value)
    }

    @Test
    fun restoreWipesOldAnnouncedAddressAndRestoresNewAddressOnlyWhenProfileShowsOne() = runBlocking {
        assertTrue(FeedAccount.createNew(context))
        val addrA = FeedAccount.walletAddress(context)!!
        assertTrue(KaspaPreferenceManager.saveAddress(context, addrA))
        KaspaPreferenceManager.setShare(context, true)
        assertEquals(addrA, LocalKaspaAddress.value)

        // Restore account B whose profile has no kaspa_address -> wiped and address stays null
        val (privB, _) = NostrCrypto.generateKeyPair()
        val seedB = AccountBinding.generateWalletSeedHex()
        val addrB = KaspaWalletKey.fromWalletSeedHex(seedB)!!.address
        assertNotEquals(addrA, addrB)
        assertTrue(FeedAccount.restoreBackup(context, PortableBackup.RestoreResult.Ok(privB, seedB, 1_700_060_000L)))

        assertNull(LocalKaspaAddress.value)
        assertNotEquals(addrA, LocalKaspaAddress.value)
        assertNull(KaspaPreferenceManager.addressFlow.value)
        assertFalse(KaspaPreferenceManager.shareFlow.value)
        assertFalse(FeedAccount.kaspaInProfile.value)

        // Enable announcing for B, then restore account C whose verified profile shows a kaspa_address
        assertTrue(KaspaPreferenceManager.saveAddress(context, addrB))
        KaspaPreferenceManager.setShare(context, true)
        assertEquals(addrB, LocalKaspaAddress.value)

        val (privC, pubC) = NostrCrypto.generateKeyPair()
        val seedC = AccountBinding.generateWalletSeedHex()
        val addrC = KaspaWalletKey.fromWalletSeedHex(seedC)!!.address
        db.putProfileIfNewer(
            NostrEvent.createMetadata("""{"name":"carol","kaspa_address":"$addrC"}""", pubC, privC, createdAt = 1_700_070_000)
        )
        assertTrue(FeedAccount.restoreBackup(context, PortableBackup.RestoreResult.Ok(privC, seedC, 1_700_070_000L)))

        assertNull(LocalKaspaAddress.value)
        assertNotEquals(addrB, LocalKaspaAddress.value)
        assertEquals(addrC, KaspaPreferenceManager.addressFlow.value)
        assertFalse(KaspaPreferenceManager.shareFlow.value)
        assertTrue(FeedAccount.kaspaInProfile.value)
    }

    @Test
    fun publishFirstProfileAutoPublishesInAppKaspaAddressAndKeepsMeshSharingOff() = runBlocking {
        assertTrue(FeedAccount.createNew(context))
        val pub = FeedAccount.state.value.publicKeyHex!!
        val inAppAddr = FeedAccount.walletAddress(context)!!

        val res = ProfilePublisher.publishFirstProfile(context, "  New User  ")
        assertTrue(res is ProfilePublisher.Result.Sent)

        assertEquals(inAppAddr, KaspaPreferenceManager.addressFlow.value)
        assertTrue(FeedAccount.kaspaInProfile.value)
        assertFalse(KaspaPreferenceManager.shareFlow.value)
        assertNull(LocalKaspaAddress.value)

        val pending = db.getPendingPublishes(pub).filter { it.event.kind == NostrKind.METADATA }
        assertEquals(1, pending.size)
        val obj = JsonParser.parseString(pending.single().event.content).asJsonObject
        assertEquals("New User", obj.get("name").asString)
        assertEquals(inAppAddr, obj.get("kaspa_address").asString)
    }

    @Test
    fun editingImportedProfileWithoutSwitchingWalletPreservesExistingKaspaAddress() = runBlocking {
        val (priv, pub) = NostrCrypto.generateKeyPair()
        val parsed = FeedKeys.parsePrivateKey(priv) as FeedKeys.ParseResult.Ok
        assertTrue(FeedAccount.importKey(context, parsed))
        val otherWalletAddr = KaspaWalletKey.fromWalletSeedHex("44".repeat(32))!!.address
        assertNotEquals(FeedAccount.walletAddress(context), otherWalletAddr)

        val base = ProfileMetadata.parse(
            """{"name":"old","about":"old bio","kaspa_address":"$otherWalletAddr","lud16":"a@b.example"}"""
        )!!.raw

        val res = ProfilePublisher.publish(
            context = context,
            base = base,
            baseCreatedAt = 1_700_000_000,
            edits = ProfileEdits(name = "new", about = "new bio", picture = "")
        )
        assertTrue(res is ProfilePublisher.Result.Sent)
        assertFalse(FeedAccount.kaspaInProfile.value)

        val pending = db.getPendingPublishes(pub).filter { it.event.kind == NostrKind.METADATA }
        assertEquals(1, pending.size)
        val obj = JsonParser.parseString(pending.single().event.content).asJsonObject
        assertEquals("new", obj.get("name").asString)
        assertEquals("new bio", obj.get("about").asString)
        assertEquals("a@b.example", obj.get("lud16").asString)
        assertEquals(otherWalletAddr, obj.get("kaspa_address").asString)
    }

    @Test
    fun restoreBackupDoesNotMarkPreferencesSyncedWhenProfilePointsToDifferentWallet() = runBlocking {
        val (privD, pubD) = NostrCrypto.generateKeyPair()
        val seedD = AccountBinding.generateWalletSeedHex()
        val addrD = KaspaWalletKey.fromWalletSeedHex(seedD)!!.address
        val otherAddr = KaspaWalletKey.fromWalletSeedHex("55".repeat(32))!!.address
        assertNotEquals(addrD, otherAddr)

        db.putProfileIfNewer(
            NostrEvent.createMetadata("""{"name":"dave","kaspa_address":"$otherAddr"}""", pubD, privD, createdAt = 1_700_080_000)
        )
        assertTrue(FeedAccount.restoreBackup(context, PortableBackup.RestoreResult.Ok(privD, seedD, 1_700_080_000L)))

        assertNull(KaspaPreferenceManager.addressFlow.value)
        assertFalse(FeedAccount.kaspaInProfile.value)
    }

    @Test
    fun createNewAndImportKeyReloadAlreadyInitializedKaspaWalletRuntime() = runBlocking {
        // Simulates AppShell initializing KaspaWalletRuntime while WelcomeSheet is open (no account yet).
        val engine = KaspaWalletRuntime.engine(context)
        assertNull(engine.state.value.address)

        assertTrue(FeedAccount.createNew(context))
        val createdAddr = FeedAccount.walletAddress(context)!!
        assertEquals(createdAddr, engine.state.value.address)

        val (priv, _) = NostrCrypto.generateKeyPair()
        val parsed = FeedKeys.parsePrivateKey(priv) as FeedKeys.ParseResult.Ok
        assertTrue(FeedAccount.importKey(context, parsed))
        assertEquals(FeedAccount.walletAddress(context)!!, engine.state.value.address)
    }

    @Test
    fun editingProfilePreservesNewerExternalKaspaAddressEvenWhenLocalKaspaInProfileIsTrue() = runBlocking {
        assertTrue(FeedAccount.createNew(context))
        val pub = FeedAccount.state.value.publicKeyHex!!
        val inAppAddr = FeedAccount.walletAddress(context)!!
        assertTrue(KaspaPreferenceManager.saveAddress(context, inAppAddr))
        FeedAccount.setKaspaInProfile(context, true)

        val otherAddr = KaspaWalletKey.fromWalletSeedHex("66".repeat(32))!!.address
        assertNotEquals(inAppAddr, otherAddr)

        // Newer profile fetched from relays changed kaspa_address to another wallet
        val baseWithOther = ProfileMetadata.parse("""{"name":"alice","kaspa_address":"$otherAddr"}""")!!.raw
        val resOther = ProfilePublisher.publish(
            context = context,
            base = baseWithOther,
            baseCreatedAt = 1_700_000_000,
            edits = ProfileEdits("alice2", "bio", "")
        )
        assertTrue(resOther is ProfilePublisher.Result.Sent)
        val latestOther = db.getPendingPublishes(pub).filter { it.event.kind == NostrKind.METADATA }.maxBy { it.event.createdAt }
        assertEquals(otherAddr, JsonParser.parseString(latestOther.event.content).asJsonObject.get("kaspa_address").asString)

        // Newer profile fetched from relays removed kaspa_address completely
        val baseRemoved = ProfileMetadata.parse("""{"name":"alice2"}""")!!.raw
        val resRemoved = ProfilePublisher.publish(
            context = context,
            base = baseRemoved,
            baseCreatedAt = 1_700_000_100,
            edits = ProfileEdits("alice3", "bio2", "")
        )
        assertTrue(resRemoved is ProfilePublisher.Result.Sent)
        val latestRemoved = db.getPendingPublishes(pub).filter { it.event.kind == NostrKind.METADATA }.maxBy { it.event.createdAt }
        assertFalse(JsonParser.parseString(latestRemoved.event.content).asJsonObject.has("kaspa_address"))
    }

    @Test
    fun publishFirstProfileAbortsWhenAccountSwitchedOrWiped() = runBlocking {
        assertTrue(FeedAccount.createNew(context))
        val createdPub = FeedAccount.state.value.publicKeyHex!!

        val (privB, pubB) = NostrCrypto.generateKeyPair()
        val parsedB = FeedKeys.parsePrivateKey(privB) as FeedKeys.ParseResult.Ok
        assertTrue(FeedAccount.importKey(context, parsedB))

        val res = ProfilePublisher.publishFirstProfile(context, "Stale Name", expectedPubkeyHex = createdPub)
        assertTrue(res is ProfilePublisher.Result.NoAccount)
        assertNull(KaspaPreferenceManager.addressFlow.value)
        assertFalse(FeedAccount.kaspaInProfile.value)
        assertTrue(db.getPendingPublishes(pubB).filter { it.event.kind == NostrKind.METADATA }.isEmpty())

        assertTrue(FeedAccount.wipe(context))
        val resWiped = ProfilePublisher.publishFirstProfile(context, "Stale Name", expectedPubkeyHex = createdPub)
        assertTrue(resWiped is ProfilePublisher.Result.NoAccount)
        assertNull(KaspaPreferenceManager.addressFlow.value)
        assertFalse(FeedAccount.kaspaInProfile.value)
    }

    @Test
    fun importKeyAndCreateNewClearPriorKaspaShareAndAnnouncedAddress() = runBlocking {
        assertTrue(FeedAccount.createNew(context))
        val addrA = FeedAccount.walletAddress(context)!!
        assertTrue(KaspaPreferenceManager.saveAddress(context, addrA))
        KaspaPreferenceManager.setShare(context, true)
        assertEquals(addrA, LocalKaspaAddress.value)

        val (privB, _) = NostrCrypto.generateKeyPair()
        val parsedB = FeedKeys.parsePrivateKey(privB) as FeedKeys.ParseResult.Ok
        assertTrue(FeedAccount.importKey(context, parsedB))
        assertNull(LocalKaspaAddress.value)
        assertNull(KaspaPreferenceManager.addressFlow.value)
        assertFalse(KaspaPreferenceManager.shareFlow.value)

        val addrB = FeedAccount.walletAddress(context)!!
        assertTrue(KaspaPreferenceManager.saveAddress(context, addrB))
        KaspaPreferenceManager.setShare(context, true)
        assertEquals(addrB, LocalKaspaAddress.value)

        assertTrue(FeedAccount.createNew(context))
        assertNull(LocalKaspaAddress.value)
        assertNull(KaspaPreferenceManager.addressFlow.value)
        assertFalse(KaspaPreferenceManager.shareFlow.value)
    }
}
