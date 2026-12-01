package com.bitchat.android.feed

import android.content.Context
import com.bitchat.android.identity.SecureIdentityStateManager
import com.bitchat.android.net.TorMode
import com.bitchat.android.net.TorPreferenceManager
import com.bitchat.android.nostr.NostrCrypto
import com.bitchat.android.nostr.NostrEvent
import com.bitchat.android.nostr.NostrKind
import com.bitchat.android.nostr.NostrRelayManager
import com.bitchat.android.nostr.RelayHealth
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.test.advanceTimeBy
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Before
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.RuntimeEnvironment
import org.robolectric.annotation.Config

@OptIn(ExperimentalCoroutinesApi::class)
@RunWith(RobolectricTestRunner::class)
@Config(sdk = [33])
class FeedRelaySelectionTest {

    private lateinit var context: Context
    private lateinit var db: FeedDatabase

    @Before
    fun setUp() {
        context = RuntimeEnvironment.getApplication()
        TorPreferenceManager.set(context, TorMode.OFF)
        FeedNetwork.offlineForTests = true
        RelayHealth.shared.resetForTests()
        context.getSharedPreferences(
            RelayHealth.SharedPreferencesRelayHealthStore.PREFS_NAME,
            Context.MODE_PRIVATE
        ).edit().clear().commit()
        FeedAccount.secureProvider = { ctx ->
            SecureIdentityStateManager(
                ctx.getSharedPreferences("test_relay_selection_prefs", Context.MODE_PRIVATE),
                testOnly = true
            )
        }
        context.getSharedPreferences("test_relay_selection_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        FeedAccount.resetForTests()
        db = FeedDatabase.getInstance(context)
        db.wipeAll()
        FeedNetwork.wipe(context)
    }

    @After
    fun tearDown() = runBlocking {
        RelayHealth.shared.resetForTests()
        context.getSharedPreferences(
            RelayHealth.SharedPreferencesRelayHealthStore.PREFS_NAME,
            Context.MODE_PRIVATE
        ).edit().clear().commit()
        FeedNetwork.wipe(context)
        FeedAccount.wipe(context)
        FeedAccount.resetForTests()
        context.getSharedPreferences("test_relay_selection_prefs", Context.MODE_PRIVATE).edit().clear().commit()
        FeedAccount.secureProvider = null
        FeedNetwork.offlineForTests = false
        db.wipeAll()
    }

    @Test
    fun `feed reads and own publishes use all six on cold start then best four plus nip65`() {
        val pool = NostrRelayManager.defaultRelays()
        assertEquals(6, pool.size)

        val (myPriv, myPub) = NostrCrypto.generateKeyPair()
        val (followPriv, followPub) = NostrCrypto.generateKeyPair()
        assertTrue(FeedAccount.importKey(context, FeedKeys.parsePrivateKey(myPriv) as FeedKeys.ParseResult.Ok))
        db.addFollow(followPub)

        val ownRl = NostrEvent.createRelayList(
            entries = listOf(
                "wss://my-write.example" to "write",
                "wss://my-read.example" to "read"
            ),
            publicKeyHex = myPub,
            privateKeyHex = myPriv,
            createdAt = 1_700_000_100
        )
        val followRl = NostrEvent.createRelayList(
            entries = listOf(
                "wss://follow-outbox.example" to "write",
                pool[5] to "write" // will be dropped out below
            ),
            publicKeyHex = followPub,
            privateKeyHex = followPriv,
            createdAt = 1_700_000_100
        )
        db.putRelayListIfNewer(ownRl)
        db.putRelayListIfNewer(followRl)

        // Cold start: all 6 pool relays are used for both reads and publishes
        val coldRead = FeedNetwork.feedReadRelays(context)
        assertTrue(coldRead.containsAll(pool))
        assertTrue("wss://follow-outbox.example" in coldRead)

        val coldPublish = FeedNetwork.ownPublishRelays(context, NostrKind.TEXT_NOTE)
        assertTrue(coldPublish.containsAll(pool))
        assertTrue("wss://my-write.example" in coldPublish)
        assertFalse("wss://my-read.example" in coldPublish)

        // Score all 6 relays: pool[4, 1, 2, 3] are the fastest 4, pool[5] fails 3 times and drops out
        val scoresMs = mapOf(
            pool[0] to 1_500L,
            pool[1] to 200L,
            pool[2] to 300L,
            pool[3] to 400L,
            pool[4] to 100L
        )
        scoresMs.forEach { (url, ms) ->
            RelayHealth.shared.recordResult(url, RelayHealth.ProbeResult.Success(ms), RelayHealth.Route.DIRECT, 1_000L)
        }
        repeat(3) { step ->
            RelayHealth.shared.recordResult(pool[5], RelayHealth.ProbeResult.Failure, RelayHealth.Route.DIRECT, 1_000L + step * 400_000L)
        }

        val expectedBest4 = listOf(pool[4], pool[1], pool[2], pool[3])

        // Reads: best 4 pool relays + follows' NIP-65 write relays, never dropped-out pool[5]
        val warmRead = FeedNetwork.feedReadRelays(context)
        assertEquals(expectedBest4, warmRead.take(4))
        assertTrue("wss://follow-outbox.example" in warmRead)
        assertFalse(pool[0] in warmRead)
        assertFalse(pool[5] in warmRead)

        // Own posts: best 4 pool relays + own NIP-65 write relays (not read-only)
        val warmPublish = FeedNetwork.ownPublishRelays(context, NostrKind.TEXT_NOTE)
        assertEquals(expectedBest4 + "wss://my-write.example", warmPublish)
        assertFalse("wss://my-read.example" in warmPublish)

        // Kind 0 profile publish also adds directory relay purplepag.es
        val warmProfilePublish = FeedNetwork.ownPublishRelays(context, NostrKind.METADATA)
        assertEquals(expectedBest4 + listOf("wss://my-write.example", "wss://purplepag.es"), warmProfilePublish)
    }

    @Test
    fun `relay manager latency ranking orders higher health scores first and dropped relays last`() {
        val pool = NostrRelayManager.defaultRelays()
        RelayHealth.shared.recordResult(pool[0], RelayHealth.ProbeResult.Success(900L), RelayHealth.Route.DIRECT, 1_000L)
        RelayHealth.shared.recordResult(pool[1], RelayHealth.ProbeResult.Success(150L), RelayHealth.Route.DIRECT, 1_000L)
        repeat(3) { step ->
            RelayHealth.shared.recordResult(pool[2], RelayHealth.ProbeResult.Failure, RelayHealth.Route.DIRECT, 1_000L + step * 400_000L)
        }

        val ranked = NostrRelayManager.getInstance(context).rankRelaysByLatency(
            listOf(pool[2], pool[0], "wss://unscored-follow.example", pool[1])
        )
        assertEquals(
            listOf(pool[1], pool[0], "wss://unscored-follow.example", pool[2]),
            ranked
        )
    }

    @Test
    fun `read finishes as soon as two distinct relays send EOSE before timeout`() = runTest {
        val tracker = FeedNetwork.ReadDoneTracker(FeedNetwork.readQuorumFor(listOf("wss://a.example", "wss://b.example", "wss://c.example")))
        val waiter = async { tracker.awaitDone(FeedNetwork.READ_DONE_TIMEOUT_MS) }

        launch {
            delay(200L)
            tracker.onEose("wss://a.example/")
            // Duplicate EOSE from the same relay must not satisfy the 2-relay quorum
            delay(100L)
            tracker.onEose("wss://a.example")
            delay(150L)
            tracker.onEose("wss://b.example")
        }

        advanceTimeBy(350L)
        runCurrent()
        assertFalse("duplicate EOSE from one relay must not finish read early", waiter.isCompleted)

        advanceTimeBy(100L)
        runCurrent()
        assertTrue(waiter.isCompleted)
        assertTrue(waiter.await())
        assertEquals(450L, testScheduler.currentTime)
        assertEquals(2, tracker.eoseCount())
    }

    @Test
    fun `read does not wait past two and a half seconds for slow relays`() = runTest {
        val tracker = FeedNetwork.ReadDoneTracker(FeedNetwork.READ_EOSE_QUORUM)
        val waiter = async { tracker.awaitDone(FeedNetwork.READ_DONE_TIMEOUT_MS) }

        launch {
            delay(300L)
            tracker.onEose("wss://fast.example")
        }

        advanceTimeBy(2_499L)
        runCurrent()
        assertFalse(waiter.isCompleted)

        advanceTimeBy(1L)
        runCurrent()
        assertTrue(waiter.isCompleted)
        assertFalse("timed out waiting for second relay", waiter.await())
        assertEquals(FeedNetwork.READ_DONE_TIMEOUT_MS, testScheduler.currentTime)
        assertEquals(1, tracker.eoseCount())
    }

    @Test
    fun `read quorum adapts cleanly for single or empty target lists`() = runTest {
        assertEquals(0, FeedNetwork.readQuorumFor(emptyList()))
        assertEquals(1, FeedNetwork.readQuorumFor(listOf("wss://only.example")))
        assertEquals(2, FeedNetwork.readQuorumFor(listOf("wss://a.example", "wss://b.example", "wss://c.example")))

        val emptyTracker = FeedNetwork.ReadDoneTracker(FeedNetwork.readQuorumFor(emptyList()))
        assertTrue(emptyTracker.awaitDone())
        assertEquals(0L, testScheduler.currentTime)

        val singleTracker = FeedNetwork.ReadDoneTracker(FeedNetwork.readQuorumFor(listOf("wss://only.example")))
        val singleWaiter = async { singleTracker.awaitDone() }
        launch {
            delay(120L)
            singleTracker.onEose("wss://only.example")
        }
        advanceTimeBy(120L)
        runCurrent()
        assertTrue(singleWaiter.await())
        assertEquals(120L, testScheduler.currentTime)
    }

    @Test
    fun `shared preferences store restores direct and tor scores on next app start`() {
        val pool = NostrRelayManager.defaultRelays()
        val store = RelayHealth.SharedPreferencesRelayHealthStore(context)

        // First session: score all 6 pool relays on direct and record a Tor score separately
        RelayHealth.shared.ensureLoaded(context)
        val latencies = listOf(1_200L, 900L, 150L, 250L, 1_500L, 180L)
        pool.forEachIndexed { idx, url ->
            RelayHealth.shared.recordResult(url, RelayHealth.ProbeResult.Success(latencies[idx]), RelayHealth.Route.DIRECT, 2_000_000L)
        }
        RelayHealth.shared.recordResult(pool[0], RelayHealth.ProbeResult.Success(1_100L), RelayHealth.Route.TOR, 2_000_000L)

        // Simulate app restart by resetting in-memory singleton without clearing SharedPreferences
        RelayHealth.shared.resetForTests()

        // Next start immediately uses persisted top 4 instead of cold-start all 6
        val expectedBest4 = listOf(pool[2], pool[5], pool[3], pool[1])
        assertEquals(expectedBest4, FeedNetwork.feedReadRelays(context))
        assertEquals(expectedBest4, FeedNetwork.ownPublishRelays(context, NostrKind.TEXT_NOTE))

        // Tor score persisted independently in the same SharedPreferences
        val loadedTor = store.load(RelayHealth.Route.TOR)
        assertEquals(1, loadedTor.size)
        assertEquals(1_100.0, loadedTor[pool[0]]!!.smoothedLatencyMs!!, 1e-6)
    }

    @Test
    fun `publishRelaysForAuthor fans out metadata and notes across healthy pool while excluding dropped relays`() {
        val pool = NostrRelayManager.defaultRelays()
        val (_, pub) = NostrCrypto.generateKeyPair()
        val latencies = listOf(1_500L, 200L, 300L, 400L, 100L)
        latencies.forEachIndexed { idx, ms ->
            RelayHealth.shared.recordResult(pool[idx], RelayHealth.ProbeResult.Success(ms), RelayHealth.Route.DIRECT, 1_000L)
        }
        repeat(3) { step ->
            RelayHealth.shared.recordResult(pool[5], RelayHealth.ProbeResult.Failure, RelayHealth.Route.DIRECT, 1_000L + step * 400_000L)
        }

        val profileTargets = FeedNetwork.publishRelaysForAuthor(context, pub, NostrKind.METADATA)
        val noteTargets = FeedNetwork.publishRelaysForAuthor(context, pub, NostrKind.TEXT_NOTE)
        val reactionTargets = FeedNetwork.publishRelaysForAuthor(context, pub, NostrKind.REACTION)

        // All 5 non-dropped-out pool relays receive kind-0 and kind-1 publishes (plus purplepag.es for kind-0)
        for (i in 0..4) {
            assertTrue("kind-0 missing healthy pool[$i]", pool[i] in profileTargets)
            assertTrue("kind-1 missing healthy pool[$i]", pool[i] in noteTargets)
        }
        assertTrue("wss://purplepag.es" in profileTargets)
        assertFalse("dropped relay excluded from kind-0", pool[5] in profileTargets)
        assertFalse("dropped relay excluded from kind-1", pool[5] in noteTargets)

        // Other kinds (e.g. reactions) still use top-4 pool relays
        assertEquals(4, reactionTargets.size)
    }

    @Test
    fun `feedPullSinceTimestamp applies six hour lookback and clamps to zero`() {
        assertEquals(0L, FeedNetwork.feedPullSinceTimestamp(context))

        val (priv, pub) = NostrCrypto.generateKeyPair()
        val note = NostrEvent(
            pubkey = pub,
            createdAt = 1_750_000_000,
            kind = NostrKind.TEXT_NOTE,
            tags = emptyList(),
            content = "recent offline post"
        ).sign(priv)
        db.putPost(
            FeedPost(
                id = note.id,
                pubkey = note.pubkey,
                createdAt = note.createdAt,
                text = note.content
            ),
            note
        )
        assertEquals(1_750_000_000L - 6L * 3600L, FeedNetwork.feedPullSinceTimestamp(context))
    }
}
