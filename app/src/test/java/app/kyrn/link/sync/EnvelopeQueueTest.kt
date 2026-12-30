package app.kyrn.link.sync

import android.database.sqlite.SQLiteDatabaseCorruptException
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config
import java.io.File
import java.util.UUID

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33], manifest = Config.NONE)
class EnvelopeQueueTest {
    private val t0 = 1_750_000_000L
    private val queues = ArrayList<EnvelopeQueue>()

    private fun newQueue(
        name: String = "q_${UUID.randomUUID().toString().take(8)}.db",
        maxEnvelopes: Int = 512,
        maxBytes: Long = 4L * 1024L * 1024L,
        maxGiftWrapsPerPeer: Int = 16
    ): EnvelopeQueue {
        var now = t0
        val q = EnvelopeQueue(
            context = RuntimeEnvironment.getApplication(),
            dbName = name,
            clockSec = { now },
            maxStoredEnvelopes = maxEnvelopes,
            maxStoredBytes = maxBytes,
            maxGiftWrapsPerPeer = maxGiftWrapsPerPeer
        )
        queues.add(q)
        return q
    }

    private fun env(
        type: UByte,
        priority: EnvelopePriority,
        seed: Int,
        size: Int = 64,
        expiresOffsetSec: Long = 3_600L,
        authorHex: String? = null
    ): StoredEnvelope {
        val body = ByteArray(size) { ((seed + it) and 0xFF).toByte() }
        return StoredEnvelope(
            envType = type,
            envId = LinkEnvelope.computeEnvelopeId(type, body),
            priority = priority,
            createdAtSec = t0,
            expiresAtSec = t0 + expiresOffsetSec,
            body = body,
            authorPubkeyHex = authorHex
        )
    }

    @After
    fun tearDown() {
        queues.forEach { it.wipe() }
        queues.clear()
    }

    @Test
    fun zeroDbWritesBeforeSingleBatchedFlush() {
        var highPriorityCalls = 0
        val q = newQueue().also { it.onHighPriorityEnqueued = { highPriorityCalls++ } }
        val session = q.openStagingSession(t0)

        val e1 = env(LinkEnvelope.ENV_NEARBY_POST_KIND1, EnvelopePriority.TIER_2, 1)
        val e2 = env(LinkEnvelope.ENV_GIFT_WRAP_1059, EnvelopePriority.TIER_1, 2)
        assertEquals(StageOutcome.STAGED, session.stage(e1, t0))
        assertEquals(StageOutcome.STAGED, session.stage(e2, t0))
        assertEquals(StageOutcome.DUPLICATE, session.stage(e2, t0))

        assertEquals(0, q.count(t0))
        assertEquals(0, highPriorityCalls)
        assertNull(q.getEnvelopeById(e1.envId, t0))

        val flushed = q.flushSession(session, t0)
        assertEquals(2, flushed.flushedCount)
        assertFalse(flushed.stale)
        assertEquals(2, q.count(t0))
        assertEquals(0, highPriorityCalls)
        assertNotNull(q.getEnvelopeById(e1.envId, t0))
        assertNotNull(q.getEnvelopeById(e2.envId, t0))
        val localDm = env(LinkEnvelope.ENV_GIFT_WRAP_1059, EnvelopePriority.TIER_1, 3)
        assertTrue(q.enqueueLocal(localDm, t0))
        assertEquals(1, highPriorityCalls)
    }

    @Test
    fun enforcesThreeTierEvictionAndAdmissionGuard() {
        val q = newQueue(maxEnvelopes = 3)
        val t0a = env(LinkEnvelope.ENV_KASPA_HANDOFF_OR_RECEIPT, EnvelopePriority.TIER_0, 10)
        val t1a = env(LinkEnvelope.ENV_GIFT_WRAP_1059, EnvelopePriority.TIER_1, 20)
        val t2a = env(LinkEnvelope.ENV_NEARBY_POST_KIND1, EnvelopePriority.TIER_2, 30)
        val t2b = env(LinkEnvelope.ENV_NEARBY_POST_KIND1, EnvelopePriority.TIER_2, 40)
        val t0b = env(LinkEnvelope.ENV_PQ_PREKEY_30078, EnvelopePriority.TIER_0, 50)
        val t0c = env(LinkEnvelope.ENV_PQ_PREKEY_30078, EnvelopePriority.TIER_0, 60)
        val t0d = env(LinkEnvelope.ENV_PQ_PREKEY_30078, EnvelopePriority.TIER_0, 70)

        assertTrue(q.enqueueLocal(t0a, t0))
        assertTrue(q.enqueueLocal(t1a, t0))
        assertTrue(q.enqueueLocal(t2a, t0))

        assertTrue(q.enqueueLocal(t2b, t0))
        assertFalse(q.containsId(t2a.envId, t0))
        assertTrue(q.containsId(t0a.envId, t0))
        assertTrue(q.containsId(t1a.envId, t0))
        assertTrue(q.containsId(t2b.envId, t0))

        assertTrue(q.enqueueLocal(t0b, t0))
        assertFalse(q.containsId(t2b.envId, t0))
        assertTrue(q.enqueueLocal(t0c, t0))
        assertFalse(q.containsId(t1a.envId, t0))

        assertFalse(q.enqueueLocal(env(LinkEnvelope.ENV_GIFT_WRAP_1059, EnvelopePriority.TIER_1, 91), t0))
        assertFalse(q.enqueueLocal(env(LinkEnvelope.ENV_NEARBY_POST_KIND1, EnvelopePriority.TIER_2, 92), t0))
        assertEquals(3, q.count(t0))

        assertTrue(q.enqueueLocal(t0d, t0))
        assertFalse(q.containsId(t0a.envId, t0))
        assertTrue(q.containsId(t0d.envId, t0))
    }

    @Test
    fun rejectedLowerTierDoesNotDeleteExistingRows() {
        val q = newQueue(maxEnvelopes = 10, maxBytes = 1_000L)
        val t0Big = env(LinkEnvelope.ENV_KASPA_HANDOFF_OR_RECEIPT, EnvelopePriority.TIER_0, 1, size = 800)
        val t2Small = env(LinkEnvelope.ENV_NEARBY_POST_KIND1, EnvelopePriority.TIER_2, 2, size = 150)
        val t2TooBig = env(LinkEnvelope.ENV_NEARBY_POST_KIND1, EnvelopePriority.TIER_2, 3, size = 300)

        assertTrue(q.enqueueLocal(t0Big, t0))
        assertTrue(q.enqueueLocal(t2Small, t0))
        assertFalse(q.enqueueLocal(t2TooBig, t0))
        assertTrue(q.containsId(t0Big.envId, t0))
        assertTrue(q.containsId(t2Small.envId, t0))
        assertEquals(2, q.count(t0))
    }

    @Test
    fun capsPostsPerAuthorAndGiftWrapsPerPeer() {
        val q = newQueue(maxGiftWrapsPerPeer = 2)
        val author = "aa".repeat(32)
        val s = q.openStagingSession(t0)
        for (i in 1..5) {
            val post = env(LinkEnvelope.ENV_NEARBY_POST_KIND1, EnvelopePriority.TIER_2, i, authorHex = author)
            assertEquals(StageOutcome.STAGED, s.stage(post, t0))
        }
        val sixth = env(LinkEnvelope.ENV_NEARBY_POST_KIND1, EnvelopePriority.TIER_2, 6, authorHex = author)
        assertEquals(StageOutcome.RATE_LIMITED, s.stage(sixth, t0))

        val g1 = env(LinkEnvelope.ENV_GIFT_WRAP_1059, EnvelopePriority.TIER_1, 101)
        val g2 = env(LinkEnvelope.ENV_GIFT_WRAP_1059, EnvelopePriority.TIER_1, 102)
        val g3 = env(LinkEnvelope.ENV_GIFT_WRAP_1059, EnvelopePriority.TIER_1, 103)
        assertEquals(StageOutcome.STAGED, s.stage(g1, t0))
        assertEquals(StageOutcome.STAGED, s.stage(g2, t0))
        assertEquals(StageOutcome.RATE_LIMITED, s.stage(g3, t0))
    }

    @Test
    fun atomicWipeBlocksPreWipeSessionFlush() {
        val name = "qw_${UUID.randomUUID().toString().take(8)}.db"
        val q = newQueue(name = name)
        val e1 = env(LinkEnvelope.ENV_KASPA_HANDOFF_OR_RECEIPT, EnvelopePriority.TIER_0, 1)
        assertTrue(q.enqueueLocal(e1, t0))
        val session = q.openStagingSession(t0)
        val e2 = env(LinkEnvelope.ENV_GIFT_WRAP_1059, EnvelopePriority.TIER_1, 2)
        assertEquals(StageOutcome.STAGED, session.stage(e2, t0))

        q.wipe()
        val flushed = q.flushSession(session, t0)
        assertTrue(flushed.stale)
        assertEquals(0, flushed.flushedCount)
        assertEquals(0, q.count(t0))
        val dbFile = RuntimeEnvironment.getApplication().getDatabasePath(name)
        assertFalse(dbFile.exists())
        assertFalse(File(dbFile.path + "-wal").exists())
        assertFalse(File(dbFile.path + "-shm").exists())
    }

    @Test
    fun failsClosedOnCorruptDbUntilExplicitWipe() {
        val name = "qc_${UUID.randomUUID().toString().take(8)}.db"
        val q = newQueue(name = name)
        val e1 = env(LinkEnvelope.ENV_GIFT_WRAP_1059, EnvelopePriority.TIER_1, 1)
        assertTrue(q.enqueueLocal(e1, t0))
        q.closeForTests()

        val dbFile = RuntimeEnvironment.getApplication().getDatabasePath(name)
        dbFile.writeBytes("not a sqlite database at all!".repeat(64).toByteArray(Charsets.UTF_8))

        try {
            q.touchForTests()
            fail("Expected SQLiteDatabaseCorruptException")
        } catch (_: SQLiteDatabaseCorruptException) {
        }
        assertTrue(q.isCorrupt())
        assertFalse(q.enqueueLocal(env(LinkEnvelope.ENV_GIFT_WRAP_1059, EnvelopePriority.TIER_1, 2), t0))

        q.wipe()
        assertFalse(q.isCorrupt())
        assertTrue(q.enqueueLocal(e1, t0))
        assertEquals(1, q.count(t0))
    }

    @Test
    fun markNoReGossipAndLocalTier2TriggerCallback() {
        var triggered = 0
        val name = "qnr_${UUID.randomUUID().toString().take(8)}.db"
        val q = newQueue(name = name).apply {
            onHighPriorityEnqueued = { triggered++ }
        }
        val localPost = env(LinkEnvelope.ENV_NEARBY_POST_KIND1, EnvelopePriority.TIER_2, 11)
        assertTrue(q.enqueueLocal(localPost, t0))
        assertEquals(1, triggered)
        assertEquals(1, q.listOfferedIds(10, t0).size)

        assertTrue(q.markNoReGossip(localPost.envIdHex))
        assertTrue(q.containsId(localPost.envId, t0))
        assertEquals(0, q.listOfferedIds(10, t0).size)

        val relayPost = env(LinkEnvelope.ENV_NEARBY_POST_KIND1, EnvelopePriority.TIER_2, 12)
        assertEquals(EnqueueOutcome.INSERTED, q.enqueueLocalResult(relayPost, t0, isLocal = false))
        assertEquals(1, triggered)
    }

    @Test
    fun rollingAuthorPostCapEvictsOldestPartitionsBoardAndIgnoresDownlinks() {
        val q = newQueue()
        val author = "bb".repeat(32)

        fun postEnv(
            seed: Int,
            createdAt: Long,
            isBoard: Boolean = false,
            noReGossip: Boolean = false,
            targetPeerId: String? = null
        ): StoredEnvelope {
            val body = ByteArray(64) { ((seed * 17 + it) and 0xFF).toByte() }
            return StoredEnvelope(
                envType = LinkEnvelope.ENV_NEARBY_POST_KIND1,
                envId = LinkEnvelope.computeEnvelopeId(LinkEnvelope.ENV_NEARBY_POST_KIND1, body),
                priority = EnvelopePriority.TIER_2,
                createdAtSec = createdAt,
                expiresAtSec = createdAt + 86_400L,
                body = body,
                authorPubkeyHex = author,
                isBoardPost = isBoard,
                noReGossip = noReGossip,
                targetPeerId = targetPeerId
            )
        }

        val nearbyPosts = (1..5).map { i -> postEnv(i, t0 + i * 10L, isBoard = false) }
        val boardPosts = (1..5).map { i -> postEnv(100 + i, t0 + i * 10L, isBoard = true) }
        val downlinkCache = postEnv(201, t0 + 10L, isBoard = false, noReGossip = true)
        val directedDownlink = postEnv(202, t0 + 10L, isBoard = false, targetPeerId = "peer1")

        nearbyPosts.forEach { assertTrue(q.enqueueLocal(it, t0 + 60L)) }
        boardPosts.forEach { assertTrue(q.enqueueLocal(it, t0 + 60L)) }
        assertEquals(EnqueueOutcome.INSERTED, q.enqueueLocalResult(downlinkCache, t0 + 60L, isLocal = false))
        assertEquals(EnqueueOutcome.INSERTED, q.enqueueLocalResult(directedDownlink, t0 + 60L, isLocal = false))
        assertEquals(12, q.count(t0 + 60L))

        val sixthNearby = postEnv(6, t0 + 70L, isBoard = false)
        assertTrue(q.enqueueLocal(sixthNearby, t0 + 70L))
        assertFalse(q.containsId(nearbyPosts[0].envId, t0 + 70L))
        assertTrue(q.containsId(sixthNearby.envId, t0 + 70L))
        assertTrue(q.containsId(boardPosts[0].envId, t0 + 70L))
        assertTrue(q.containsId(downlinkCache.envId, t0 + 70L))
        assertTrue(q.containsId(directedDownlink.envId, t0 + 70L))

        val staleRemote = postEnv(7, t0 + 15L, isBoard = false)
        val sStale = q.openStagingSession(t0 + 80L)
        assertEquals(StageOutcome.STAGED, sStale.stage(staleRemote, t0 + 80L))
        val staleFlush = q.flushSession(sStale, t0 + 80L)
        assertEquals(0, staleFlush.flushedCount)
        assertEquals(1, staleFlush.rejectedCount)
        assertTrue(q.containsId(nearbyPosts[1].envId, t0 + 80L))

        val newerRemote = postEnv(8, t0 + 80L, isBoard = false)
        val sNewer = q.openStagingSession(t0 + 80L)
        assertEquals(StageOutcome.STAGED, sNewer.stage(newerRemote, t0 + 80L))
        val newerFlush = q.flushSession(sNewer, t0 + 80L)
        assertEquals(1, newerFlush.flushedCount)
        assertFalse(q.containsId(nearbyPosts[1].envId, t0 + 80L))
        assertTrue(q.containsId(newerRemote.envId, t0 + 80L))

        val author2 = "cc".repeat(32)
        val sBurst = q.openStagingSession(t0 + 200L)
        val burstOld = (1..5).map { i ->
            val body = ByteArray(64) { idx ->
                when (idx) {
                    0 -> 0xEE.toByte()
                    1 -> i.toByte()
                    else -> ((idx * 13 + i) and 0xFF).toByte()
                }
            }
            StoredEnvelope(
                envType = LinkEnvelope.ENV_NEARBY_POST_KIND1,
                envId = LinkEnvelope.computeEnvelopeId(LinkEnvelope.ENV_NEARBY_POST_KIND1, body),
                priority = EnvelopePriority.TIER_2,
                createdAtSec = t0 + i * 5L,
                expiresAtSec = t0 + 86_400L,
                body = body,
                authorPubkeyHex = author2.uppercase(),
                targetPeerId = "   "
            )
        }
        burstOld.forEach { assertEquals(StageOutcome.STAGED, sBurst.stage(it, t0 + 200L)) }
        val burstNewest = StoredEnvelope(
            envType = LinkEnvelope.ENV_NEARBY_POST_KIND1,
            envId = LinkEnvelope.computeEnvelopeId(LinkEnvelope.ENV_NEARBY_POST_KIND1, ByteArray(64) { 0x5A }),
            priority = EnvelopePriority.TIER_2,
            createdAtSec = t0 + 180L,
            expiresAtSec = t0 + 86_400L,
            body = ByteArray(64) { 0x5A },
            authorPubkeyHex = author2,
            targetPeerId = ""
        )
        assertEquals(StageOutcome.STAGED, sBurst.stage(burstNewest, t0 + 200L))
        val burstFlush = q.flushSession(sBurst, t0 + 200L)
        assertEquals(5, burstFlush.flushedCount)
        assertTrue(q.containsId(burstNewest.envId, t0 + 200L))
        assertFalse(q.containsId(burstOld[0].envId, t0 + 200L))

        val qSmall = newQueue(maxEnvelopes = 3)
        val localPost1 = postEnv(401, t0 + 10L)
        val localPost2 = postEnv(402, t0 + 20L)
        val localPost3 = postEnv(403, t0 + 30L)
        assertTrue(qSmall.enqueueLocal(localPost1, t0 + 40L))
        assertTrue(qSmall.enqueueLocal(localPost2, t0 + 40L))
        assertTrue(qSmall.enqueueLocal(localPost3, t0 + 40L))
        val remoteDownlink = postEnv(404, t0 + 40L, noReGossip = true)
        assertEquals(EnqueueOutcome.REJECTED, qSmall.enqueueLocalResult(remoteDownlink, t0 + 40L, isLocal = false))
        assertTrue(qSmall.containsId(localPost1.envId, t0 + 40L))
        assertTrue(qSmall.containsId(localPost2.envId, t0 + 40L))
        assertTrue(qSmall.containsId(localPost3.envId, t0 + 40L))
    }

    @Test
    fun listOfferedIdsReservesFairTierQuotasSoTier1DmsNeverStarveTier2Posts() {
        val q = newQueue()
        val t0Envs = (1..10).map { i ->
            env(LinkEnvelope.ENV_KASPA_HANDOFF_OR_RECEIPT, EnvelopePriority.TIER_0, 1000 + i)
        }
        val t1Envs = (1..80).map { i ->
            env(LinkEnvelope.ENV_GIFT_WRAP_1059, EnvelopePriority.TIER_1, 2000 + i)
        }
        val t2Envs = (1..4).map { i ->
            env(LinkEnvelope.ENV_NEARBY_POST_KIND1, EnvelopePriority.TIER_2, 3000 + i, authorHex = "dd".repeat(32))
        }
        t0Envs.forEach { assertTrue(q.enqueueLocal(it, t0)) }
        t1Envs.forEach { assertTrue(q.enqueueLocal(it, t0)) }
        t2Envs.forEach { assertTrue(q.enqueueLocal(it, t0)) }

        val offered = q.listOfferedIds(LinkFrameCodec.MAX_ID_COUNT, t0)
        assertEquals(LinkFrameCodec.MAX_ID_COUNT, offered.size)
        val offeredHex = offered.mapTo(HashSet()) { it.joinToString("") { b -> "%02x".format(b) } }

        t2Envs.forEach { post ->
            assertTrue("Tier 2 feed post must never be starved from HAVE", post.envIdHex in offeredHex)
        }
        t0Envs.forEach { item ->
            assertTrue(item.envIdHex in offeredHex)
        }
        assertTrue(t1Envs.last().envIdHex in offeredHex)
    }
}
