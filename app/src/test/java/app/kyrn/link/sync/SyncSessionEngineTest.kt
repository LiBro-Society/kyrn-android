package app.kyrn.link.sync

import app.kyrn.kaspa.KaspaWitnessEndpoint
import app.kyrn.kaspa.KaspaWitnessPolicy
import app.kyrn.kaspa.KaspaWitnessReceipt
import app.kyrn.kaspa.KaspaWitnessReceiptCodec
import app.kyrn.kaspa.core.KaspaAddress
import app.kyrn.kaspa.core.Schnorr
import app.kyrn.link.crypto.InMemoryLinkHelloSigner
import app.kyrn.link.crypto.LinkCipherChannel
import app.kyrn.link.crypto.LinkHandshake
import app.kyrn.link.crypto.LinkHello
import app.kyrn.link.crypto.LinkRole
import app.kyrn.nostr.EphemeralEventSigner
import app.kyrn.nostr.NostrEvent
import app.kyrn.nostr.NostrKeyCrypto
import app.kyrn.nostr.NostrKind
import app.kyrn.nostr.PqKeys
import app.kyrn.nostr.PqPrekey
import app.kyrn.nostr.toHexString
import app.kyrn.protocol.KaspaHandoffPacket
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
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
class SyncSessionEngineTest {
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

    private val nowSec = 1_750_000_000L
    private val queues = ArrayList<EnvelopeQueue>()

    private fun newQueue(tag: String): EnvelopeQueue {
        val q = EnvelopeQueue(
            context = RuntimeEnvironment.getApplication(),
            dbName = "s_${tag}_${UUID.randomUUID().toString().take(6)}.db",
            clockSec = { nowSec }
        )
        queues.add(q)
        return q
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

    private fun makeWitnessPair(): Pair<ByteArray, KaspaWitnessPolicy> {
        val priv = NostrKeyCrypto.generatePrivateKeyBytes()
        val pubHex = NostrKeyCrypto.derivePublicKeyBytes(priv).toHexString()
        val policy = KaspaWitnessPolicy(
            requiredQuorum = 1,
            witnesses = listOf(KaspaWitnessEndpoint("w1", "https://witness.example", pubHex))
        )
        return priv to policy
    }

    private fun makeReceiptEnv(txId: String, priv: ByteArray, pubHex: String): StoredEnvelope {
        val addr = KaspaAddress.encode("kaspa", 0.toByte(), ByteArray(32) { 0x22 })
        val unsigned = KaspaWitnessReceipt(1, txId, addr, 50_000_000L, 500L, pubHex, "0".repeat(128))
        val sig = Schnorr.sign(KaspaWitnessReceiptCodec.canonicalDigest(unsigned), priv).toHexString()
        val json = KaspaWitnessReceiptCodec.encodeReceiptsTagJson(listOf(unsigned.copy(sig = sig)))!!
        return LinkEnvelope.fromKaspaResult(KaspaHandoffPacket.Result(txId, true, "ok", json), nowSec)!!
    }

    @After
    fun tearDown() {
        queues.forEach { it.wipe() }
        queues.clear()
    }

    @Test
    fun syncsPrekeyGiftWrapPostAndImmediateKaspaReceipt() {
        val (wPriv, policy) = makeWitnessPair()
        val wPubHex = policy.witnesses.first().pubkeyHex
        val validator = LinkEnvelopeValidator(witnessPolicy = policy)
        val qInit = newQueue("i")
        val qResp = newQueue("r")

        val signerA = EphemeralEventSigner.generate()
        val signerB = EphemeralEventSigner.generate()
        try {
            val pk = PqKeys.publicKeyFor(ByteArray(32) { 7 }, NostrKeyCrypto.derivePublicKeyBytes(NostrKeyCrypto.generatePrivateKeyBytes()))
            val prekeyEnv = LinkEnvelope.fromPqPrekeyJson(
                PqPrekey.toJson(PqPrekey.build(signerA, pk, nowSec.toInt())),
                signerA.pubkeyHex,
                nowSec
            )
            val giftWrapEnv = LinkEnvelope.fromGiftWrapJson(
                signerA.sign(
                    NostrEvent(
                        pubkey = signerA.pubkeyHex,
                        createdAt = nowSec.toInt(),
                        kind = NostrKind.GIFT_WRAP,
                        tags = listOf(listOf("p", signerB.pubkeyHex)),
                        content = "secret-dm"
                    )
                ).toJsonString(),
                nowSec
            )
            val postEnv = LinkEnvelope.fromNearbyEventJson(
                signerB.sign(
                    NostrEvent(
                        pubkey = signerB.pubkeyHex,
                        createdAt = nowSec.toInt(),
                        kind = NostrKind.TEXT_NOTE,
                        tags = emptyList(),
                        content = "nearby post text"
                    )
                ).toJsonString(),
                signerB.pubkeyHex,
                nowSec
            )
            val txId = "cd".repeat(32)
            val handoffEnv = LinkEnvelope.fromKaspaHandoff(
                KaspaHandoffPacket.Handoff(txId, """{"version":0}""".toByteArray(Charsets.UTF_8)),
                nowSec
            )!!
            val receiptEnv = makeReceiptEnv(txId, wPriv, wPubHex)

            assertTrue(qInit.enqueueLocal(prekeyEnv, nowSec))
            assertTrue(qInit.enqueueLocal(giftWrapEnv, nowSec))
            assertTrue(qInit.enqueueLocal(handoffEnv, nowSec))
            assertTrue(qResp.enqueueLocal(postEnv, nowSec))

            val (chInit, chResp) = pairedChannels()
            val engInit = SyncSessionEngine(qInit, validator, clockSec = { nowSec })
            val engResp = SyncSessionEngine(qResp, validator, clockSec = { nowSec })

            var prekeyCallbackHit = false
            val exec = Executors.newFixedThreadPool(2)
            try {
                val fInit = exec.submit<SyncBurstSummary> {
                    engInit.runSession(chInit, LinkRole.INITIATOR, graceTxIdsToWait = setOf(txId))
                }
                val fResp = exec.submit<SyncBurstSummary> {
                    engResp.runSession(
                        chResp,
                        LinkRole.RESPONDER,
                        callbacks = object : SyncSessionCallbacks {
                            override fun onPqPrekeyAccepted(authorPubkeyHex: String, prekey: PqPrekey.Result.Accepted) {
                                prekeyCallbackHit = (authorPubkeyHex == signerA.pubkeyHex)
                            }

                            override fun awaitKaspaReceipt(
                                txIdHex: String,
                                handoff: KaspaHandoffPacket.Handoff?,
                                graceTimeoutMs: Long
                            ): StoredEnvelope? {
                                assertTrue(graceTimeoutMs in 1L..SyncSessionEngine.KASPA_WAIT_GRACE_MS)
                                assertNotNull(handoff)
                                assertEquals(txId, handoff?.normTxId)
                                return if (txIdHex == txId) receiptEnv else null
                            }
                        }
                    )
                }
                val sInit = fInit.get(10, TimeUnit.SECONDS)
                val sResp = fResp.get(10, TimeUnit.SECONDS)
                assertFalse(sInit.abortedByViolation)
                assertFalse(sResp.abortedByViolation)
                assertTrue(prekeyCallbackHit)
                assertTrue(qResp.containsId(prekeyEnv.envId, nowSec))
                assertTrue(qResp.containsId(giftWrapEnv.envId, nowSec))
                assertTrue(qResp.containsId(handoffEnv.envId, nowSec))
                assertTrue(qInit.containsId(postEnv.envId, nowSec))
                assertTrue(qInit.containsId(receiptEnv.envId, nowSec))
            } finally {
                chInit.close()
                chResp.close()
                exec.shutdownNow()
            }
        } finally {
            signerA.close()
            signerB.close()
        }
    }

    @Test
    fun slowKaspaReceiptDeliveredOnNextBurst() {
        val (wPriv, policy) = makeWitnessPair()
        val wPubHex = policy.witnesses.first().pubkeyHex
        val validator = LinkEnvelopeValidator(witnessPolicy = policy)
        val qInit = newQueue("si")
        val qResp = newQueue("sr")
        val txId = "ef".repeat(32)
        val handoffEnv = LinkEnvelope.fromKaspaHandoff(
            KaspaHandoffPacket.Handoff(txId, """{"version":0}""".toByteArray(Charsets.UTF_8)),
            nowSec
        )!!
        val receiptEnv = makeReceiptEnv(txId, wPriv, wPubHex)
        assertTrue(qInit.enqueueLocal(handoffEnv, nowSec))

        val (c1Init, c1Resp) = pairedChannels()
        val engInit = SyncSessionEngine(qInit, validator, clockSec = { nowSec }, kaspaGraceMs = 50L)
        val engResp = SyncSessionEngine(qResp, validator, clockSec = { nowSec }, kaspaGraceMs = 50L)
        val exec = Executors.newFixedThreadPool(2)
        try {
            val f1i = exec.submit<SyncBurstSummary> {
                engInit.runSession(c1Init, LinkRole.INITIATOR, graceTxIdsToWait = setOf(txId))
            }
            val f1r = exec.submit<SyncBurstSummary> {
                engResp.runSession(
                    c1Resp,
                    LinkRole.RESPONDER,
                    callbacks = object : SyncSessionCallbacks {
                        override fun awaitKaspaReceipt(
                            txIdHex: String,
                            handoff: KaspaHandoffPacket.Handoff?,
                            graceTimeoutMs: Long
                        ): StoredEnvelope? {
                            assertTrue(graceTimeoutMs <= 50L)
                            assertNotNull(handoff)
                            return null
                        }
                    }
                )
            }
            f1i.get(10, TimeUnit.SECONDS)
            f1r.get(10, TimeUnit.SECONDS)
            assertFalse(qInit.containsId(receiptEnv.envId, nowSec))
            assertTrue(qResp.containsId(handoffEnv.envId, nowSec))

            assertTrue(qResp.enqueueLocal(receiptEnv, nowSec))

            val (c2Init, c2Resp) = pairedChannels()
            val f2i = exec.submit<SyncBurstSummary> { engInit.runSession(c2Init, LinkRole.INITIATOR) }
            val f2r = exec.submit<SyncBurstSummary> { engResp.runSession(c2Resp, LinkRole.RESPONDER) }
            f2i.get(10, TimeUnit.SECONDS)
            f2r.get(10, TimeUnit.SECONDS)
            assertNotNull(qInit.getEnvelopeById(receiptEnv.envId, nowSec))
        } finally {
            exec.shutdownNow()
        }
    }

    @Test
    fun skipsUnknownFramesAndEnforcesBurstBudget() {
        val qInit = newQueue("ui")
        val qResp = newQueue("ur")
        val engInit = SyncSessionEngine(qInit, clockSec = { nowSec }, maxBurstBytes = 200)
        val (chInit, chResp) = pairedChannels()
        val exec = Executors.newFixedThreadPool(2)
        try {
            val fInit = exec.submit<SyncBurstSummary> {
                engInit.runSession(chInit, LinkRole.INITIATOR)
            }
            val fResp = exec.submit {
                chResp.recvRecord()
                val hugeUnknown = ByteArray(6 + 220)
                hugeUnknown[0] = 0x01
                hugeUnknown[1] = 0x07
                hugeUnknown[4] = 0
                hugeUnknown[5] = 220.toByte()
                chResp.sendRecord(hugeUnknown)
            }
            val summary = fInit.get(10, TimeUnit.SECONDS)
            fResp.get(10, TimeUnit.SECONDS)
            assertTrue(summary.abortedByViolation)
            assertTrue(chInit.isClosed)
        } finally {
            chInit.close()
            chResp.close()
            exec.shutdownNow()
        }
    }

    @Test
    fun rejectsPostSeq0HelloFrame() {
        val qInit = newQueue("hi")
        val engInit = SyncSessionEngine(qInit, clockSec = { nowSec })
        val (chInit, chResp) = pairedChannels()
        val exec = Executors.newFixedThreadPool(2)
        try {
            val fInit = exec.submit<SyncBurstSummary> { engInit.runSession(chInit, LinkRole.INITIATOR) }
            val fResp = exec.submit {
                chResp.recvRecord()
                chResp.sendRecord(byteArrayOf(0x01, 0x01, 0x00, 0x00, 0x00, 0x01, 0x01))
            }
            val summary = fInit.get(10, TimeUnit.SECONDS)
            fResp.get(10, TimeUnit.SECONDS)
            assertTrue(summary.abortedByViolation)
            assertTrue(chInit.isClosed)
        } finally {
            chInit.close()
            chResp.close()
            exec.shutdownNow()
        }
    }
}
