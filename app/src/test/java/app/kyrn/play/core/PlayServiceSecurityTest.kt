package app.kyrn.play.core

import androidx.test.core.app.ApplicationProvider
import app.kyrn.feed.FeedAccount
import app.kyrn.nostr.NostrEvent
import app.kyrn.nostr.NostrKind
import app.kyrn.services.BlockedPeerStore
import app.kyrn.services.InMemoryChatStoreCipher
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class PlayServiceSecurityTest {
    private lateinit var store: GameSessionStore
    private lateinit var storeCipher: InMemoryChatStoreCipher
    private lateinit var dbName: String
    private val peer = "b".repeat(64)
    private val blockedPeer = "c".repeat(64)
    private val oldOwner = "d".repeat(64)

    @Before
    fun setUp() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        FeedAccount.useInMemoryVaultsForTests(ctx)
        FeedAccount.resetForTests()
        dbName = "play-svc-${System.nanoTime()}.db"
        storeCipher = InMemoryChatStoreCipher()
        store = GameSessionStore(ctx, databaseName = dbName, cipher = storeCipher)
        PlayService.storeProviderForTests = { store }
        PlayService.wipe(ctx)
    }

    @After
    fun tearDown() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        PlayService.wipe(ctx)
        PlayService.storeProviderForTests = null
        BlockedPeerStore.unblockAccount(ctx, blockedPeer)
        FeedAccount.resetForTests()
    }

    @Test
    fun earlyBleFrameDoesNotPoisonStoreAndClearOtherOwnersRemovesOldRows() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        assertTrue(FeedAccount.createNew(ctx))
        val owner = FeedAccount.state.value.publicKeyHex!!

        val oldSid = "%032x".format(1)
        assertTrue(
            store.upsert(
                GameSession(
                    sessionId = oldSid,
                    ownerPubkey = oldOwner,
                    game = GameKind.POOL_8,
                    transport = GameTransport.DIRECT_MESSAGE,
                    channelId = peer,
                    hostPubkey = oldOwner,
                    players = listOf(oldOwner, peer),
                    status = GameSessionStatus.ACTIVE,
                    lastSeqByPlayer = mapOf(oldOwner to 0L),
                    turnIndex = 0,
                    createdAtSec = 100L,
                    updatedAtSec = 100L,
                    commitRound = null,
                    stateJson = null
                )
            )
        )
        assertNotNull(store.get(oldOwner, oldSid))

        val bleEnv = GameEnvelope(
            game = GameKind.LUDO,
            sessionId = "%032x".format(2),
            seq = 0L,
            op = GameOp.LOBBY
        )
        val res = PlayService.onIncomingBleEnvelope(ctx, peer, bleEnv)
        assertTrue(res is GameSessionEngine.EngineResult.Accepted)

        PlayService.clearOtherOwners(ctx, owner)
        assertNull(store.get(oldOwner, oldSid))
    }

    @Test
    fun blocksAccountBlockedBleSenderAndHandlesStoppedRadio() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        assertTrue(FeedAccount.createNew(ctx))

        assertNull(PlayService.startNearbyLobby(ctx, GameKind.POOL_8))

        BlockedPeerStore.blockAccount(ctx, blockedPeer)
        val env = GameEnvelope(
            game = GameKind.LUDO,
            sessionId = "%032x".format(3),
            seq = 0L,
            op = GameOp.LOBBY
        )
        val res = PlayService.onIncomingBleEnvelope(ctx, blockedPeer, env)
        assertTrue(res is GameSessionEngine.EngineResult.Rejected)
    }

    @Test
    fun inboundSelfCopyDmRumorUsesCounterpartyChannelId() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        assertTrue(FeedAccount.createNew(ctx))
        val owner = FeedAccount.state.value.publicKeyHex!!

        val sid = "%032x".format(4)
        val env = GameEnvelope(
            game = GameKind.POOL_8,
            sessionId = sid,
            seq = 0L,
            op = GameOp.LOBBY
        )
        val rumor = NostrEvent(
            pubkey = owner,
            createdAt = (System.currentTimeMillis() / 1_000L).toInt(),
            kind = NostrKind.DIRECT_MESSAGE,
            tags = listOf(listOf("p", peer), GameWireCodec.buildRumorTag(env)),
            content = GameWireCodec.fallbackRumorText(env)
        )
        assertTrue(PlayService.onIncomingNostrRumor(ctx, rumor, owner, owner, env))
        val stored = store.get(owner, sid)
        assertNotNull(stored)
        assertEquals(peer, stored!!.channelId)

        val joinEnv = GameEnvelope(game = GameKind.POOL_8, sessionId = sid, seq = 0L, op = GameOp.JOIN)
        val peerRumor = NostrEvent(
            pubkey = peer,
            createdAt = (System.currentTimeMillis() / 1_000L).toInt(),
            kind = NostrKind.DIRECT_MESSAGE,
            tags = listOf(listOf("p", owner), GameWireCodec.buildRumorTag(joinEnv)),
            content = GameWireCodec.fallbackRumorText(joinEnv)
        )
        assertTrue(PlayService.onIncomingNostrRumor(ctx, peerRumor, peer, owner, joinEnv))
    }

    @Test
    fun wipeClearsEngineAndBlocksStaleGenerationUpsert() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        assertTrue(FeedAccount.createNew(ctx))
        val owner = FeedAccount.state.value.publicKeyHex!!
        val genBeforeWipe = GameSessionStore.wipeGeneration()

        val sid = "%032x".format(5)
        val env = GameEnvelope(game = GameKind.POOL_8, sessionId = sid, seq = 0L, op = GameOp.LOBBY)
        val eng = PlayService.engine(ctx)
        assertTrue(
            eng.applyEnvelope(
                ownerPubkeyHex = owner,
                senderPubkeyHex = peer,
                transport = GameTransport.DIRECT_MESSAGE,
                envelope = env,
                channelId = peer,
                expectedWipeGeneration = genBeforeWipe
            ) is GameSessionEngine.EngineResult.Accepted
        )
        assertTrue(PlayService.wipe(ctx))
        assertTrue(PlayService.sessions.value.isEmpty())
        assertFalse(ctx.getDatabasePath(dbName).exists())

        val sid2 = "%032x".format(6)
        val env2 = GameEnvelope(game = GameKind.POOL_8, sessionId = sid2, seq = 0L, op = GameOp.LOBBY)
        val late = eng.applyEnvelope(
            ownerPubkeyHex = owner,
            senderPubkeyHex = peer,
            transport = GameTransport.DIRECT_MESSAGE,
            envelope = env2,
            channelId = peer,
            expectedWipeGeneration = genBeforeWipe
        )
        assertTrue(late is GameSessionEngine.EngineResult.Rejected)
        assertFalse(ctx.getDatabasePath(dbName).exists())
    }

    @Test
    fun persistedDmCircleSecretsSurviveProcessRestartAndStaleEpochCannotResurrectAfterWipe() {
        val ctx = ApplicationProvider.getApplicationContext<android.content.Context>()
        assertTrue(FeedAccount.createNew(ctx))
        val owner = FeedAccount.state.value.publicKeyHex!!.trim().lowercase()
        val sid = "%032x".format(77)
        val epochBefore = PlayService.currentEpoch()
        val genBefore = GameSessionStore.wipeGeneration()

        val role = app.kyrn.play.impostor.ImpostorPrivateRole(sid, 1, app.kyrn.play.impostor.ImpostorRole.CREW, "everyday", 3)
        val secret = app.kyrn.play.impostor.HostDealSecret(sid, 1, "everyday", 3, listOf(peer), "a".repeat(64))
        val nonce = "c".repeat(64)

        assertTrue(PlayService.storeImpostorRoleGuarded(ctx, owner, role, persist = true, expectedEpoch = epochBefore, expectedWipeGeneration = genBefore))
        assertTrue(PlayService.storeImpostorHostSecretGuarded(ctx, owner, secret, persist = true, expectedEpoch = epochBefore, expectedWipeGeneration = genBefore))
        assertTrue(PlayService.putLudoNonceGuarded(ctx, owner, sid, 0L, nonce, persist = true, expectedEpoch = epochBefore, expectedWipeGeneration = genBefore))

        val sameDbStore = GameSessionStore(ctx, databaseName = dbName, cipher = storeCipher)
        PlayService.impostorRoleStore.wipe()
        PlayService.ludoNonceStore.clearAll()
        assertNull(PlayService.impostorRoleStore.getRole(owner, sid, 1))
        assertNull(PlayService.ludoNonceStore.get(owner, sid, 0L))
        assertEquals(3, sameDbStore.listSecretsForOwner(owner).size)
        val restartDbName = "play-restart-${System.nanoTime()}.db"
        val restartStore = GameSessionStore(ctx, databaseName = restartDbName, cipher = storeCipher)
        assertTrue(
            restartStore.upsertSecret(
                owner, sid, GameSessionStore.SECRET_KIND_LUDO_NONCE, "0", """{"n":"$nonce"}"""
            )
        )
        assertTrue(
            restartStore.upsertSecret(
                owner, sid, GameSessionStore.SECRET_KIND_IMPOSTOR_ROLE, "1",
                """{"round":1,"role":"crew","deckId":"everyday","wordIndex":3}"""
            )
        )
        PlayService.wipe(ctx)
        PlayService.storeProviderForTests = { restartStore }
        PlayService.engine(ctx)
        assertEquals(nonce, PlayService.ludoNonceStore.get(owner, sid, 0L))
        assertEquals(3, PlayService.impostorRoleStore.getRole(owner, sid, 1)?.wordIndex)
        restartStore.wipeAll()
        PlayService.storeProviderForTests = { store }

        assertTrue(PlayService.wipe(ctx))
        assertFalse(PlayService.storeImpostorRoleGuarded(ctx, owner, role, persist = false, expectedEpoch = epochBefore, expectedWipeGeneration = genBefore))
        assertFalse(PlayService.putLudoNonceGuarded(ctx, owner, sid, 0L, nonce, persist = false, expectedEpoch = epochBefore, expectedWipeGeneration = genBefore))
        PlayService.publishPool8FramesGuarded(owner, sid, "1111111111111111", listOf(LongArray(32)), expectedEpoch = epochBefore)
        assertNull(PlayService.impostorRoleStore.getRole(owner, sid, 1))
        assertNull(PlayService.ludoNonceStore.get(owner, sid, 0L))
        assertTrue(app.kyrn.play.pool.Pool8Controller.framesBySession.value.isEmpty())
    }

    @Test
    fun sanitizeDisplayNameStripsBidiControlsAndCapsLength() {
        val nasty = "Alice\u202E\u2066\n\r\t\u0007" + "X".repeat(100)
        val clean = GameWireCodec.sanitizeDisplayName(nasty, peer)
        assertTrue(clean.length <= 40)
        assertFalse(clean.contains('\u202E'))
        assertFalse(clean.contains('\u2066'))
        assertFalse(clean.contains('\n'))
        assertFalse(clean.contains('\r'))
        assertEquals(peer.take(8), GameWireCodec.sanitizeDisplayName("\u202E\u200B  \n", peer))
    }

    @Test
    fun shellNavigatorClearsPlayPeerAndCircleContextOnTabSwitchCloseOverlayAndCloseWelcome() {
        app.kyrn.shell.ShellNavigator.reset()
        app.kyrn.shell.ShellNavigator.openPlay(peerPubkey = peer, circleId = "a".repeat(64))
        assertEquals(peer, app.kyrn.shell.ShellNavigator.playPeerPubkey)
        app.kyrn.shell.ShellNavigator.closeWelcome()
        assertNull(app.kyrn.shell.ShellNavigator.playPeerPubkey)
        assertNull(app.kyrn.shell.ShellNavigator.playCircleId)

        app.kyrn.shell.ShellNavigator.openPlay(peerPubkey = peer, circleId = "a".repeat(64))
        app.kyrn.shell.ShellNavigator.select(app.kyrn.shell.Tab.HOME)
        assertNull(app.kyrn.shell.ShellNavigator.playPeerPubkey)
        assertNull(app.kyrn.shell.ShellNavigator.playCircleId)

        app.kyrn.shell.ShellNavigator.reset()
        app.kyrn.shell.ShellNavigator.openPlay(peerPubkey = peer, circleId = "a".repeat(64))
        app.kyrn.shell.ShellNavigator.handleBack()
        assertNull(app.kyrn.shell.ShellNavigator.playPeerPubkey)
        assertNull(app.kyrn.shell.ShellNavigator.playCircleId)
        app.kyrn.shell.ShellNavigator.reset()
    }

    @Test
    fun shouldDedupBleResultOnlyExemptsTypedTransientMisses() {
        assertTrue(PlayService.shouldDedupBleResult(GameSessionEngine.EngineResult.Rejected("Unknown wild8s move kind")))
        assertTrue(PlayService.shouldDedupBleResult(GameSessionEngine.EngineResult.Rejected("Unknown or spent draw grant")))
        assertFalse(PlayService.shouldDedupBleResult(GameSessionEngine.EngineResult.Rejected("Unknown session for op move", transient = true)))
    }
}
