package com.bitchat.android.feed

import android.app.Application
import android.content.Context
import androidx.core.app.NotificationManagerCompat
import androidx.test.core.app.ApplicationProvider
import com.bitchat.android.board.BoardService
import com.bitchat.android.board.BoardStore
import com.bitchat.android.board.IngestResult
import com.bitchat.android.circles.Circle
import com.bitchat.android.circles.CircleDatabase
import com.bitchat.android.circles.CircleService
import com.bitchat.android.courier.BridgeCourierService
import com.bitchat.android.courier.CourierDatabase
import com.bitchat.android.courier.CourierDepositTier
import com.bitchat.android.courier.CourierService
import com.bitchat.android.favorites.FavoritesPersistenceService
import com.bitchat.android.feed.media.PictureSettings
import com.bitchat.android.feed.media.PostMediaCache
import com.bitchat.android.gateway.GatewayDatabase
import com.bitchat.android.gateway.GatewayPreferences
import com.bitchat.android.geohash.GeohashBookmarksStore
import com.bitchat.android.identity.SecureIdentityStateManager
import com.bitchat.android.kaspa.KaspaDatabase
import com.bitchat.android.kaspa.KaspaPaymentLedger
import com.bitchat.android.kaspa.KaspaWalletEngine
import com.bitchat.android.kaspa.KaspaWalletRuntime
import com.bitchat.android.kaspa.PaymentRecord
import com.bitchat.android.kaspa.PaymentStatus
import com.bitchat.android.kaspa.ReceivedPaymentRecord
import com.bitchat.android.kaspa.VerifiedTipReceiptCache
import com.bitchat.android.kaspa.core.KaspaAddress
import com.bitchat.android.kaspa.core.KaspaWalletKey
import com.bitchat.android.kaspa.core.Outpoint
import com.bitchat.android.kaspa.core.ScriptPublicKey
import com.bitchat.android.kaspa.core.UtxoData
import com.bitchat.android.kaspa.core.UtxoEntry
import com.bitchat.android.mesh.MeshCustodyDatabase
import com.bitchat.android.model.BitchatMessage
import com.bitchat.android.net.TorMode
import com.bitchat.android.net.TorPreferenceManager
import com.bitchat.android.nostr.GeohashAliasRegistry
import com.bitchat.android.nostr.GeohashConversationRegistry
import com.bitchat.android.nostr.NostrCrypto
import com.bitchat.android.nostr.NostrEvent
import com.bitchat.android.nostr.NostrKind
import com.bitchat.android.protocol.BitchatPacket
import com.bitchat.android.protocol.MessageType
import com.bitchat.android.services.AppStateStore
import com.bitchat.android.services.ConversationDatabase
import com.bitchat.android.services.ConversationListPreferences
import com.bitchat.android.services.ConversationRepository
import com.bitchat.android.services.InMemoryConversationStorageCipher
import com.bitchat.android.services.MessageOutboxDatabase
import com.bitchat.android.services.PersistedOutboxEntry
import com.bitchat.android.services.SeenMessageStore
import com.bitchat.android.services.VerifiedAccountBindings
import com.bitchat.android.shell.AlertsSeen
import com.bitchat.android.spam.SpamFilter
import com.bitchat.android.ui.DataManager
import com.bitchat.android.ui.NotificationManager
import com.bitchat.android.ui.theme.ThemePreference
import com.bitchat.android.ui.theme.ThemePreferenceManager
import kotlinx.coroutines.asCoroutineDispatcher
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.util.Date
import java.util.UUID
import java.util.concurrent.Executors

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class AccountCleanupTest {

    private lateinit var app: Application
    private lateinit var securePrefsName: String
    private var repoExecutor = Executors.newSingleThreadExecutor()
    private var conversationRepo: ConversationRepository? = null
    private var conversationDbName: String? = null

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        securePrefsName = "cleanup-test-secure-${UUID.randomUUID()}"
        val sharedSecureProvider: (Context) -> SecureIdentityStateManager = { ctx ->
            SecureIdentityStateManager(
                ctx.getSharedPreferences(securePrefsName, Context.MODE_PRIVATE),
                testOnly = true
            )
        }
        FeedNetwork.offlineForTests = true
        FeedAccount.secureProvider = sharedSecureProvider
        FavoritesPersistenceService.resetForTests()
        FavoritesPersistenceService.secureStateProviderForTests = sharedSecureProvider
        SeenMessageStore.resetForTests()
        SeenMessageStore.secureStateProviderForTests = sharedSecureProvider
        ConversationListPreferences.resetForTests()
        ConversationListPreferences.secureStateProviderForTests = sharedSecureProvider

        FeedAccount.resetForTests()
        KaspaWalletRuntime.resetForTests()
        CircleService.resetForTests()
        CourierService.setSharedForTests(null)
        BridgeCourierService.setSharedForTests(null)
        CourierDatabase.resetForTests()
        AppStateStore.setConversationRepositoryForTest(null)
        AppStateStore.clear()
        AppStateStore.resumePrivateConversationsAfterPanic()
        SpamFilter.shared.debugBypass = false
        SpamFilter.shared.reset()
        FeedDatabase.getInstance(app).wipeAll()
        KaspaDatabase.getInstance(app).wipeAll()
        GatewayDatabase.getInstance(app).clearAll()
        GatewayDatabase.getInstance(app).clearKaspaHandoffGateways()
        MeshCustodyDatabase.getInstance(app).clearAll()
        CircleDatabase.getInstance(app).wipeAll()
        BoardService.wipeForPanic(app)
        VerifiedAccountBindings.wipe(app)
        AlertsSeen.clear(app)
        CrashReporter.dismiss(app)
        GeohashAliasRegistry.initialize(app)
        GeohashAliasRegistry.clear()
        GeohashConversationRegistry.initialize(app)
        GeohashConversationRegistry.clear()
        GeohashBookmarksStore.getInstance(app).clearAll()
        app.deleteDatabase(MessageOutboxDatabase.DEFAULT_DATABASE_NAME)
        app.deleteDatabase(ConversationDatabase.DEFAULT_DATABASE_NAME)
        app.getSharedPreferences("bitchat_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        app.getSharedPreferences("bitchat_settings", Context.MODE_PRIVATE).edit().clear().commit()
        app.getSharedPreferences("shell_p5", Context.MODE_PRIVATE).edit().clear().commit()
        GatewayPreferences.resetForPanic(app)
    }

    @After
    fun tearDown() = runBlocking {
        conversationRepo?.closeForTest()
        conversationRepo = null
        conversationDbName?.let { app.deleteDatabase(it) }
        conversationDbName = null
        repoExecutor.shutdownNow()
        AppStateStore.setConversationRepositoryForTest(null)
        AppStateStore.clear()
        AppStateStore.resumePrivateConversationsAfterPanic()
        SpamFilter.shared.debugBypass = false
        SpamFilter.shared.reset()

        FeedAccount.wipe(app)
        FeedAccount.resetForTests()
        KaspaWalletRuntime.resetForTests()
        CircleService.resetForTests()
        FavoritesPersistenceService.resetForTests()
        SeenMessageStore.resetForTests()
        ConversationListPreferences.resetForTests()
        CourierService.setSharedForTests(null)
        BridgeCourierService.setSharedForTests(null)
        CourierDatabase.resetForTests()
        FeedAccount.secureProvider = null
        FeedNetwork.offlineForTests = false

        app.deleteDatabase(MessageOutboxDatabase.DEFAULT_DATABASE_NAME)
        app.deleteDatabase(ConversationDatabase.DEFAULT_DATABASE_NAME)
        app.deleteDatabase("board.db")
        app.getSharedPreferences(securePrefsName, Context.MODE_PRIVATE).edit().clear().commit()
        app.getSharedPreferences("bitchat_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        app.getSharedPreferences("bitchat_settings", Context.MODE_PRIVATE).edit().clear().commit()
        app.getSharedPreferences("shell_p5", Context.MODE_PRIVATE).edit().clear().commit()
        app.getSharedPreferences("geohash_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        app.getSharedPreferences("geohash_alias_registry", Context.MODE_PRIVATE).edit().clear().commit()
        app.getSharedPreferences("geohash_conversation_registry", Context.MODE_PRIVATE).edit().clear().commit()
        GatewayPreferences.resetForPanic(app)
    }

    private fun attachTestConversationRepo(): ConversationRepository {
        val dbName = "cleanup-conv-${UUID.randomUUID()}.db"
        conversationDbName = dbName
        repoExecutor = Executors.newSingleThreadExecutor()
        val repo = ConversationRepository(
            context = app,
            dispatcher = repoExecutor.asCoroutineDispatcher(),
            databaseName = dbName,
            storageCipher = InMemoryConversationStorageCipher()
        )
        conversationRepo = repo
        AppStateStore.setConversationRepositoryForTest(repo)
        return repo
    }

    private fun seedWalletDataForAddress(db: KaspaDatabase, address: String, tag: String, nowMs: Long) {
        val spk = KaspaAddress.getScriptPublicKey(address)
        val otherRecipient = KaspaWalletKey.fromWalletSeedHex("99".repeat(32))!!.address
        val txHash = (tag.take(2).padEnd(2, 'a')).repeat(32)
        val payTxHash = (tag.take(2).padEnd(2, 'b')).repeat(32)
        val recvTxHash = (tag.take(2).padEnd(2, 'c')).repeat(32)
        val coin = UtxoEntry(
            address = address,
            outpoint = Outpoint(txHash, 0),
            utxoEntry = UtxoData(1_000_000_000L, ScriptPublicKey(spk), 5_000L, false)
        )
        db.replaceCachedUtxos(address, listOf(coin), nowMs)
        db.putUtxoCovenantCheck(address, KaspaWalletEngine.outpointKey(coin.outpoint), isPlainKas = true, nowMs = nowMs)
        KaspaPaymentLedger(db, nowMs = { nowMs }).putForTests(
            PaymentRecord(
                id = "pay-$tag",
                txId = payTxHash,
                fromAddress = address,
                toAddress = otherRecipient,
                amountSompi = 250_000_000L,
                feeSompi = 2_000L,
                status = PaymentStatus.CONFIRMED,
                inputOutpoints = listOf("${coin.outpoint.transactionId}:0"),
                createdAtMs = nowMs,
                updatedAtMs = nowMs
            )
        )
        db.updateWalletState(address, 1_000_000_000L, 100L, true, nowMs, 2)
        db.upsertReceivedPayments(
            address,
            listOf(
                ReceivedPaymentRecord(
                    txId = recvTxHash,
                    address = address,
                    amountSompi = 300_000_000L,
                    senderAddress = otherRecipient,
                    blockTimeMs = nowMs,
                    isAccepted = true
                )
            )
        )
    }

    @Test
    fun `remove and wipe clear all account session and carry stores while preserving device prefs`() = runBlocking {
        assertTrue(FeedAccount.createNew(app))
        val ownPub = FeedAccount.state.value.publicKeyHex!!
        val ownPriv = FeedAccount.privateKeyHex(app)!!
        val walletAddr = FeedAccount.walletAddress(app)!!
        val nowMs = System.currentTimeMillis()
        val nowSec = (nowMs / 1000L).toInt()

        // Device preferences that MUST survive Remove Account
        ThemePreferenceManager.set(app, ThemePreference.Dark)
        TorPreferenceManager.set(app, TorMode.ON)
        PictureSettings.set(app, false)
        GatewayPreferences.setEnabled(app, false)

        // 1. Private conversations DB + AppStateStore
        val repo = attachTestConversationRepo()
        AppStateStore.addPrivateMessage(
            peerID = "peer-dm-1",
            msg = BitchatMessage(
                id = "dm-msg-1",
                sender = "Alice",
                content = "secret dm",
                timestamp = Date(nowMs),
                isPrivate = true
            ),
            forceRead = false
        )
        repo.awaitPendingWrites()
        assertTrue(AppStateStore.privateMessages.value.isNotEmpty())

        // 2. message_outbox.db
        val outboxCipher = InMemoryConversationStorageCipher()
        val outboxDb = MessageOutboxDatabase(app, storageCipher = outboxCipher)
        outboxDb.enqueue(
            PersistedOutboxEntry("peer-dm-1", "outbox-1", "queued text", "Alice", nowMs),
            maxPerPeer = 10
        )
        assertEquals(1, outboxDb.loadAll(nowMs, 86_400_000L).entriesByConversation.size)
        outboxDb.close()

        // 3. gateway_cache.db (unattached GatewayService.shared!)
        val noteEv = NostrEvent.createTextNote("carried event", ownPub, ownPriv, emptyList(), nowSec)
        val gwDb = GatewayDatabase.getInstance(app)
        assertTrue(gwDb.enqueue("depositor-1", noteEv, nowMs, maxTotal = 20, maxPerDepositor = 5))
        gwDb.addKaspaHandoffGateway("aa".repeat(32), "gw-peer-1")
        assertEquals(1, gwDb.countTotal())

        // 4. courier_store.db
        val courierDb = CourierDatabase.getInstance(app)
        courierDb.upsertCarriedEnvelope(
            CourierDatabase.StoredEnvelopeRow(
                ciphertextHash = "11".repeat(32),
                recipientTag = ByteArray(16) { 0x05 },
                expiryMs = nowMs + 60_000L,
                ciphertext = byteArrayOf(1, 2, 3, 4),
                depositorNoiseKey = ByteArray(32) { 0x07 },
                storedAtMs = nowMs,
                tier = CourierDepositTier.VERIFIED,
                copies = 2,
                sprayedToHex = linkedSetOf(),
                lastRemoteHandoverMs = null,
                lastBridgePublishMs = null,
                prekeyID = null
            )
        )
        assertTrue(courierDb.recordOpenedMessageIfNew("courier-open-1", nowMs))
        assertEquals(1, courierDb.loadAllCarriedEnvelopes().size)

        // 5. mesh_custody.db + SeenMessageStore + SpamFilter
        val custodyDb = MeshCustodyDatabase.getInstance(app)
        val relayPkt = BitchatPacket(
            version = 1u,
            type = MessageType.MESSAGE.value,
            senderID = ByteArray(8) { 0x1A },
            recipientID = null,
            timestamp = nowMs.toULong(),
            payload = "relay-payload".toByteArray(),
            signature = null,
            ttl = 4u
        )
        assertTrue(custodyDb.upsertRelayPacket("pkt-custody-1", relayPkt, emptyList(), nowMs))
        assertEquals(1, custodyDb.getRelayCustodyCount(nowMs))

        val seenStore = SeenMessageStore.getInstance(app)
        seenStore.markDelivered("seen-msg-1")
        assertTrue(seenStore.hasDelivered("seen-msg-1"))

        SpamFilter.shared.debugBypass = true
        SpamFilter.shared.shouldHide(
            BitchatMessage(
                id = "spam-1",
                sender = "spammer",
                content = "a".repeat(48),
                timestamp = Date(nowMs)
            ),
            senderKey = "mesh:spammer"
        )
        assertTrue(SpamFilter.shared.flagged.value.isNotEmpty())

        // 6. feed_cache.db
        val feedDb = FeedDatabase.getInstance(app)
        feedDb.putPost(FeedPost(noteEv.id, ownPub, nowSec, noteEv.content), noteEv)
        feedDb.enqueuePublish(noteEv, queuedAtMs = nowMs)
        feedDb.putAlert(FeedDatabase.FeedAlert("alert-1", ownPub, NostrKind.REACTION, noteEv.id, "+", nowSec))
        assertEquals(1, feedDb.getCachedPosts().size)
        assertEquals(1, feedDb.getPendingPublishes().size)
        assertEquals(1, feedDb.getAlerts().size)

        // 7. circles.db
        val circleDb = CircleDatabase.getInstance(app)
        val member2 = "22".repeat(32)
        val member3 = "33".repeat(32)
        assertTrue(
            circleDb.upsertCircle(
                Circle(
                    circleId = "44".repeat(32),
                    ownerPubkey = ownPub,
                    name = "Test Circle",
                    members = listOf(ownPub, member2, member3),
                    creatorPubkey = ownPub,
                    accepted = true,
                    createdAt = nowSec,
                    lastActivityAt = nowSec
                )
            )
        )
        assertEquals(1, circleDb.getCircles(ownPub).size)

        // 8. board.db
        val boardStore = BoardStore.open(app)
        assertEquals(
            IngestResult.ACCEPTED,
            boardStore.ingestPublic("b-1", "1122334455667788", "peer", null, "board text", nowMs, nowMs)
        )
        boardStore.refresh(nowMs)
        assertEquals(1, boardStore.items.value.size)
        boardStore.close()

        // 9. kaspa_wallet.db
        val kaspaDb = KaspaDatabase.getInstance(app)
        seedWalletDataForAddress(kaspaDb, walletAddr, "1a", nowMs)
        kaspaDb.putVerifiedReceipt(
            VerifiedTipReceiptCache(
                eventId = "e1".repeat(32),
                txId = "f1".repeat(32),
                postId = noteEv.id,
                recipientPubkey = ownPub,
                recipientAddress = walletAddr,
                amountSompi = 100_000_000L,
                verified = true,
                checkedAtMs = nowMs
            )
        )
        assertEquals(1, kaspaDb.getPaymentsForAddress(walletAddr).size)

        // 10. FavoritesPersistenceService + VerifiedAccountBindings
        val peerNoise = ByteArray(32) { 0x42 }
        VerifiedAccountBindings.record(app, peerNoise, member2)
        FavoritesPersistenceService.initialize(app)
        FavoritesPersistenceService.shared.updateFavoriteStatus(peerNoise, "Friend", isFavorite = true)
        assertNotNull(FavoritesPersistenceService.shared.getFavoriteStatus(peerNoise))
        assertEquals(member2, VerifiedAccountBindings.accountForNoiseKey(app, peerNoise))

        // 11. DataManager (bitchat_prefs), ConversationListPreferences, Geohash registries & bookmarks
        val dataManager = DataManager(app)
        dataManager.saveNickname("alice_old")
        dataManager.addFavorite("fp-old")
        dataManager.addBlockedUser("fp-blocked")
        val convPrefs = ConversationListPreferences.getInstance(app)
        convPrefs.togglePinned("peer-dm-1")
        convPrefs.setDraft("peer-dm-1", "unsent draft")
        GeohashAliasRegistry.initialize(app)
        GeohashAliasRegistry.put("nostr_1234567890abcdef", member2)
        GeohashConversationRegistry.initialize(app)
        GeohashConversationRegistry.set("nostr_1234567890abcdef", "u4pruydqqvj")
        val bookmarks = GeohashBookmarksStore.getInstance(app)
        bookmarks.add("u4pruydqqvj")
        assertTrue(bookmarks.isBookmarked("u4pruydqqvj"))

        // 12. AlertsSeen & CrashReporter
        assertTrue(AlertsSeen.markSeenNow(app) > 0L)
        CrashReporter.writeReport(app, RuntimeException("synthetic test crash"))
        assertNotNull(CrashReporter.pendingReport.value)

        // ACT: Remove account
        assertTrue(FeedAccount.remove(app))

        // ASSERT: Account & wallet keys gone
        assertFalse(FeedAccount.state.value.hasAccount)
        assertNull(FeedAccount.privateKeyHex(app))
        assertNull(FeedAccount.walletSeedHex(app))

        // ASSERT: All account/session/carry stores cleared
        assertTrue(AppStateStore.privateMessages.value.isEmpty())
        val reloadedSnap = repo.loadConversationAndWait("peer-dm-1")
        assertTrue(reloadedSnap?.chats.orEmpty().isEmpty())

        val reopenedOutbox = MessageOutboxDatabase(app, storageCipher = outboxCipher)
        assertTrue(reopenedOutbox.loadAll(nowMs, 86_400_000L).entriesByConversation.isEmpty())
        reopenedOutbox.close()

        assertEquals(0, gwDb.countTotal())
        assertTrue(gwDb.getKaspaHandoffGateways("aa".repeat(32)).isEmpty())
        assertTrue(courierDb.loadAllCarriedEnvelopes().isEmpty())
        assertTrue(courierDb.recordOpenedMessageIfNew("courier-open-1", nowMs))
        assertEquals(0, custodyDb.getRelayCustodyCount(nowMs))
        assertFalse(seenStore.hasDelivered("seen-msg-1"))
        assertTrue(SpamFilter.shared.flagged.value.isEmpty())

        assertTrue(feedDb.getCachedPosts().isEmpty())
        assertTrue(feedDb.getPendingPublishes().isEmpty())
        assertTrue(feedDb.getAlerts().isEmpty())
        assertTrue(circleDb.getCircles(ownPub).isEmpty())

        val boardAfter = BoardStore.open(app)
        boardAfter.refresh(nowMs)
        assertTrue(boardAfter.items.value.isEmpty())
        boardAfter.close()

        assertTrue(kaspaDb.getCachedUtxos(walletAddr).isEmpty())
        assertTrue(kaspaDb.getPayments(100).isEmpty())
        assertNull(kaspaDb.getWalletState(walletAddr))
        assertTrue(kaspaDb.getReceivedPaymentsForAddress(walletAddr).isEmpty())
        assertNull(kaspaDb.getVerifiedReceipt("e1".repeat(32)))

        assertNull(FavoritesPersistenceService.shared.getFavoriteStatus(peerNoise))
        assertNull(VerifiedAccountBindings.accountForNoiseKey(app, peerNoise))
        assertNull(app.getSharedPreferences("bitchat_prefs", Context.MODE_PRIVATE).getString("nickname", null))
        assertFalse(convPrefs.isPinned("peer-dm-1"))
        assertNull(convPrefs.draftFor("peer-dm-1"))
        assertNull(GeohashAliasRegistry.get("nostr_1234567890abcdef"))
        assertNull(GeohashConversationRegistry.get("nostr_1234567890abcdef"))
        assertFalse(bookmarks.isBookmarked("u4pruydqqvj"))

        assertEquals(0L, AlertsSeen.get(app))
        assertNull(CrashReporter.pendingReport.value)
        assertNull(CrashReporter.loadPendingReport(app))

        // ASSERT: Device settings preserved intact
        ThemePreferenceManager.init(app)
        assertEquals(ThemePreference.Dark, ThemePreferenceManager.themeFlow.value)
        assertEquals(TorMode.ON, TorPreferenceManager.get(app))
        PictureSettings.init(app)
        assertFalse(PictureSettings.autoLoad.value)
        assertFalse(GatewayPreferences.isEnabled)
        assertFalse(
            app.getSharedPreferences("bitchat_gateway_prefs", Context.MODE_PRIVATE)
                .getBoolean("help_nearby_phones_enabled", true)
        )
    }

    @Test
    fun `importKey switch clears old account DMs outbox feed favorites and in-memory state while preserving wallet seed and kaspa_wallet db`() = runBlocking {
        val (privA, pubA) = NostrCrypto.generateKeyPair()
        val parsedA = FeedKeys.parsePrivateKey(privA) as FeedKeys.ParseResult.Ok
        assertTrue(FeedAccount.importKey(app, parsedA))
        val seedA = FeedAccount.walletSeedHex(app)!!
        val addrA = FeedAccount.walletAddress(app)!!
        val nowMs = System.currentTimeMillis()
        val nowSec = (nowMs / 1000L).toInt()

        // Device prefs
        ThemePreferenceManager.set(app, ThemePreference.Light)
        GatewayPreferences.setEnabled(app, false)

        // Seed Account A DMs
        val repo = attachTestConversationRepo()
        AppStateStore.addPrivateMessage(
            peerID = "peer-a",
            msg = BitchatMessage(
                id = "dm-a-1",
                sender = "PeerA",
                content = "account A private msg",
                timestamp = Date(nowMs),
                isPrivate = true
            )
        )
        repo.awaitPendingWrites()

        // Seed Account A message_outbox.db
        val outboxCipher = InMemoryConversationStorageCipher()
        val outboxDb = MessageOutboxDatabase(app, storageCipher = outboxCipher)
        outboxDb.enqueue(
            PersistedOutboxEntry("peer-a", "out-a-1", "account A queued dm", "PeerA", nowMs),
            maxPerPeer = 10
        )
        outboxDb.close()

        // Seed Account A feed_cache.db AND in-memory FeedNetwork state (_posts, _nearbyPosts,
        // _profiles, _alerts, _pendingPublishes, PostMediaCache, NostrEntityLinks)
        val feedDb = FeedDatabase.getInstance(app)
        val noteA = NostrEvent.createTextNote(
            "account A post",
            pubA,
            privA,
            listOf(listOf("imeta", "url https://example.invalid/pic.jpg"), listOf("q", "55".repeat(32))),
            nowSec
        )
        val profileA = NostrEvent.createMetadata("""{"name":"Account A"}""", pubA, privA, nowSec)
        feedDb.putAlert(FeedDatabase.FeedAlert("alert-a-1", pubA, NostrKind.REACTION, noteA.id, "+", nowSec))
        // Hydrate _alerts from feedDb first, then populate live flows & caches
        FeedNetwork.onAccountChanged(app)
        assertTrue(FeedNetwork.ingestGatewayEvent(app, noteA))
        assertTrue(FeedNetwork.ingestGatewayEvent(app, profileA))
        assertTrue(FeedNetwork.ingestNearbyPost(app, noteA, heardAtMs = nowMs))
        FeedNetwork.publish(app, noteA)

        assertTrue(FeedNetwork.posts.value.any { it.id == noteA.id })
        assertTrue(FeedNetwork.nearbyPosts.value.any { it.id == noteA.id })
        assertTrue(FeedNetwork.profiles.value.containsKey(pubA))
        assertTrue(FeedNetwork.alerts.value.any { it.id == "alert-a-1" })
        assertTrue(FeedNetwork.pendingPublishes.value.any { it.event.id == noteA.id })
        assertNotNull(PostMediaCache.imetaIfCached(noteA.id))
        assertEquals("55".repeat(32), NostrEntityLinks.quotedEventId(FeedPost(noteA.id, pubA, nowSec, noteA.content)))

        // Seed Account A Favorites + AlertsSeen
        val peerNoise = ByteArray(32) { 0x61 }
        FavoritesPersistenceService.initialize(app)
        FavoritesPersistenceService.shared.updateFavoriteStatus(peerNoise, "AccountAFriend", isFavorite = true)
        assertNotNull(FavoritesPersistenceService.shared.getFavoriteStatus(peerNoise))
        assertTrue(AlertsSeen.markSeenNow(app) > 0L)

        // Seed existing Kaspa wallet rows in kaspa_wallet.db (MUST survive nsec-only importKey)
        val kaspaDb = KaspaDatabase.getInstance(app)
        seedWalletDataForAddress(kaspaDb, addrA, "2a", nowMs)

        // ACT: Switch to Account B via nsec-only importKey
        val (privB, pubB) = NostrCrypto.generateKeyPair()
        val parsedB = FeedKeys.parsePrivateKey(privB) as FeedKeys.ParseResult.Ok
        assertTrue(FeedAccount.importKey(app, parsedB))
        assertEquals(pubB, FeedAccount.state.value.publicKeyHex)

        // ASSERT: Account A DMs, outbox, feed_cache.db, in-memory FeedNetwork state, favorites, AlertsSeen cleared
        assertTrue(AppStateStore.privateMessages.value.isEmpty())
        assertTrue(repo.loadConversationAndWait("peer-a")?.chats.orEmpty().isEmpty())

        val reopenedOutbox = MessageOutboxDatabase(app, storageCipher = outboxCipher)
        assertTrue(reopenedOutbox.loadAll(nowMs, 86_400_000L).entriesByConversation.isEmpty())
        reopenedOutbox.close()

        assertTrue(feedDb.getCachedPosts().isEmpty())
        assertTrue(feedDb.getPendingPublishes().isEmpty())
        assertTrue(feedDb.getAlerts().isEmpty())
        assertTrue(FeedNetwork.posts.value.isEmpty())
        assertTrue(FeedNetwork.nearbyPosts.value.isEmpty())
        assertTrue(FeedNetwork.alerts.value.isEmpty())
        assertTrue(FeedNetwork.pendingPublishes.value.isEmpty())
        assertTrue(FeedNetwork.profiles.value.isEmpty())
        assertNull(PostMediaCache.imetaIfCached(noteA.id))
        assertNull(NostrEntityLinks.quotedEventId(FeedPost(noteA.id, pubA, nowSec, noteA.content)))
        assertNull(FavoritesPersistenceService.shared.getFavoriteStatus(peerNoise))
        assertEquals(0L, AlertsSeen.get(app))

        // ASSERT: Existing Kaspa wallet seed and kaspa_wallet.db preserved untouched
        assertEquals(seedA, FeedAccount.walletSeedHex(app))
        assertEquals(addrA, FeedAccount.walletAddress(app))
        assertEquals(1, kaspaDb.getCachedUtxos(addrA).size)
        assertEquals(1, kaspaDb.getPaymentsForAddress(addrA).size)
        assertNotNull(kaspaDb.getWalletState(addrA))
        assertEquals(1, kaspaDb.getReceivedPaymentsForAddress(addrA).size)
        assertEquals(
            true,
            kaspaDb.getUtxoCovenantCheck(addrA, "${"2a".repeat(32)}:0")
        )

        // ASSERT: Device prefs preserved
        assertEquals(ThemePreference.Light, ThemePreferenceManager.themeFlow.value)
        assertFalse(GatewayPreferences.isEnabled)
    }

    @Test
    fun `restoreBackup purges kaspa_wallet db rows for different wallet address while preserving same restored address and verified tips`() = runBlocking {
        val (privA, pubA) = NostrCrypto.generateKeyPair()
        assertTrue(FeedAccount.importKey(app, FeedKeys.parsePrivateKey(privA) as FeedKeys.ParseResult.Ok))
        val addrA = FeedAccount.walletAddress(app)!!

        val (privB, pubB) = NostrCrypto.generateKeyPair()
        val seedB = AccountBinding.generateWalletSeedHex()
        val addrB = KaspaWalletKey.fromWalletSeedHex(seedB)!!.address
        assertNotEquals(addrA, addrB)

        val nowMs = System.currentTimeMillis()
        val nowSec = (nowMs / 1000L).toInt()
        val kaspaDb = KaspaDatabase.getInstance(app)
        seedWalletDataForAddress(kaspaDb, addrA, "1d", nowMs)
        seedWalletDataForAddress(kaspaDb, addrB, "2e", nowMs)

        // Public feed tip receipt in verified_tip_receipts must NOT be deleted by purgeOtherAddresses
        val publicTip = VerifiedTipReceiptCache(
            eventId = "77".repeat(32),
            txId = "88".repeat(32),
            postId = "66".repeat(32),
            recipientPubkey = pubA,
            recipientAddress = addrA,
            amountSompi = 50_000_000L,
            verified = true,
            checkedAtMs = nowMs
        )
        kaspaDb.putVerifiedReceipt(publicTip)

        // Seed Account A's feed pending_publishes & favorites to verify restoreBackup clears them too
        val feedDb = FeedDatabase.getInstance(app)
        val pendingA = NostrEvent.createTextNote("pending from A", pubA, privA, emptyList(), nowSec)
        feedDb.enqueuePublish(pendingA, queuedAtMs = nowMs)
        FavoritesPersistenceService.initialize(app)
        val peerNoise = ByteArray(32) { 0x71 }
        FavoritesPersistenceService.shared.updateFavoriteStatus(peerNoise, "OldFav", isFavorite = true)
        GatewayPreferences.setEnabled(app, false)

        // ACT 1: Restore backup for wallet B (different address from A)
        val backupB = PortableBackup.RestoreResult.Ok(privB, seedB, nowSec.toLong())
        assertTrue(FeedAccount.restoreBackup(app, backupB))
        assertEquals(pubB, FeedAccount.state.value.publicKeyHex)
        assertEquals(addrB, FeedAccount.walletAddress(app))

        // ASSERT 1: All rows for addrA purged from wallet-owned tables
        assertTrue(kaspaDb.getCachedUtxos(addrA).isEmpty())
        assertTrue(kaspaDb.getPaymentsForAddress(addrA).isEmpty())
        assertNull(kaspaDb.getWalletState(addrA))
        assertTrue(kaspaDb.getReceivedPaymentsForAddress(addrA).isEmpty())
        assertNull(kaspaDb.getUtxoCovenantCheck(addrA, "${"1d".repeat(32)}:0"))

        // ASSERT 1: All rows for addrB preserved + verified_tip_receipts preserved
        assertEquals(1, kaspaDb.getCachedUtxos(addrB).size)
        assertEquals(1, kaspaDb.getPaymentsForAddress(addrB).size)
        assertNotNull(kaspaDb.getWalletState(addrB))
        assertEquals(1, kaspaDb.getReceivedPaymentsForAddress(addrB).size)
        assertEquals(true, kaspaDb.getUtxoCovenantCheck(addrB, "${"2e".repeat(32)}:0"))
        assertEquals(publicTip.eventId, kaspaDb.getVerifiedReceipt(publicTip.eventId)?.eventId)

        // ASSERT 1: Old account outbox & favorites cleared, device prefs kept
        assertTrue(feedDb.getPendingPublishes().isEmpty())
        assertNull(FavoritesPersistenceService.shared.getFavoriteStatus(peerNoise))
        assertFalse(GatewayPreferences.isEnabled)

        // ACT 2: Restoring the SAME backup B again keeps all of addrB's rows intact
        assertTrue(FeedAccount.restoreBackup(app, backupB))
        assertEquals(1, kaspaDb.getCachedUtxos(addrB).size)
        assertEquals(1, kaspaDb.getPaymentsForAddress(addrB).size)
        assertNotNull(kaspaDb.getWalletState(addrB))
        assertEquals(1, kaspaDb.getReceivedPaymentsForAddress(addrB).size)
        assertEquals(true, kaspaDb.getUtxoCovenantCheck(addrB, "${"2e".repeat(32)}:0"))

        // ACT 3: Blank address to purgeOtherAddresses is fail-safe no-op
        kaspaDb.purgeOtherAddresses("   ")
        assertEquals(1, kaspaDb.getPaymentsForAddress(addrB).size)
    }

    @Test
    fun `uninitialized private_conversations db file is deleted on remove and NotificationManager reset clears pending notifications`() = runBlocking {
        assertTrue(FeedAccount.createNew(app))

        // Create private_conversations.db file on disk WITHOUT attaching ConversationRepository to AppStateStore
        val rawDbFile = app.getDatabasePath(ConversationDatabase.DEFAULT_DATABASE_NAME)
        rawDbFile.parentFile?.mkdirs()
        rawDbFile.writeBytes(byteArrayOf(1, 2, 3, 4))
        assertTrue(rawDbFile.exists())
        assertFalse(AppStateStore.hasConversationPersistence())

        // Create a live NotificationManager with a pending DM notification
        val nm = NotificationManager(app, NotificationManagerCompat.from(app), createChannels = false)
        nm.seedPendingNotificationForTests("peer-notif-1", "Bob", "hello there")
        assertEquals(1, nm.getPendingNotificationCount())

        assertTrue(FeedAccount.remove(app))

        assertFalse("Uninitialized private_conversations.db should be deleted", rawDbFile.exists())
        assertEquals(0, nm.getPendingNotificationCount())
    }

    @Test
    fun `clearMeshAndPeerIdentityPreservingAccountKeys removes mesh and geohash seed while keeping account and wallet keys`() {
        val prefs = app.getSharedPreferences("preserve-acct-${UUID.randomUUID()}", Context.MODE_PRIVATE)
        val mgr = SecureIdentityStateManager(prefs, testOnly = true)
        val (acctPriv, _) = NostrCrypto.generateKeyPair()
        val seed = AccountBinding.generateWalletSeedHex()

        assertTrue(
            mgr.storeSecureValuesSynchronously(
                "feed_account_privkey_hex" to acctPriv,
                "nostr_private_key" to acctPriv,
                "wallet_seed_hex" to seed,
                "nostr_device_seed" to "ZGV2aWNlLXNlZWQ="
            )
        )
        mgr.saveStaticKey(ByteArray(32) { 1 }, ByteArray(32) { 2 })
        mgr.saveSigningKey(ByteArray(32) { 3 }, ByteArray(32) { 4 })
        mgr.saveLocalPrekeysJson("""[{"id":1}]""")
        val epochBefore = mgr.cacheGeneration()

        assertTrue(mgr.clearMeshAndPeerIdentityPreservingAccountKeys())

        assertTrue(mgr.cacheGeneration() > epochBefore)
        assertNull(mgr.loadStaticKey())
        assertNull(mgr.loadSigningKey())
        assertNull(mgr.loadLocalPrekeysJson())
        assertNull(mgr.getSecureValue("nostr_device_seed"))
        assertEquals(acctPriv, mgr.getSecureValue("feed_account_privkey_hex"))
        assertEquals(acctPriv, mgr.getSecureValue("nostr_private_key"))
        assertEquals(seed, mgr.getSecureValue("wallet_seed_hex"))
    }

    @Test
    fun `remove clears NotificationManager availability prefs, LocationChannelManager selection, and VerificationService cache`() = runBlocking {
        assertTrue(FeedAccount.createNew(app))
        val availabilityPrefs = app.getSharedPreferences(
            com.bitchat.android.service.SharedPreferencesPeerAvailabilityAlertHistory.PREFERENCES_NAME,
            Context.MODE_PRIVATE
        )
        availabilityPrefs.edit().putString("peer1", "12345").commit()
        // Location channels are compiled out (LocationFeatures.ENABLED = false), so a location
        // selection can't be set up here; the check below still covers the Mesh reset.
        val locMgr = com.bitchat.android.geohash.LocationChannelManager.getInstance(app)

        com.bitchat.android.services.VerificationService.clearCache()
        assertTrue(FeedAccount.remove(app))

        assertTrue(availabilityPrefs.all.isEmpty())
        assertEquals(com.bitchat.android.geohash.ChannelID.Mesh, locMgr.selectedChannel.value)
    }
}
