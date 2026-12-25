package app.kyrn

import android.app.Application
import android.content.Context
import android.os.Build
import androidx.test.core.app.ApplicationProvider
import app.kyrn.link.sync.EnqueueOutcome
import app.kyrn.link.sync.EnvelopeQueue
import app.kyrn.link.sync.LinkEnvelope
import app.kyrn.net.ArtiEngine
import app.kyrn.net.RouteEngine
import app.kyrn.net.RouteMode
import app.kyrn.net.RouteState
import app.kyrn.protocol.KaspaHandoffPacket
import app.kyrn.service.KyrnNotifier
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [Build.VERSION_CODES.TIRAMISU])
class B55CrossSeamSecurityTest {
    private val app: Application
        get() = ApplicationProvider.getApplicationContext()

    @Test
    fun envelopeQueueRemoteFlushDoesNotClearScannerCooldowns() {
        val now = 1_750_000_000L
        val highPriorityCalls = AtomicInteger(0)
        val queue = EnvelopeQueue(
            context = app,
            dbName = "b55_remote_flush.db",
            clockSec = { now },
            onHighPriorityEnqueued = { highPriorityCalls.incrementAndGet() }
        )
        try {
            val remoteGiftWrap = LinkEnvelope.fromGiftWrapJson("""{"id":"remote1"}""", now)
            val session = queue.openStagingSession(now)
            session.stage(remoteGiftWrap, now)
            val flush = queue.flushSession(session, now)
            assertEquals(1, flush.flushedCount)
            assertEquals("Remote flush must not trigger scanner cooldown reset", 0, highPriorityCalls.get())

            val localGiftWrap = LinkEnvelope.fromGiftWrapJson("""{"id":"local1"}""", now)
            assertTrue(queue.enqueueLocal(localGiftWrap, now))
            assertEquals("Local Tier 1 enqueue must trigger scanner cooldown reset", 1, highPriorityCalls.get())
        } finally {
            assertTrue(queue.wipe())
        }
    }

    @Test
    fun envelopeQueueScopesTargetedKaspaHandoffAndBlocksNoReGossip() {
        val now = 1_750_000_000L
        val queue = EnvelopeQueue(
            context = app,
            dbName = "b55_scoped_gossip.db",
            clockSec = { now }
        )
        try {
            val handoff = KaspaHandoffPacket.Handoff(
                txId = "11".repeat(32),
                rawTxJson = """{"version":0}""".toByteArray(Charsets.UTF_8)
            )
            val targeted = LinkEnvelope.fromKaspaHandoff(handoff, now, targetPeerId = "peer_bob")!!
            assertTrue(queue.enqueueLocal(targeted, now))

            assertEquals(1, queue.listOfferedIds(64, now, remotePeerId = "peer_bob").size)
            assertEquals(0, queue.listOfferedIds(64, now, remotePeerId = "stranger_eve").size)
            assertEquals(0, queue.listOfferedIds(64, now, remotePeerId = null).size)

            val retargeted = targeted.withRouting(targetPeerId = "peer_carol")
            queue.enqueueLocalResult(retargeted, now)
            assertEquals(0, queue.listOfferedIds(64, now, remotePeerId = "peer_bob").size)
            assertEquals(1, queue.listOfferedIds(64, now, remotePeerId = "peer_carol").size)

            val incomingHandoff = KaspaHandoffPacket.Handoff(
                txId = "22".repeat(32),
                rawTxJson = """{"version":0}""".toByteArray(Charsets.UTF_8)
            )
            val noReGossipEnv = LinkEnvelope.fromKaspaHandoff(incomingHandoff, now, noReGossip = true)!!
            val session = queue.openStagingSession(now)
            session.stage(noReGossipEnv, now)
            assertEquals(1, queue.flushSession(session, now).flushedCount)
            assertTrue(queue.containsId(noReGossipEnv.envId, now))
            assertEquals(0, queue.listOfferedIds(64, now, remotePeerId = "stranger_eve").size)
            assertEquals(1, queue.listOfferedIds(64, now, remotePeerId = "peer_carol").size)
        } finally {
            assertTrue(queue.wipe())
        }
    }

    @Test
    fun routeEngineWipeTorStateReturnsTrueAndEnsureReconciledRebootsTor() = runBlocking {
        val ready = AtomicBoolean(false)
        val starts = AtomicInteger(0)
        val fakeEngine = object : ArtiEngine {
            override fun version(): String = "fake"
            override fun start(dataDir: String): Int {
                File(dataDir, "state").mkdirs()
                File(dataDir, "state/guard.json").writeText("{}")
                starts.incrementAndGet()
                ready.set(true)
                return 49152
            }
            override fun stop(): Int {
                ready.set(false)
                return 0
            }
            override fun isReady(): Boolean = ready.get()
        }
        val engine = RouteEngine(engine = fakeEngine, ioDispatcher = Dispatchers.IO)
        val artiDir = File(app.filesDir, RouteEngine.ARTI_DATA_DIR_NAME)

        engine.setMode(app, RouteMode.TOR)
        assertTrue(engine.awaitReady(5_000L))
        assertTrue(artiDir.exists())
        assertEquals(RouteState.RUNNING, engine.statusFlow.value.state)

        assertTrue(engine.wipeTorState(app))
        assertFalse(artiDir.exists())
        assertFalse(ready.get())
        assertEquals(RouteMode.TOR, engine.modeFlow.value)
        assertEquals(RouteState.OFF, engine.statusFlow.value.state)

        engine.ensureReconciledIfIdle(app)
        assertTrue(engine.awaitReady(5_000L))
        assertEquals(RouteState.RUNNING, engine.statusFlow.value.state)
        assertTrue(starts.get() >= 2)
        assertTrue(engine.wipeTorState(app))
    }

    @Test
    fun tipVerificationNotificationIdsNeverCollideWithSyncNotification() {
        val samples = listOf(
            "aa".repeat(32),
            "bb".repeat(32),
            "00".repeat(32),
            "ff".repeat(32),
            "12345678".repeat(8)
        )
        for (pub in samples) {
            val id = KyrnNotifier.verificationNotificationId("tip:$pub")
            assertTrue("ID $id outside verify range", id in 1_100_000..2_099_999)
            assertTrue(id != KyrnNotifier.SYNC_NOTIFICATION_ID)
        }
    }

    @Test
    fun relayDerivedTier0CannotEvictOwnerLocalTier0() {
        val now = 1_750_000_000L
        val queue = EnvelopeQueue(
            context = app,
            dbName = "b55_relay_evict.db",
            clockSec = { now },
            maxStoredEnvelopes = 1
        )
        try {
            val ownPrekey = LinkEnvelope.fromPqPrekeyJson("""{"id":"own"}""", "aa".repeat(32), now)
            assertTrue(queue.enqueueLocal(ownPrekey, now))
            val remoteResult = LinkEnvelope.fromKaspaResult(
                KaspaHandoffPacket.Result(txId = "33".repeat(32), accepted = true, detail = "ok"),
                now,
                targetPeerId = "peer_x"
            )!!
            assertEquals(
                EnqueueOutcome.REJECTED,
                queue.enqueueLocalResult(remoteResult, now, isLocal = false)
            )
            assertTrue(queue.containsId(ownPrekey.envId, now))
        } finally {
            assertTrue(queue.wipe())
        }
    }

    @Test
    fun envelopeQueuePrekeyLookupAndDeleteByIdHexWork() {
        val now = 1_750_000_000L
        val queue = EnvelopeQueue(
            context = app,
            dbName = "b55_prekey_del.db",
            clockSec = { now }
        )
        try {
            val author = "cc".repeat(32)
            val prekey = LinkEnvelope.fromPqPrekeyJson("""{"id":"pk1"}""", author, now)
            val session = queue.openStagingSession(now)
            session.stage(prekey, now)
            assertEquals(1, queue.flushSession(session, now).flushedCount)

            val lookedUp = queue.getPrekeyEnvelopeForAuthor(author, now)
            assertEquals(prekey.envIdHex, lookedUp?.envIdHex)
            assertTrue(queue.deleteByIdHex(prekey.envIdHex))
            assertFalse(queue.containsId(prekey.envId, now))
        } finally {
            assertTrue(queue.wipe())
        }
    }
}
