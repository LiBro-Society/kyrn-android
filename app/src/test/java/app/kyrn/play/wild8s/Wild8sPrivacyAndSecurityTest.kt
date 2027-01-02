package app.kyrn.play.wild8s

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import app.kyrn.feed.FeedAccount
import app.kyrn.play.core.GameEnvelope
import app.kyrn.play.core.GameKind
import app.kyrn.play.core.GameOp
import app.kyrn.play.core.GameSession
import app.kyrn.play.core.GameSessionStatus
import app.kyrn.play.core.GameSessionStore
import app.kyrn.play.core.GameTransport
import app.kyrn.play.core.GameWireCodec
import app.kyrn.play.core.MoveValidationResult
import app.kyrn.play.core.PlayService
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
class Wild8sPrivacyAndSecurityTest {
    private lateinit var store: GameSessionStore
    private fun pk(idx: Int): String = "%064x".format(idx + 1)

    @Before
    fun setUp() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        FeedAccount.useInMemoryVaultsForTests(ctx)
        FeedAccount.resetForTests()
        store = GameSessionStore(ctx, databaseName = "w8-sec-${System.nanoTime()}.db", cipher = InMemoryChatStoreCipher())
        PlayService.storeProviderForTests = { store }
        PlayService.wipe(ctx)
    }

    @After
    fun tearDown() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        PlayService.wipe(ctx)
        PlayService.storeProviderForTests = null
        FeedAccount.resetForTests()
    }

    private fun dealtSession(
        players: List<String>,
        transport: GameTransport = GameTransport.NEARBY_BLE
    ): Pair<GameSession, PreparedWild8sDeal> {
        val channel = when (transport) {
            GameTransport.CIRCLE -> "c".repeat(64)
            GameTransport.DIRECT_MESSAGE -> players[1]
            GameTransport.NEARBY_BLE -> null
        }
        val sid = "%032x".format(99)
        val base = GameSession(
            sessionId = sid,
            ownerPubkey = players[0],
            game = GameKind.WILD_8S,
            transport = transport,
            channelId = channel,
            hostPubkey = players[0],
            players = players,
            status = GameSessionStatus.ACTIVE,
            lastSeqByPlayer = mapOf(players[0] to 1L),
            turnIndex = 0,
            createdAtSec = 100L,
            updatedAtSec = 100L
        )
        val deal = Wild8sEngine.prepareDeal(base, 1, 2L)!!
        val res = Wild8sEngine().validateMove(base, players[0], deal.commitEnvelope) as MoveValidationResult.Accepted
        return base.copy(stateJson = res.nextStateJson) to deal
    }

    @Test
    fun publicStateNeverLeaksHandsDeckOrSaltAndPrivateEnvelopesRejectedInRoom() {
        val players = (0 until 4).map(::pk)
        val (dealt, deal) = dealtSession(players)
        val json = dealt.stateJson!!
        assertFalse(json.contains(deal.hostDeck.saltHex))
        assertFalse(json.contains("deckOrder"))
        assertFalse(json.contains("hostHand"))
        assertFalse(json.contains("peerHand"))

        val eng = Wild8sEngine()
        assertTrue(eng.validateMove(dealt, players[0], deal.peerHandEnvelopes[players[1]]!!) is MoveValidationResult.Rejected)

        val fakeDrawEnv = GameEnvelope(
            version = GameWireCodec.WIRE_VERSION,
            game = GameKind.WILD_8S,
            sessionId = dealt.sessionId,
            seq = 3L,
            op = GameOp.MOVE,
            payload = mapOf("kind" to "draw_cards", "round" to "1", "to" to players[1], "dseq" to "1", "cards" to "10")
        )
        assertTrue(eng.validateMove(dealt, players[0], fakeDrawEnv) is MoveValidationResult.Rejected)
    }

    @Test
    fun validatePrivateHandAndDrawEnforceAuthTransportCommitAndReplay() {
        val players = (0 until 3).map(::pk)
        val host = players[0]
        val alice = players[1]
        val bob = players[2]
        val (bleSession, bleDeal) = dealtSession(players, GameTransport.NEARBY_BLE)
        val (circleSession, circleDeal) = dealtSession(players, GameTransport.CIRCLE)

        val validAlice = bleDeal.peerHandEnvelopes[alice]!!

        assertNull(Wild8sEngine.validatePrivateHand(alice, bob, GameTransport.NEARBY_BLE, bleSession, validAlice).first)
        assertNull(Wild8sEngine.validatePrivateHand(bob, host, GameTransport.NEARBY_BLE, bleSession, validAlice).first)
        assertNull(Wild8sEngine.validatePrivateHand(alice, host, GameTransport.DIRECT_MESSAGE, bleSession, validAlice).first)
        assertNull(Wild8sEngine.validatePrivateHand(alice, host, GameTransport.NEARBY_BLE, circleSession, circleDeal.peerHandEnvelopes[alice]!!).first)
        val badCommit = validAlice.copy(payload = validAlice.payload + ("commit" to "0".repeat(64)))
        assertNull(Wild8sEngine.validatePrivateHand(alice, host, GameTransport.NEARBY_BLE, bleSession, badCommit).first)
        val okHand = Wild8sEngine.validatePrivateHand(alice, host, GameTransport.NEARBY_BLE, bleSession, validAlice).first
        assertNotNull(okHand)
        assertEquals(7, okHand!!.cards.size)

        val state = Wild8sEngine.decodeState(bleSession.stateJson)!!
        val pendingState = state.copy(
            awaitingDrawFor = alice,
            awaitingDrawCount = 2,
            awaitingDrawReason = Wild8sProtocol.DRAW_REASON_DRAW_TWO
        )
        val pendingSession = bleSession.copy(stateJson = Wild8sEngine.encodeState(pendingState))
        val unused = (0..107).first { it != state.topCardId && it !in okHand.cards }
        val drawTok = "7".repeat(32)
        val drawRoot = Wild8sProtocol.computeBatchRootHex(bleSession.sessionId, 1, 1, alice, listOf(unused), listOf(drawTok))!!
        val drawEnv = GameEnvelope(
            version = GameWireCodec.WIRE_VERSION,
            game = GameKind.WILD_8S,
            sessionId = bleSession.sessionId,
            seq = 1L,
            op = GameOp.MOVE,
            payload = mapOf(
                "kind" to "draw_cards",
                "round" to "1",
                "to" to alice,
                "dseq" to "1",
                "cards" to "$unused",
                "toks" to drawTok
            )
        )
        val (preGrantRes, preGrantErr) = Wild8sEngine.validatePrivateDraw(alice, host, GameTransport.NEARBY_BLE, pendingSession, drawEnv)
        assertNull(preGrantRes)
        assertEquals(Wild8sEngine.ERR_WAITING_DRAW_GRANT, preGrantErr)

        val grantedState = state.copy(
            drawGrantSeq = 1,
            lastDrawGrantTo = alice,
            lastDrawGrantCount = 1,
            drawGrants = mapOf(1 to Wild8sDrawGrantRecord(alice, drawRoot, 1, 0))
        )
        val grantedSession = bleSession.copy(stateJson = Wild8sEngine.encodeState(grantedState))
        assertNull(Wild8sEngine.validatePrivateDraw(alice, bob, GameTransport.NEARBY_BLE, grantedSession, drawEnv).first)
        assertNull(Wild8sEngine.validatePrivateDraw(bob, host, GameTransport.NEARBY_BLE, grantedSession, drawEnv).first)
        assertNull(Wild8sEngine.validatePrivateDraw(alice, host, GameTransport.DIRECT_MESSAGE, grantedSession, drawEnv).first)
        val okDraw = Wild8sEngine.validatePrivateDraw(alice, host, GameTransport.NEARBY_BLE, grantedSession, drawEnv).first
        assertNotNull(okDraw)
        assertEquals(1, okDraw!!.drawSeq)
        assertEquals(listOf(unused), okDraw.cards)
        assertEquals(listOf(drawTok), okDraw.tokens)
        val badTokEnv = drawEnv.copy(payload = drawEnv.payload + ("toks" to "8".repeat(32)))
        assertNull(Wild8sEngine.validatePrivateDraw(alice, host, GameTransport.NEARBY_BLE, grantedSession, badTokEnv).first)
        val bobDrawEnv = drawEnv.copy(payload = drawEnv.payload + ("to" to bob))
        assertNull(Wild8sEngine.validatePrivateDraw(bob, host, GameTransport.NEARBY_BLE, grantedSession, bobDrawEnv).first)
        val unused2 = (0..107).first { it != state.topCardId && it != unused && it !in okHand.cards }
        val inflatedEnv = drawEnv.copy(payload = drawEnv.payload + ("cards" to "$unused,$unused2") + ("toks" to "$drawTok,$drawTok"))
        assertNull(Wild8sEngine.validatePrivateDraw(alice, host, GameTransport.NEARBY_BLE, grantedSession, inflatedEnv).first)
    }

    @Test
    fun handStoreEnforcesOwnerIsolationImmutabilityDrawDedupAndWipe() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        val alice = pk(0)
        val bob = pk(1)
        val sid = "%032x".format(42)
        val commit = "e".repeat(64)
        val handStore = PlayService.wild8sHandStore

        val hAlice = Wild8sPrivateHand(sid, 1, commit, listOf(0, 1, 2, 3, 4, 5, 6))
        val hBob = Wild8sPrivateHand(sid, 1, commit, listOf(10, 11, 12, 13, 14, 15, 16))
        assertTrue(handStore.storeHand(alice, hAlice))
        assertFalse(handStore.storeHand(alice, hBob))
        assertTrue(handStore.storeHand(bob, hBob))

        assertTrue(handStore.removeCard(alice, sid, 1, 3))
        assertFalse(handStore.removeCard(alice, sid, 1, 3))
        assertEquals(6, handStore.getHand(alice, sid, 1)!!.cards.size)

        val tok = "5".repeat(32)
        assertTrue(handStore.addDrawnCards(alice, sid, 1, 1, listOf(20, 21), listOf(tok, tok)))
        assertFalse(handStore.addDrawnCards(alice, sid, 1, 1, listOf(22), listOf(tok)))
        assertFalse(handStore.addDrawnCards(alice, sid, 1, 2, listOf(20), listOf(tok)))
        assertEquals(8, handStore.getHand(alice, sid, 1)!!.cards.size)
        assertTrue(handStore.getHand(alice, sid, 1)!!.drawBatches.containsKey(1))
        assertTrue(handStore.removeCard(alice, sid, 1, 20, usedSlotKey = "1:0"))
        assertTrue(handStore.getHand(alice, sid, 1)!!.drawBatches.containsKey(1))
        assertTrue(handStore.removeCard(alice, sid, 1, 21, usedSlotKey = "1:1"))
        assertFalse("Completely spent draw batch must be pruned", handStore.getHand(alice, sid, 1)!!.drawBatches.containsKey(1))

        val deckA = Wild8sHostDeck(sid, 1, (0 until 108).toList(), 20, "a".repeat(64))
        val deckB = Wild8sHostDeck(sid, 1, (0 until 108).toList(), 25, "b".repeat(64))
        assertTrue(handStore.storeHostDeck(alice, deckA))
        assertTrue(handStore.storeHostDeck(bob, deckB))
        assertEquals(20, handStore.getHostDeck(alice, sid, 1)!!.nextDrawIndex)
        assertEquals(25, handStore.getHostDeck(bob, sid, 1)!!.nextDrawIndex)

        PlayService.clearOtherOwners(ctx, alice)
        assertNotNull(handStore.getHand(alice, sid, 1))
        assertNull(handStore.getHand(bob, sid, 1))
        assertNotNull(handStore.getHostDeck(alice, sid, 1))
        assertNull(handStore.getHostDeck(bob, sid, 1))

        PlayService.wipe(ctx)
        assertNull(handStore.getHand(alice, sid, 1))
        assertNull(handStore.getHostDeck(alice, sid, 1))
        assertTrue(handStore.hands.value.isEmpty())
    }
}
