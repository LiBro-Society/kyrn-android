package app.kyrn.play.core

import app.kyrn.link.crypto.InMemoryLinkHelloSigner
import app.kyrn.link.crypto.LinkCipherChannel
import app.kyrn.link.crypto.LinkHandshake
import app.kyrn.link.crypto.LinkHello
import app.kyrn.link.crypto.LinkRole
import app.kyrn.link.sync.EnqueueOutcome
import app.kyrn.link.sync.EnvelopeDetail
import app.kyrn.link.sync.EnvelopePriority
import app.kyrn.link.sync.EnvelopeQueue
import app.kyrn.link.sync.EnvelopeValidationResult
import app.kyrn.link.sync.LinkEnvelope
import app.kyrn.link.sync.LinkEnvelopeValidator
import app.kyrn.link.sync.LinkFrame
import app.kyrn.link.sync.LinkFrameCodec
import app.kyrn.link.sync.StoredEnvelope
import app.kyrn.link.sync.SyncSessionCallbacks
import app.kyrn.link.sync.SyncSessionEngine
import app.kyrn.nostr.EphemeralEventSigner
import app.kyrn.nostr.NostrEvent
import app.kyrn.nostr.NostrKind
import app.kyrn.nostr.toHexString
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.IOException
import java.io.InputStream
import java.io.OutputStream
import java.util.UUID
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE)
class PlayBleEnvelopeTest {
    private var nowSec = 1_750_000_000L
    private val queues = ArrayList<EnvelopeQueue>()

    private fun newQueue(): EnvelopeQueue {
        val q = EnvelopeQueue(
            context = RuntimeEnvironment.getApplication(),
            dbName = "play_q_${UUID.randomUUID().toString().take(6)}.db",
            clockSec = { nowSec }
        )
        queues.add(q)
        return q
    }

    @After
    fun tearDown() {
        queues.forEach { it.wipe() }
        queues.clear()
    }

    @Test
    fun validatorAcceptsValidPlay0x05AndRejectsMalformedOrOversized() {
        val validator = LinkEnvelopeValidator()
        val env = GameEnvelope(
            game = GameKind.IMPOSTOR,
            sessionId = "0123456789abcdef0123456789abcdef",
            seq = 0L,
            op = GameOp.LOBBY,
            payload = mapOf("topic" to "cafe")
        )
        val stored = LinkEnvelope.fromPlayEphemeral(env, nowSec)
        assertNotNull(stored)
        assertEquals(LinkEnvelope.ENV_PLAY_EPHEMERAL_05, stored!!.envType)
        assertEquals(EnvelopePriority.TIER_1, stored.priority)
        assertTrue(stored.noReGossip)
        assertEquals(nowSec + 900L, stored.expiresAtSec)

        val res = validator.validate(stored.toFrame(), nowSec)
        assertTrue(res is EnvelopeValidationResult.Accepted)
        val accepted = res as EnvelopeValidationResult.Accepted
        assertTrue(accepted.envelope.noReGossip)
        assertEquals(env, (accepted.detail as EnvelopeDetail.PlayEphemeral).envelope)

        val badBody = "{not-json}".toByteArray(Charsets.UTF_8)
        val badId = LinkEnvelope.computeEnvelopeId(LinkEnvelope.ENV_PLAY_EPHEMERAL_05, badBody)
        assertTrue(
            validator.validate(
                LinkFrame.Envelope(LinkEnvelope.ENV_PLAY_EPHEMERAL_05, badId, nowSec, badBody),
                nowSec
            ) is EnvelopeValidationResult.Rejected
        )

        val bigBody = ByteArray(LinkEnvelope.MAX_PLAY_EPHEMERAL_BODY_BYTES + 1) { ' '.code.toByte() }
        val bigId = LinkEnvelope.computeEnvelopeId(LinkEnvelope.ENV_PLAY_EPHEMERAL_05, bigBody)
        assertTrue(
            validator.validate(
                LinkFrame.Envelope(LinkEnvelope.ENV_PLAY_EPHEMERAL_05, bigId, nowSec, bigBody),
                nowSec
            ) is EnvelopeValidationResult.Rejected
        )
    }

    @Test
    fun envelopeQueueKeeps0x05StrictlyRamOnlyWith64CapTtlAndNoReGossipForRemote() {
        val q = newQueue()
        val firstEnv = LinkEnvelope.fromPlayEphemeral(
            GameEnvelope(
                game = GameKind.LUDO,
                sessionId = "%032x".format(1),
                seq = 0L,
                op = GameOp.LOBBY
            ),
            createdAtSec = nowSec
        )!!
        assertEquals(EnqueueOutcome.INSERTED, q.enqueueLocalResult(firstEnv, nowSec, isLocal = true))
        assertEquals(0, q.count(nowSec))
        assertEquals(1, q.playRamCount(nowSec))
        assertTrue(q.isLocalPlayEnvelope(firstEnv.envIdHex, nowSec))
        val offeredLocal = q.listOfferedIds(nowSec = nowSec).map { it.toHexString() }
        assertTrue(firstEnv.envIdHex in offeredLocal)

        val remoteEnv = LinkEnvelope.fromPlayEphemeral(
            GameEnvelope(
                game = GameKind.POOL_8,
                sessionId = "%032x".format(999),
                seq = 0L,
                op = GameOp.LOBBY
            ),
            createdAtSec = nowSec
        )!!
        assertEquals(EnqueueOutcome.INSERTED, q.enqueueLocalResult(remoteEnv, nowSec, isLocal = false))
        assertFalse(q.isLocalPlayEnvelope(remoteEnv.envIdHex, nowSec))
        val offeredAfterRemote = q.listOfferedIds(nowSec = nowSec).map { it.toHexString() }
        assertFalse(remoteEnv.envIdHex in offeredAfterRemote)

        for (i in 2..70) {
            val e = LinkEnvelope.fromPlayEphemeral(
                GameEnvelope(
                    game = GameKind.WILD_8S,
                    sessionId = "%032x".format(i),
                    seq = 0L,
                    op = GameOp.LOBBY
                ),
                createdAtSec = nowSec
            )!!
            q.enqueueLocalResult(e, nowSec, isLocal = true)
        }
        assertEquals(EnvelopeQueue.MAX_PLAY_RAM_ENVELOPES, q.playRamCount(nowSec))
        assertEquals(0, q.count(nowSec))
        assertNull(q.getEnvelopeById(firstEnv.envId, nowSec))

        assertTrue(q.wipe())
        assertEquals(0, q.playRamCount(nowSec))

        val expEnv = LinkEnvelope.fromPlayEphemeral(
            GameEnvelope(
                game = GameKind.LUDO,
                sessionId = "%032x".format(888),
                seq = 0L,
                op = GameOp.LOBBY
            ),
            createdAtSec = nowSec
        )!!
        q.enqueueLocalResult(expEnv, nowSec, isLocal = true)
        assertEquals(1, q.playRamCount(nowSec))
        assertEquals(0, q.playRamCount(nowSec + LinkEnvelope.TTL_PLAY_EPHEMERAL_SEC))
        assertNull(q.getEnvelopeById(expEnv.envId, nowSec + LinkEnvelope.TTL_PLAY_EPHEMERAL_SEC))
    }

    @Test
    fun play0x05OffersAreCappedAndNeverStarveTier012() {
        val q = newQueue()
        val signer = EphemeralEventSigner.generate()
        try {
            for (i in 1..12) {
                val gw = signer.sign(
                    NostrEvent(
                        pubkey = signer.pubkeyHex,
                        createdAt = (nowSec - i).toInt(),
                        kind = NostrKind.GIFT_WRAP,
                        tags = listOf(listOf("p", "a".repeat(64))),
                        content = "wrap-$i"
                    )
                )
                assertEquals(
                    EnqueueOutcome.INSERTED,
                    q.enqueueLocalResult(LinkEnvelope.fromGiftWrapJson(gw.toJsonString(), nowSec), nowSec)
                )
            }
            for (i in 1..45) {
                val postSigner = EphemeralEventSigner.generate()
                try {
                    val note = postSigner.sign(
                        NostrEvent(
                            pubkey = postSigner.pubkeyHex,
                            createdAt = (nowSec - i).toInt(),
                            kind = NostrKind.TEXT_NOTE,
                            tags = emptyList(),
                            content = "post-$i"
                        )
                    )
                    val env = LinkEnvelope.fromNearbyEventJson(
                        json = note.toJsonString(),
                        authorPubkeyHex = postSigner.pubkeyHex,
                        createdAtSec = nowSec,
                        isBoardPost = false,
                        isDeletion = false
                    )
                    assertEquals(EnqueueOutcome.INSERTED, q.enqueueLocalResult(env, nowSec))
                } finally {
                    postSigner.close()
                }
            }
            val playIds = ArrayList<String>(64)
            for (i in 1..64) {
                val p = LinkEnvelope.fromPlayEphemeral(
                    GameEnvelope(
                        game = GameKind.POOL_8,
                        sessionId = "%032x".format(i),
                        seq = 0L,
                        op = GameOp.LOBBY
                    ),
                    createdAtSec = nowSec
                )!!
                playIds.add(p.envIdHex)
                assertEquals(EnqueueOutcome.INSERTED, q.enqueueLocalResult(p, nowSec, isLocal = true))
            }
            val offered = q.listOfferedIds(limit = LinkFrameCodec.MAX_ID_COUNT, nowSec = nowSec)
                .map { it.toHexString() }
            val playCount = offered.count { it in playIds }
            assertEquals(EnvelopeQueue.HAVE_MAX_PLAY, playCount)
            assertEquals(LinkFrameCodec.MAX_ID_COUNT, offered.size)
            assertEquals(LinkFrameCodec.MAX_ID_COUNT - EnvelopeQueue.HAVE_MAX_PLAY, offered.size - playCount)
            assertTrue(playIds.last() in offered)
            assertFalse(playIds.first() in offered)
        } finally {
            signer.close()
        }
    }

    @Test
    fun syncSessionEngineDedups0x05AcrossConsecutiveBurstsWithoutEvictingLocalPlay() {
        val qA = newQueue()
        val qB = newQueue()
        val incoming = LinkEnvelope.fromPlayEphemeral(
            GameEnvelope(
                game = GameKind.LUDO,
                sessionId = "%032x".format(10),
                seq = 0L,
                op = GameOp.LOBBY
            ),
            createdAtSec = nowSec
        )!!
        val bLocal = LinkEnvelope.fromPlayEphemeral(
            GameEnvelope(
                game = GameKind.POOL_8,
                sessionId = "%032x".format(20),
                seq = 0L,
                op = GameOp.LOBBY
            ),
            createdAtSec = nowSec
        )!!
        assertEquals(EnqueueOutcome.INSERTED, qA.enqueueLocalResult(incoming, nowSec, isLocal = true))
        assertEquals(EnqueueOutcome.INSERTED, qB.enqueueLocalResult(bLocal, nowSec, isLocal = true))

        val bReceivedPlay = ArrayList<String>()
        val cbB = object : SyncSessionCallbacks {
            override fun onEnvelopeAccepted(accepted: EnvelopeValidationResult.Accepted) {
                if (accepted.detail is EnvelopeDetail.PlayEphemeral) {
                    bReceivedPlay.add(accepted.envelope.envIdHex)
                }
            }
        }
        val validator = LinkEnvelopeValidator()
        val exec = Executors.newFixedThreadPool(2)
        try {
            repeat(2) {
                val (chA, chB) = pairedChannels()
                val fA = exec.submit<Unit> {
                    SyncSessionEngine(qA, validator, clockSec = { nowSec })
                        .runSession(chA, LinkRole.INITIATOR)
                }
                val fB = exec.submit<Unit> {
                    SyncSessionEngine(qB, validator, clockSec = { nowSec })
                        .runSession(chB, LinkRole.RESPONDER, callbacks = cbB)
                }
                fA.get(10, TimeUnit.SECONDS)
                fB.get(10, TimeUnit.SECONDS)
            }
        } finally {
            exec.shutdownNow()
        }

        assertEquals(listOf(incoming.envIdHex), bReceivedPlay)
        assertTrue(qB.isLocalPlayEnvelope(bLocal.envIdHex, nowSec))
        assertFalse(qB.isLocalPlayEnvelope(incoming.envIdHex, nowSec))
        assertEquals(0, qB.count(nowSec))
    }

    @Test
    fun ble0x05OffersAndDispatchesMultiFrameStartDealInChronologicalOrderAndSkipsDedupOnTransientMiss() {
        val qA = newQueue()
        val qB = newQueue()
        val sid = "%032x".format(55)
        val envStart = LinkEnvelope.fromPlayEphemeral(
            GameEnvelope(game = GameKind.IMPOSTOR, sessionId = sid, seq = 1L, op = GameOp.START),
            createdAtSec = nowSec
        )!!
        val envDeal = LinkEnvelope.fromPlayEphemeral(
            GameEnvelope(
                game = GameKind.IMPOSTOR,
                sessionId = sid,
                seq = 2L,
                op = GameOp.MOVE,
                payload = mapOf("kind" to "deal_commit", "round" to "1")
            ),
            createdAtSec = nowSec
        )!!
        val envRole = LinkEnvelope.fromPlayEphemeral(
            GameEnvelope(
                game = GameKind.IMPOSTOR,
                sessionId = sid,
                seq = 1L,
                op = GameOp.MOVE,
                payload = mapOf("kind" to "role", "round" to "1")
            ),
            createdAtSec = nowSec
        )!!

        assertEquals(EnqueueOutcome.INSERTED, qA.enqueueLocalResult(envStart, nowSec, isLocal = true))
        assertEquals(EnqueueOutcome.INSERTED, qA.enqueueLocalResult(envDeal, nowSec, isLocal = true))
        assertEquals(EnqueueOutcome.INSERTED, qA.enqueueLocalResult(envRole, nowSec, isLocal = true))

        val offeredHex = qA.listOfferedIds(nowSec = nowSec).map { it.toHexString() }
        assertEquals(listOf(envStart.envIdHex, envDeal.envIdHex, envRole.envIdHex), offeredHex)

        val dispatched = ArrayList<String>()
        var failFirstBurst = true
        val cbB = object : SyncSessionCallbacks {
            override fun onPlayEnvelopeAccepted(accepted: EnvelopeValidationResult.Accepted): Boolean {
                dispatched.add(accepted.envelope.envIdHex)
                return !failFirstBurst
            }
        }
        val validator = LinkEnvelopeValidator()
        val exec = Executors.newFixedThreadPool(2)
        try {
            val (chA1, chB1) = pairedChannels()
            val fA1 = exec.submit<Unit> { SyncSessionEngine(qA, validator, clockSec = { nowSec }).runSession(chA1, LinkRole.INITIATOR) }
            val fB1 = exec.submit<Unit> { SyncSessionEngine(qB, validator, clockSec = { nowSec }).runSession(chB1, LinkRole.RESPONDER, callbacks = cbB) }
            fA1.get(10, TimeUnit.SECONDS)
            fB1.get(10, TimeUnit.SECONDS)
            assertEquals(listOf(envStart.envIdHex, envDeal.envIdHex, envRole.envIdHex), dispatched)

            dispatched.clear()
            failFirstBurst = false
            val (chA2, chB2) = pairedChannels()
            val fA2 = exec.submit<Unit> { SyncSessionEngine(qA, validator, clockSec = { nowSec }).runSession(chA2, LinkRole.INITIATOR) }
            val fB2 = exec.submit<Unit> { SyncSessionEngine(qB, validator, clockSec = { nowSec }).runSession(chB2, LinkRole.RESPONDER, callbacks = cbB) }
            fA2.get(10, TimeUnit.SECONDS)
            fB2.get(10, TimeUnit.SECONDS)
            assertEquals(listOf(envStart.envIdHex, envDeal.envIdHex, envRole.envIdHex), dispatched)
        } finally {
            exec.shutdownNow()
        }

        val bogus = LinkEnvelope.fromPlayEphemeral(
            GameEnvelope(game = GameKind.LUDO, sessionId = "%032x".format(777), seq = 0L, op = GameOp.MOVE),
            createdAtSec = nowSec
        )!!
        repeat(EnvelopeQueue.MAX_PLAY_TRANSIENT_RETRIES - 1) {
            qB.recordTransientPlayMiss(bogus.envIdHex, bogus.expiresAtSec, nowSec)
            assertFalse(qB.containsId(bogus.envId, nowSec))
        }
        qB.recordTransientPlayMiss(bogus.envIdHex, bogus.expiresAtSec, nowSec)
        assertTrue(qB.containsId(bogus.envId, nowSec))
    }

    private class BytePipe {
        @Suppress("PLATFORM_CLASS_MAPPED_TO_KOTLIN")
        private val lock = Object()
        private val buf = ArrayDeque<Byte>()
        private var closed = false

        val input: InputStream = object : InputStream() {
            override fun read(): Int {
                synchronized(lock) {
                    while (buf.isEmpty() && !closed) lock.wait()
                    return if (buf.isEmpty()) -1 else buf.removeFirst().toInt() and 0xFF
                }
            }
            override fun read(b: ByteArray, off: Int, len: Int): Int {
                if (len == 0) return 0
                synchronized(lock) {
                    while (buf.isEmpty() && !closed) lock.wait()
                    if (buf.isEmpty()) return -1
                    val n = minOf(len, buf.size)
                    for (i in 0 until n) b[off + i] = buf.removeFirst()
                    return n
                }
            }
            override fun close() = closePipe()
        }

        val output: OutputStream = object : OutputStream() {
            override fun write(b: Int) {
                synchronized(lock) {
                    if (closed) throw IOException("Pipe closed")
                    buf.addLast(b.toByte())
                    lock.notifyAll()
                }
            }
            override fun write(b: ByteArray, off: Int, len: Int) {
                synchronized(lock) {
                    if (closed) throw IOException("Pipe closed")
                    for (i in 0 until len) buf.addLast(b[off + i])
                    lock.notifyAll()
                }
            }
            override fun close() = closePipe()
        }

        private fun closePipe() {
            synchronized(lock) {
                closed = true
                lock.notifyAll()
            }
        }
    }

    private fun pairedChannels(): Pair<LinkCipherChannel, LinkCipherChannel> {
        val aToB = BytePipe()
        val bToA = BytePipe()
        val exec = Executors.newFixedThreadPool(2)
        val initSigner = InMemoryLinkHelloSigner.generate()
        val respSigner = InMemoryLinkHelloSigner.generate()
        try {
            val initFuture = exec.submit<LinkCipherChannel> {
                val keys = LinkHandshake.initiate(bToA.input, aToB.output)
                val ch = LinkCipherChannel(bToA.input, aToB.output, keys)
                LinkHello.exchangeAndVerifyHello(ch, LinkRole.INITIATOR, ch.transcriptHash, initSigner, unixTsSec = nowSec)
                ch
            }
            val respFuture = exec.submit<LinkCipherChannel> {
                val keys = LinkHandshake.respond(aToB.input, bToA.output)
                val ch = LinkCipherChannel(aToB.input, bToA.output, keys)
                LinkHello.exchangeAndVerifyHello(ch, LinkRole.RESPONDER, ch.transcriptHash, respSigner, unixTsSec = nowSec)
                ch
            }
            return initFuture.get(10, TimeUnit.SECONDS) to respFuture.get(10, TimeUnit.SECONDS)
        } finally {
            initSigner.close()
            respSigner.close()
            exec.shutdownNow()
        }
    }
}
