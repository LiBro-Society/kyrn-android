package app.kyrn.play.impostor

import android.content.Context
import androidx.test.core.app.ApplicationProvider
import app.kyrn.feed.FeedAccount
import app.kyrn.play.core.GameEnvelope
import app.kyrn.play.core.GameKind
import app.kyrn.play.core.GameOp
import app.kyrn.play.core.GameSession
import app.kyrn.play.core.GameSessionEngine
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
import kotlin.random.Random

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class ImpostorPrivacyAndSecurityTest {
    private lateinit var store: GameSessionStore

    private fun pk(idx: Int): String = "%064x".format(idx + 1)

    @Before
    fun setUp() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        FeedAccount.useInMemoryVaultsForTests(ctx)
        FeedAccount.resetForTests()
        store = GameSessionStore(ctx, databaseName = "imp-sec-${System.nanoTime()}.db", cipher = InMemoryChatStoreCipher())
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
        host: String,
        players: List<String>,
        transport: GameTransport = GameTransport.NEARBY_BLE
    ): Pair<GameSession, PreparedImpostorDeal> {
        val channel = if (transport == GameTransport.CIRCLE) "c".repeat(64) else null
        val sid = "%032x".format(77)
        val base = GameSession(
            sessionId = sid,
            ownerPubkey = host,
            game = GameKind.IMPOSTOR,
            transport = transport,
            channelId = channel,
            hostPubkey = host,
            players = players,
            status = GameSessionStatus.ACTIVE,
            lastSeqByPlayer = mapOf(host to 1L),
            turnIndex = 0,
            createdAtSec = 100L,
            updatedAtSec = 100L
        )
        val deal = ImpostorEngine.prepareDeal(base, 1, 2L, "everyday", 1)!!
        val res = ImpostorEngine().validateMove(base, host, deal.commitEnvelope)
        assertTrue(res is MoveValidationResult.Accepted)
        val dealt = base.copy(stateJson = (res as MoveValidationResult.Accepted).nextStateJson)
        return dealt to deal
    }

    @Test
    fun impostorRoleNeverContainsSecretWordOnWireOrInStateJson() {
        val players = (0 until 5).map(::pk)
        val host = players.first()
        val (dealt, deal) = dealtSession(host, players)

        val stateJson = dealt.stateJson!!
        val secretWord = ImpostorWordDecks.wordAt(deal.hostSecret.deckId, deal.hostSecret.wordIndex)!!
        assertFalse(stateJson.contains(deal.hostSecret.saltHex))
        assertFalse(stateJson.contains("\"wordIndex\""))
        assertFalse(stateJson.contains("\"impostors\""))
        assertFalse(stateJson.contains("\"reveal\""))
        assertFalse(stateJson.contains(secretWord, ignoreCase = true))

        for ((peer, env) in deal.peerRoleEnvelopes) {
            if (peer in deal.hostSecret.impostorPubkeys) {
                assertEquals("impostor", env.payload["role"])
                assertFalse("Impostor wire payload leaked word!", env.payload.containsKey("word"))
            } else {
                assertEquals("crew", env.payload["role"])
                assertTrue(env.payload.containsKey("word"))
            }
        }
        if (deal.hostRole.role == ImpostorRole.IMPOSTOR) {
            assertNull(deal.hostRole.wordIndex)
        } else {
            assertNotNull(deal.hostRole.wordIndex)
        }
    }

    @Test
    fun validatePrivateRoleRejectsSpoofsDuplicatesMisdirectedAndCrossTransport() {
        val players = (0 until 4).map(::pk)
        val host = players[0]
        val alice = players[1]
        val bob = players[2]
        val (bleSession, bleDeal) = dealtSession(host, players, GameTransport.NEARBY_BLE)
        val (circleSession, circleDeal) = dealtSession(host, players, GameTransport.CIRCLE)

        val validAliceEnv = bleDeal.peerRoleEnvelopes[alice]!!

        val (spoof, _) = ImpostorEngine.validatePrivateRole(alice, bob, GameTransport.NEARBY_BLE, bleSession, validAliceEnv)
        assertNull(spoof)

        val (misdirected, _) = ImpostorEngine.validatePrivateRole(bob, host, GameTransport.NEARBY_BLE, bleSession, validAliceEnv)
        assertNull(misdirected)
        val missingTo = validAliceEnv.copy(payload = validAliceEnv.payload - "to")
        val (missingToRes, _) = ImpostorEngine.validatePrivateRole(alice, host, GameTransport.NEARBY_BLE, bleSession, missingTo)
        assertNull(missingToRes)

        val (cross1, _) = ImpostorEngine.validatePrivateRole(
            alice, host, GameTransport.DIRECT_MESSAGE, bleSession, validAliceEnv
        )
        assertNull(cross1)
        val (cross2, _) = ImpostorEngine.validatePrivateRole(
            alice, host, GameTransport.NEARBY_BLE, circleSession, circleDeal.peerRoleEnvelopes[alice]!!
        )
        assertNull(cross2)

        val smuggled = validAliceEnv.copy(
            payload = mapOf(
                "kind" to "role",
                "round" to "1",
                "deck" to "everyday",
                "role" to "impostor",
                "word" to "3",
                "to" to alice
            )
        )
        val (smugRes, _) = ImpostorEngine.validatePrivateRole(alice, host, GameTransport.NEARBY_BLE, bleSession, smuggled)
        assertNull(smugRes)

        val (okRole, err) = ImpostorEngine.validatePrivateRole(alice, host, GameTransport.NEARBY_BLE, bleSession, validAliceEnv)
        assertNull(err)
        assertNotNull(okRole)
        val roleStore = ImpostorRoleStore()
        assertTrue(roleStore.storeRole(alice, okRole!!))
        assertFalse("Duplicate overwrite MUST be rejected", roleStore.storeRole(alice, okRole))

        val lobbySession = bleSession.copy(status = GameSessionStatus.LOBBY, stateJson = null)
        val (earlyLobbyOk, earlyErr) = ImpostorEngine.validatePrivateRole(
            alice, host, GameTransport.NEARBY_BLE, lobbySession, validAliceEnv
        )
        assertNull(earlyErr)
        assertNotNull(earlyLobbyOk)
        val wrongRoundLobby = validAliceEnv.copy(payload = validAliceEnv.payload + ("round" to "2"))
        val (earlyLobbyBad, _) = ImpostorEngine.validatePrivateRole(
            alice, host, GameTransport.NEARBY_BLE, lobbySession, wrongRoundLobby
        )
        assertNull(earlyLobbyBad)
    }

    @Test
    fun roleStoreEnforcesMultiOwnerIsolationBoundsAndCleanups() {
        val ownerA = pk(10)
        val ownerB = pk(11)
        val sidBle = "%032x".format(1)
        val sidCircle = "%032x".format(2)
        val rs = ImpostorRoleStore()

        val roleBleA = ImpostorPrivateRole(sidBle, 1, ImpostorRole.CREW, "food", 2)
        val roleCircleA = ImpostorPrivateRole(sidCircle, 1, ImpostorRole.IMPOSTOR, "tech", null)
        val roleCircleB = ImpostorPrivateRole(sidCircle, 1, ImpostorRole.CREW, "tech", 4)

        assertTrue(rs.storeRole(ownerA, roleBleA))
        assertTrue(rs.storeRole(ownerA, roleCircleA))
        assertTrue(rs.storeRole(ownerB, roleCircleB))
        assertTrue(
            rs.storeHostSecret(
                ownerA,
                HostDealSecret(sidBle, 1, "food", 2, listOf(pk(1)), "a".repeat(64))
            )
        )
        assertTrue(
            rs.storeHostSecret(
                ownerA,
                HostDealSecret(sidCircle, 1, "tech", 3, listOf(pk(2)), "b".repeat(64))
            )
        )
        assertTrue(
            rs.storeHostSecret(
                ownerB,
                HostDealSecret(sidCircle, 1, "tech", 4, listOf(pk(3)), "c".repeat(64))
            )
        )

        assertNull(rs.getRole(ownerB, sidBle, 1))
        assertNull(rs.getHostSecret(ownerB, sidBle, 1))
        assertEquals(3, rs.getHostSecret(ownerA, sidCircle, 1)!!.wordIndex)
        assertEquals(4, rs.getHostSecret(ownerB, sidCircle, 1)!!.wordIndex)
        assertEquals(roleCircleB, rs.getRole(ownerB, sidCircle, 1))

        rs.clearBleRooms(setOf(sidBle))
        assertNull(rs.getRole(ownerA, sidBle, 1))
        assertNull(rs.getHostSecret(ownerA, sidBle, 1))
        assertEquals(roleCircleA, rs.getRole(ownerA, sidCircle, 1))
        assertNotNull(rs.getHostSecret(ownerA, sidCircle, 1))

        rs.clearOtherOwners(ownerB)
        assertNull(rs.getRole(ownerA, sidCircle, 1))
        assertNull(rs.getHostSecret(ownerA, sidCircle, 1))
        assertEquals(roleCircleB, rs.getRole(ownerB, sidCircle, 1))
        assertNotNull(rs.getHostSecret(ownerB, sidCircle, 1))

        for (r in 1..20) {
            rs.storeRole(ownerA, ImpostorPrivateRole(sidCircle, r, ImpostorRole.IMPOSTOR, "food", null))
        }
        assertEquals(ImpostorRoleStore.MAX_ENTRIES_PER_OWNER, rs.rolesForOwner(ownerA).size)
        assertNull(rs.getRole(ownerA, sidCircle, 1))
        assertNotNull(rs.getRole(ownerA, sidCircle, 20))

        rs.wipe()
        assertTrue(rs.roles.value.isEmpty())
    }

    @Test
    fun playServiceInterceptsRoleWithoutMutatingSeqAndCleansUpOnWipe() {
        val ctx = ApplicationProvider.getApplicationContext<Context>()
        assertTrue(FeedAccount.createNew(ctx))
        val owner = FeedAccount.state.value.publicKeyHex!!.trim().lowercase()
        val host = pk(0)
        val players = listOf(host, owner, pk(2), pk(3))
        val sid = "%032x".format(99)

        val eng = PlayService.engine(ctx)
        assertTrue(
            eng.applyEnvelope(owner, host, GameTransport.NEARBY_BLE, GameEnvelope(GameWireCodec.WIRE_VERSION, GameKind.IMPOSTOR, sid, 0L, GameOp.LOBBY))
                is GameSessionEngine.EngineResult.Accepted
        )
        for (p in players.drop(1)) {
            assertTrue(
                eng.applyEnvelope(owner, p, GameTransport.NEARBY_BLE, GameEnvelope(GameWireCodec.WIRE_VERSION, GameKind.IMPOSTOR, sid, 0L, GameOp.JOIN))
                    is GameSessionEngine.EngineResult.Accepted
            )
        }
        val started = (eng.applyEnvelope(
            owner, host, GameTransport.NEARBY_BLE,
            GameEnvelope(
                GameWireCodec.WIRE_VERSION, GameKind.IMPOSTOR, sid, 1L, GameOp.START,
                payload = GameSessionEngine.buildStartPayload(eng.getSession(owner, sid)!!.players)
            )
        ) as GameSessionEngine.EngineResult.Accepted).session
        val deal = ImpostorEngine.prepareDeal(started, 1, 2L, "sports", 1)!!
        val dealt = (eng.applyEnvelope(owner, host, GameTransport.NEARBY_BLE, deal.commitEnvelope)
            as GameSessionEngine.EngineResult.Accepted).session
        val hostSeqBefore = dealt.lastSeqByPlayer[host]

        val roleEnv = deal.peerRoleEnvelopes[owner]!!
        val roleRes = PlayService.onIncomingBleEnvelope(ctx, host, roleEnv)
        assertTrue("Expected role accepted: $roleRes", roleRes is GameSessionEngine.EngineResult.Accepted)
        assertNotNull(PlayService.impostorRoleStore.getRole(owner, sid, 1))

        assertEquals(hostSeqBefore, eng.getSession(owner, sid)!!.lastSeqByPlayer[host])

        val dupRes = PlayService.onIncomingBleEnvelope(ctx, host, roleEnv)
        assertTrue(dupRes is GameSessionEngine.EngineResult.Rejected)

        PlayService.clearBleRooms()
        assertNull(PlayService.impostorRoleStore.getRole(owner, sid, 1))

        assertFalse(PlayService.sendBleEnvelope(roleEnv, targetPeerId = "not-hex"))
    }

    @Test
    fun resignPreventsImpostorVotingCheatAndHostDeadlock() {
        val players = (0 until 5).map(::pk)
        val host = players[0]
        val sid = "%032x".format(123)
        val eng = GameSessionEngine(
            store = null,
            clockSec = { 1_000L },
            initialValidators = mapOf(GameKind.IMPOSTOR to ImpostorEngine())
        )
        eng.createLobby(host, GameKind.IMPOSTOR, GameTransport.NEARBY_BLE, sessionId = sid)
        players.drop(1).forEach { p ->
            eng.applyEnvelope(host, p, GameTransport.NEARBY_BLE, GameEnvelope(game = GameKind.IMPOSTOR, sessionId = sid, seq = 0L, op = GameOp.JOIN))
        }
        val started = (eng.applyEnvelope(
            host, host, GameTransport.NEARBY_BLE,
            GameEnvelope(
                game = GameKind.IMPOSTOR, sessionId = sid, seq = 1L, op = GameOp.START,
                payload = GameSessionEngine.buildStartPayload(eng.getSession(host, sid)!!.players)
            )
        ) as GameSessionEngine.EngineResult.Accepted).session
        var deal = ImpostorEngine.prepareDeal(started, 1, 2L, "everyday", 1)!!
        while (host in deal.hostSecret.impostorPubkeys) {
            deal = ImpostorEngine.prepareDeal(started, 1, 2L, "everyday", 1)!!
        }
        val impostor = deal.hostSecret.impostorPubkeys.first()
        var session = (eng.applyEnvelope(host, host, GameTransport.NEARBY_BLE, deal.commitEnvelope)
            as GameSessionEngine.EngineResult.Accepted).session
        val stateAfterDeal = ImpostorEngine.decodeState(session.stateJson)!!

        for (p in stateAfterDeal.clueOrder) {
            val seq = (session.lastSeqByPlayer[p] ?: -1L) + 1L
            session = (eng.applyEnvelope(
                host, p, GameTransport.NEARBY_BLE,
                GameEnvelope(game = GameKind.IMPOSTOR, sessionId = sid, seq = seq, op = GameOp.MOVE,
                    payload = mapOf("kind" to "clue", "round" to "1", "text" to "hint"))
            ) as GameSessionEngine.EngineResult.Accepted).session
        }
        for (p in players.filter { it != impostor }) {
            val seq = (session.lastSeqByPlayer[p] ?: -1L) + 1L
            session = (eng.applyEnvelope(
                host, p, GameTransport.NEARBY_BLE,
                GameEnvelope(game = GameKind.IMPOSTOR, sessionId = sid, seq = seq, op = GameOp.MOVE,
                    payload = mapOf("kind" to "vote", "round" to "1", "target" to impostor))
            ) as GameSessionEngine.EngineResult.Accepted).session
        }
        val impSeq = (session.lastSeqByPlayer[impostor] ?: -1L) + 1L
        session = (eng.applyEnvelope(
            host, impostor, GameTransport.NEARBY_BLE,
            GameEnvelope(game = GameKind.IMPOSTOR, sessionId = sid, seq = impSeq, op = GameOp.RESIGN)
        ) as GameSessionEngine.EngineResult.Accepted).session
        val revealEnv = ImpostorEngine.buildRevealEnvelope(session, deal.hostSecret, (session.lastSeqByPlayer[host] ?: -1L) + 1L)
        session = (eng.applyEnvelope(host, host, GameTransport.NEARBY_BLE, revealEnv)
            as GameSessionEngine.EngineResult.Accepted).session
        val revealed = ImpostorEngine.decodeState(session.stateJson)!!.reveal!!
        assertEquals(impostor, revealed.ejectedPubkey)
        assertEquals(ImpostorProtocol.WINNER_CREW, revealed.winner)

        val sid2 = "%032x".format(124)
        eng.createLobby(host, GameKind.IMPOSTOR, GameTransport.NEARBY_BLE, sessionId = sid2)
        players.drop(1).forEach { p ->
            eng.applyEnvelope(host, p, GameTransport.NEARBY_BLE, GameEnvelope(game = GameKind.IMPOSTOR, sessionId = sid2, seq = 0L, op = GameOp.JOIN))
        }
        val st2 = (eng.applyEnvelope(
            host, host, GameTransport.NEARBY_BLE,
            GameEnvelope(
                game = GameKind.IMPOSTOR, sessionId = sid2, seq = 1L, op = GameOp.START,
                payload = GameSessionEngine.buildStartPayload(eng.getSession(host, sid2)!!.players)
            )
        ) as GameSessionEngine.EngineResult.Accepted).session
        val deal2 = ImpostorEngine.prepareDeal(st2, 1, 2L, "everyday", 1)!!
        eng.applyEnvelope(host, host, GameTransport.NEARBY_BLE, deal2.commitEnvelope)
        val afterHostLeave = (eng.applyEnvelope(
            host, host, GameTransport.NEARBY_BLE,
            GameEnvelope(game = GameKind.IMPOSTOR, sessionId = sid2, seq = 3L, op = GameOp.RESIGN)
        ) as GameSessionEngine.EngineResult.Accepted).session
        assertEquals(players[1], afterHostLeave.hostPubkey)
        val resetSt = ImpostorEngine.decodeState(afterHostLeave.stateJson)!!
        assertEquals(ImpostorPhase.WAITING_DEAL, resetSt.phase)
        assertEquals(2, resetSt.round)
    }

    @Test
    fun fixedSeedMalformedInputFuzzNeverCrashesOrAcceptsCwe117() {
        val rng = Random(0x51A0_2027L)
        val players = (0 until 4).map(::pk)
        val host = players[0]
        val (dealt, _) = dealtSession(host, players)
        val engine = ImpostorEngine()

        val nastyChars = listOf(
            "\u0000", "\n", "\r", "\t", "\u0007", "\u001b", "\u202E", "\u200B", "\uFEFF",
            "\u2028", "\u2029", "\uD800", "\uDC00"
        )
        val keysPool = listOf("kind", "round", "deck", "impostors", "hash", "text", "target", "word", "salt", "role", "to", "extra")
        val kindsPool = listOf("deal_commit", "role", "clue", "vote", "reveal", "next_round", "bogus", "", "\n")

        repeat(240) { i ->
            val payload = LinkedHashMap<String, String>()
            val numKeys = rng.nextInt(0, 7)
            repeat(numKeys) {
                val k = keysPool[rng.nextInt(keysPool.size)]
                val v = when (rng.nextInt(6)) {
                    0 -> kindsPool[rng.nextInt(kindsPool.size)]
                    1 -> nastyChars[rng.nextInt(nastyChars.size)] + "abc"
                    2 -> "x".repeat(rng.nextInt(0, 200))
                    3 -> rng.nextInt(-5, 99999).toString()
                    4 -> players[rng.nextInt(players.size)]
                    else -> "0".repeat(rng.nextInt(1, 6)) + "1"
                }
                payload[k] = v
            }
            val sender = players[rng.nextInt(players.size)]
            val env = GameEnvelope(
                game = GameKind.IMPOSTOR,
                sessionId = dealt.sessionId,
                seq = i.toLong(),
                op = GameOp.MOVE,
                payload = payload
            )
            val res = engine.validateMove(dealt, sender, env)
            if (res is MoveValidationResult.Accepted && res.nextStateJson != null) {
                val parsed = ImpostorEngine.decodeState(res.nextStateJson)
                assertNotNull("Accepted state failed strict re-decode on iter $i", parsed)
                parsed!!.clues.forEach { clue ->
                    assertFalse(
                        "Accepted CWE-117 char in clue!",
                        ImpostorProtocol.CONTROL_OR_FORMAT.containsMatchIn(clue.text)
                    )
                }
            }
            ImpostorEngine.validatePrivateRole(players[1], host, GameTransport.NEARBY_BLE, dealt, env)
            ImpostorEngine.decodeState(payload.values.joinToString(":"))
        }
    }
}
