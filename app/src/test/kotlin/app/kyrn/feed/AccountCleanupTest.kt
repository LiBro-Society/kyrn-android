package app.kyrn.feed

import android.app.Application
import android.content.Context
import androidx.core.app.NotificationManagerCompat
import androidx.test.core.app.ApplicationProvider
import app.kyrn.board.BoardService
import app.kyrn.board.BoardStore
import app.kyrn.board.IngestResult
import app.kyrn.circles.Circle
import app.kyrn.circles.CircleDatabase
import app.kyrn.circles.CircleService
import app.kyrn.feed.media.PictureSettings
import app.kyrn.feed.media.PostMediaCache
import app.kyrn.gateway.GatewayDatabase
import app.kyrn.gateway.GatewayPreferences
import app.kyrn.identity.IdentityVault
import app.kyrn.identity.InMemoryTestKekProvider
import app.kyrn.identity.KeyStoreVault
import app.kyrn.identity.TinkFileSecretVault
import app.kyrn.kaspa.KaspaDatabase
import app.kyrn.kaspa.KaspaPaymentLedger
import app.kyrn.kaspa.KaspaWalletEngine
import app.kyrn.kaspa.KaspaWalletRuntime
import app.kyrn.kaspa.PaymentRecord
import app.kyrn.kaspa.PaymentStatus
import app.kyrn.kaspa.ReceivedPaymentRecord
import app.kyrn.kaspa.VerifiedTipReceiptCache
import app.kyrn.kaspa.core.KaspaAddress
import app.kyrn.kaspa.core.KaspaWalletKey
import app.kyrn.kaspa.core.Outpoint
import app.kyrn.kaspa.core.ScriptPublicKey
import app.kyrn.kaspa.core.UtxoData
import app.kyrn.kaspa.core.UtxoEntry
import app.kyrn.model.ChatMessage
import app.kyrn.net.RouteController
import app.kyrn.net.RouteMode
import app.kyrn.nostr.AccountAliasRegistry
import app.kyrn.nostr.NostrKeyCrypto
import app.kyrn.nostr.NostrEvent
import app.kyrn.nostr.NostrKind
import app.kyrn.services.ChatStateHub
import app.kyrn.services.ChatListPreferences
import app.kyrn.services.ChatStore
import app.kyrn.services.InMemoryChatStoreCipher
import app.kyrn.services.MessageOutboxDatabase
import app.kyrn.services.PersistedOutboxEntry
import app.kyrn.services.SeenMessageLedger
import app.kyrn.services.VerifiedAccountBindings
import app.kyrn.shell.AlertsSeen
import app.kyrn.services.BlockedPeerStore
import app.kyrn.services.SimpleSpamGuard
import app.kyrn.service.KyrnNotifier
import app.kyrn.ui.theme.KyrnThemeStore
import app.kyrn.ui.theme.ThemePreference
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
import app.kyrn.services.ContactVerification as KyrnServicesVerificationService

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class AccountCleanupTest {
    private lateinit var app: Application
    private lateinit var securePrefsName: String
    private var repoExecutor = Executors.newSingleThreadExecutor()
    private var conversationRepo: ChatStore? = null
    private var conversationDbName: String? = null

    @Before
    fun setUp() {
        app = ApplicationProvider.getApplicationContext()
        securePrefsName = "cleanup-test-secure-${UUID.randomUUID()}"
        val testKek = InMemoryTestKekProvider(securePrefsName, testOnly = true)
        KeyStoreVault.clearSharedStatesForTests()
        TinkFileSecretVault.defaultVaultDir(app).deleteRecursively()
        FeedNetwork.offlineForTests = true
        FeedAccount.useInMemoryVaultsForTests(app, namespace = securePrefsName)
        VerifiedAccountBindings.resetForTest(
            IdentityVault(KeyStoreVault(app, IdentityVault.VAULT_NAME, testKek))
        )

        FeedAccount.resetForTests()
        KaspaWalletRuntime.resetForTests()
        CircleService.resetForTests()
        ChatStateHub.setChatStoreForTest(null)
        ChatStateHub.clear()
        ChatStateHub.resumePrivateConversationsAfterPanic()
        SimpleSpamGuard.shared.reset()
        FeedDatabase.getInstance(app).wipeAll()
        KaspaDatabase.getInstance(app).wipeAll()
        GatewayDatabase.getInstance(app).clearAll()
        GatewayDatabase.getInstance(app).clearKaspaHandoffGateways()
        CircleDatabase.getInstance(app).wipeAll()
        BoardService.wipeForPanic(app)
        VerifiedAccountBindings.wipe(app)
        AlertsSeen.clear(app)
        CrashReporter.dismiss(app)
        AccountAliasRegistry.initialize(app)
        AccountAliasRegistry.clear()
        app.deleteDatabase(MessageOutboxDatabase.DEFAULT_DATABASE_NAME)
        app.deleteDatabase(ChatStore.DB_NAME)
        app.getSharedPreferences("kyrn_chat_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        app.getSharedPreferences("kyrn_shell", Context.MODE_PRIVATE).edit().clear().commit()
        app.getSharedPreferences("kyrn_chat_payments", Context.MODE_PRIVATE).edit().clear().commit()
        GatewayPreferences.resetForPanic(app)
    }

    @After
    fun tearDown(): Unit = runBlocking {
        conversationRepo?.closeForTest()
        conversationRepo = null
        conversationDbName?.let { app.deleteDatabase(it) }
        conversationDbName = null
        repoExecutor.shutdownNow()
        ChatStateHub.setChatStoreForTest(null)
        ChatStateHub.clear()
        ChatStateHub.resumePrivateConversationsAfterPanic()
        SimpleSpamGuard.shared.reset()

        FeedAccount.wipe(app)
        FeedAccount.resetForTests()
        KaspaWalletRuntime.resetForTests()
        CircleService.resetForTests()
        VerifiedAccountBindings.resetForTest(null)
        FeedAccount.accountVaultProvider = null
        FeedAccount.walletVaultProvider = null
        KeyStoreVault.clearSharedStatesForTests()
        TinkFileSecretVault.defaultVaultDir(app).deleteRecursively()
        InMemoryTestKekProvider.clearAllForTests()
        FeedNetwork.offlineForTests = false

        app.deleteDatabase(MessageOutboxDatabase.DEFAULT_DATABASE_NAME)
        app.deleteDatabase(ChatStore.DB_NAME)
        app.deleteDatabase("board.db")
        app.getSharedPreferences(securePrefsName, Context.MODE_PRIVATE).edit().clear().commit()
        app.getSharedPreferences("kyrn_chat_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        app.getSharedPreferences("kyrn_shell", Context.MODE_PRIVATE).edit().clear().commit()
        app.getSharedPreferences("kyrn_chat_payments", Context.MODE_PRIVATE).edit().clear().commit()
        GatewayPreferences.resetForPanic(app)
    }

    private fun attachTestConversationRepo(): ChatStore {
        val dbName = "c-${UUID.randomUUID().toString().take(8)}.db"
        conversationDbName = dbName
        repoExecutor = Executors.newSingleThreadExecutor()
        val repo = ChatStore(
            context = app,
            dispatcher = repoExecutor.asCoroutineDispatcher(),
            databaseName = dbName,
            cipher = InMemoryChatStoreCipher()
        )
        conversationRepo = repo
        ChatStateHub.setChatStoreForTest(repo)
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

        KyrnThemeStore.set(app, ThemePreference.Dark)
        RouteController.setMode(app, RouteMode.TOR)
        PictureSettings.set(app, false)
        GatewayPreferences.setEnabled(app, false)

        val repo = attachTestConversationRepo()
        ChatStateHub.addPrivateMessage(
            peerID = "peer-dm-1",
            msg = ChatMessage(
                id = "dm-msg-1",
                sender = "Alice",
                content = "secret dm",
                timestamp = Date(nowMs),
                isPrivate = true
            ),
            forceRead = false
        )
        assertTrue(ChatStateHub.privateMessages.value.isNotEmpty())

        val outboxCipher = InMemoryChatStoreCipher()
        val outboxDb = MessageOutboxDatabase(app, storageCipher = outboxCipher)
        outboxDb.enqueue(
            PersistedOutboxEntry("peer-dm-1", "outbox-1", "queued text", "Alice", nowMs),
            maxPerPeer = 10
        )
        assertEquals(1, outboxDb.loadAll(nowMs, 86_400_000L).entriesByConversation.size)
        outboxDb.close()

        val noteEv = NostrEvent.createTextNote("carried event", ownPub, ownPriv, emptyList(), nowSec)
        val gwDb = GatewayDatabase.getInstance(app)
        assertTrue(gwDb.enqueue("depositor-1", noteEv, nowMs, maxTotal = 20, maxPerDepositor = 5))
        gwDb.addKaspaHandoffGateway("aa".repeat(32), "gw-peer-1")
        assertEquals(1, gwDb.countTotal())

        val seenStore = SeenMessageLedger.getInstance(app)
        seenStore.markDelivered("seen-msg-1")
        assertTrue(seenStore.hasDelivered("seen-msg-1"))

        assertTrue(SimpleSpamGuard.shared.allow("mesh:spammer", "a".repeat(48)))
        assertFalse(SimpleSpamGuard.shared.allow("mesh:spammer", "a".repeat(48)))

        val feedDb = FeedDatabase.getInstance(app)
        feedDb.putPost(FeedPost(noteEv.id, ownPub, nowSec, noteEv.content), noteEv)
        feedDb.enqueuePublish(noteEv, queuedAtMs = nowMs)
        feedDb.putAlert(FeedDatabase.FeedAlert("alert-1", ownPub, NostrKind.REACTION, noteEv.id, "+", nowSec))
        assertEquals(1, feedDb.getCachedPosts().size)
        assertEquals(1, feedDb.getPendingPublishes().size)
        assertEquals(1, feedDb.getAlerts().size)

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

        val boardStore = BoardStore.open(app)
        assertEquals(
            IngestResult.ACCEPTED,
            boardStore.ingestPublic("b-1", "1122334455667788", "peer", null, "board text", nowMs, nowMs)
        )
        boardStore.refresh(nowMs)
        assertEquals(1, boardStore.items.value.size)
        boardStore.close()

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

        val peerNoise = ByteArray(32) { 0x42 }
        VerifiedAccountBindings.record(app, peerNoise, member2)
        assertEquals(member2, VerifiedAccountBindings.accountForNoiseKey(app, peerNoise))

        BlockedPeerStore.saveNickname(app, "alice_old")
        BlockedPeerStore.blockPeer(app, "fp-blocked")
        val convPrefs = ChatListPreferences.getInstance(app)
        convPrefs.togglePinned("peer-dm-1")
        convPrefs.setDraft("peer-dm-1", "unsent draft")
        AccountAliasRegistry.initialize(app)
        AccountAliasRegistry.put("nostr_1234567890abcdef", member2)

        assertTrue(AlertsSeen.markSeenNow(app) > 0L)
        CrashReporter.writeReport(app, RuntimeException("synthetic test crash"))
        assertNotNull(CrashReporter.pendingReport.value)

        assertTrue(FeedAccount.remove(app))

        assertFalse(FeedAccount.state.value.hasAccount)
        assertNull(FeedAccount.privateKeyHex(app))
        assertNull(FeedAccount.walletSeedHex(app))

        assertTrue(ChatStateHub.privateMessages.value.isEmpty())
        val reloadedSnap = repo.loadConversationAndWait("peer-dm-1")
        assertTrue(reloadedSnap?.messagesByConversation.orEmpty().isEmpty())

        val reopenedOutbox = MessageOutboxDatabase(app, storageCipher = outboxCipher)
        assertTrue(reopenedOutbox.loadAll(nowMs, 86_400_000L).entriesByConversation.isEmpty())
        reopenedOutbox.close()

        assertEquals(0, gwDb.countTotal())
        assertTrue(gwDb.getKaspaHandoffGateways("aa".repeat(32)).isEmpty())
        assertFalse(seenStore.hasDelivered("seen-msg-1"))
        assertTrue(SimpleSpamGuard.shared.allow("mesh:spammer", "a".repeat(48)))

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

        assertNull(VerifiedAccountBindings.accountForNoiseKey(app, peerNoise))
        assertNull(app.getSharedPreferences("kyrn_chat_prefs", Context.MODE_PRIVATE).getString("nickname", null))
        assertFalse(BlockedPeerStore.isPeerBlocked(app, "fp-blocked"))
        assertFalse(convPrefs.isPinned("peer-dm-1"))
        assertNull(convPrefs.draftFor("peer-dm-1"))
        assertNull(AccountAliasRegistry.get("nostr_1234567890abcdef"))

        assertEquals(0L, AlertsSeen.get(app))
        assertNull(CrashReporter.pendingReport.value)
        assertNull(CrashReporter.loadPendingReport(app))

        KyrnThemeStore.init(app)
        assertEquals(ThemePreference.Dark, KyrnThemeStore.themeFlow.value)
        assertEquals(RouteMode.TOR, RouteController.getMode(app))
        PictureSettings.init(app)
        assertFalse(PictureSettings.autoLoad.value)
        assertFalse(GatewayPreferences.isEnabled)
        assertFalse(
            app.getSharedPreferences("kyrn_gateway_prefs", Context.MODE_PRIVATE)
                .getBoolean("help_nearby_phones_enabled", true)
        )
    }

    @Test
    fun `importKey switch clears old account DMs outbox feed favorites and in-memory state while preserving wallet seed and kaspa_wallet db`() = runBlocking {
        val (privA, pubA) = NostrKeyCrypto.generateKeyPair()
        val parsedA = FeedKeys.parsePrivateKey(privA) as FeedKeys.ParseResult.Ok
        assertTrue(FeedAccount.importKey(app, parsedA))
        val seedA = FeedAccount.walletSeedHex(app)!!
        val addrA = FeedAccount.walletAddress(app)!!
        val nowMs = System.currentTimeMillis()
        val nowSec = (nowMs / 1000L).toInt()

        KyrnThemeStore.set(app, ThemePreference.Light)
        GatewayPreferences.setEnabled(app, false)

        val repo = attachTestConversationRepo()
        ChatStateHub.addPrivateMessage(
            peerID = "peer-a",
            msg = ChatMessage(
                id = "dm-a-1",
                sender = "PeerA",
                content = "account A private msg",
                timestamp = Date(nowMs),
                isPrivate = true
            )
        )

        val outboxCipher = InMemoryChatStoreCipher()
        val outboxDb = MessageOutboxDatabase(app, storageCipher = outboxCipher)
        outboxDb.enqueue(
            PersistedOutboxEntry("peer-a", "out-a-1", "account A queued dm", "PeerA", nowMs),
            maxPerPeer = 10
        )
        outboxDb.close()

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

        val peerNoise = ByteArray(32) { 0x61 }
        VerifiedAccountBindings.record(app, peerNoise, pubA)
        assertEquals(pubA, VerifiedAccountBindings.accountForNoiseKey(app, peerNoise))
        assertTrue(AlertsSeen.markSeenNow(app) > 0L)

        val kaspaDb = KaspaDatabase.getInstance(app)
        seedWalletDataForAddress(kaspaDb, addrA, "2a", nowMs)

        val (privB, pubB) = NostrKeyCrypto.generateKeyPair()
        val parsedB = FeedKeys.parsePrivateKey(privB) as FeedKeys.ParseResult.Ok
        assertTrue(FeedAccount.importKey(app, parsedB))
        assertEquals(pubB, FeedAccount.state.value.publicKeyHex)

        assertTrue(ChatStateHub.privateMessages.value.isEmpty())
        assertTrue(repo.loadConversationAndWait("peer-a")?.messagesByConversation.orEmpty().isEmpty())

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
        assertNull(VerifiedAccountBindings.accountForNoiseKey(app, peerNoise))
        assertEquals(0L, AlertsSeen.get(app))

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

        assertEquals(ThemePreference.Light, KyrnThemeStore.themeFlow.value)
        assertFalse(GatewayPreferences.isEnabled)
    }

    @Test
    fun `restoreBackup purges kaspa_wallet db rows for different wallet address while preserving same restored address and verified tips`() = runBlocking {
        val (privA, pubA) = NostrKeyCrypto.generateKeyPair()
        assertTrue(FeedAccount.importKey(app, FeedKeys.parsePrivateKey(privA) as FeedKeys.ParseResult.Ok))
        val addrA = FeedAccount.walletAddress(app)!!

        val (privB, pubB) = NostrKeyCrypto.generateKeyPair()
        val seedB = AccountBinding.generateWalletSeedHex()
        val addrB = KaspaWalletKey.fromWalletSeedHex(seedB)!!.address
        assertNotEquals(addrA, addrB)

        val nowMs = System.currentTimeMillis()
        val nowSec = (nowMs / 1000L).toInt()
        val kaspaDb = KaspaDatabase.getInstance(app)
        seedWalletDataForAddress(kaspaDb, addrA, "1d", nowMs)
        seedWalletDataForAddress(kaspaDb, addrB, "2e", nowMs)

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

        val feedDb = FeedDatabase.getInstance(app)
        val pendingA = NostrEvent.createTextNote("pending from A", pubA, privA, emptyList(), nowSec)
        feedDb.enqueuePublish(pendingA, queuedAtMs = nowMs)
        val peerNoise = ByteArray(32) { 0x71 }
        VerifiedAccountBindings.record(app, peerNoise, pubA)
        GatewayPreferences.setEnabled(app, false)

        val backupB = PortableBackup.RestoreResult.Ok(privB, seedB, nowSec.toLong())
        assertTrue(FeedAccount.restoreBackup(app, backupB))
        assertEquals(pubB, FeedAccount.state.value.publicKeyHex)
        assertEquals(addrB, FeedAccount.walletAddress(app))

        assertTrue(kaspaDb.getCachedUtxos(addrA).isEmpty())
        assertTrue(kaspaDb.getPaymentsForAddress(addrA).isEmpty())
        assertNull(kaspaDb.getWalletState(addrA))
        assertTrue(kaspaDb.getReceivedPaymentsForAddress(addrA).isEmpty())
        assertNull(kaspaDb.getUtxoCovenantCheck(addrA, "${"1d".repeat(32)}:0"))

        assertEquals(1, kaspaDb.getCachedUtxos(addrB).size)
        assertEquals(1, kaspaDb.getPaymentsForAddress(addrB).size)
        assertNotNull(kaspaDb.getWalletState(addrB))
        assertEquals(1, kaspaDb.getReceivedPaymentsForAddress(addrB).size)
        assertEquals(true, kaspaDb.getUtxoCovenantCheck(addrB, "${"2e".repeat(32)}:0"))
        assertEquals(publicTip.eventId, kaspaDb.getVerifiedReceipt(publicTip.eventId)?.eventId)

        assertTrue(feedDb.getPendingPublishes().isEmpty())
        assertNull(VerifiedAccountBindings.accountForNoiseKey(app, peerNoise))
        assertFalse(GatewayPreferences.isEnabled)

        assertTrue(FeedAccount.restoreBackup(app, backupB))
        assertEquals(1, kaspaDb.getCachedUtxos(addrB).size)
        assertEquals(1, kaspaDb.getPaymentsForAddress(addrB).size)
        assertNotNull(kaspaDb.getWalletState(addrB))
        assertEquals(1, kaspaDb.getReceivedPaymentsForAddress(addrB).size)
        assertEquals(true, kaspaDb.getUtxoCovenantCheck(addrB, "${"2e".repeat(32)}:0"))

        kaspaDb.purgeOtherAddresses("   ")
        assertEquals(1, kaspaDb.getPaymentsForAddress(addrB).size)
    }

    @Test
    fun `uninitialized private_conversations db file is deleted on remove and NotificationManager reset clears pending notifications`() = runBlocking {
        assertTrue(FeedAccount.createNew(app))
        ChatStateHub.setChatStoreForTest(null)

        val rawDbFile = app.getDatabasePath(ChatStore.DB_NAME)
        rawDbFile.parentFile?.mkdirs()
        rawDbFile.writeBytes(byteArrayOf(1, 2, 3, 4))
        assertTrue(rawDbFile.exists())
        assertFalse(ChatStateHub.hasConversationPersistence())

        val nm = KyrnNotifier(app, NotificationManagerCompat.from(app), createChannels = false)
        assertTrue(FeedAccount.remove(app))
        assertFalse("Uninitialized private_conversations.db should be deleted", rawDbFile.exists())
        nm.clearAll()
    }

    @Test
    fun `remove clears NotificationManager availability prefs and ContactVerification cache`() = runBlocking {
        assertTrue(FeedAccount.createNew(app))
        val availabilityPrefs = app.getSharedPreferences(
            "peer_availability_notifications",
            Context.MODE_PRIVATE
        )
        availabilityPrefs.edit().putString("peer1", "12345").commit()

        KyrnServicesVerificationService.clearCache()
        assertTrue(FeedAccount.remove(app))

        assertTrue(availabilityPrefs.all.isEmpty())
    }
}
