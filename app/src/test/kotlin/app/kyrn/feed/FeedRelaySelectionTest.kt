package app.kyrn.feed

import android.content.Context
import app.kyrn.net.RouteController
import app.kyrn.net.RouteMode
import app.kyrn.nostr.NostrKeyCrypto
import app.kyrn.nostr.NostrEvent
import app.kyrn.nostr.NostrKind
import app.kyrn.nostr.RelayPool
import app.kyrn.nostr.RelayHealth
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
        RouteController.setMode(context, RouteMode.DIRECT)
        FeedNetwork.offlineForTests = true
        RelayHealth.shared.resetForTests()
        context.getSharedPreferences(
            RelayHealth.SharedPreferencesRelayHealthStore.PREFS_NAME,
            Context.MODE_PRIVATE
        ).edit().clear().commit()
        FeedAccount.useInMemoryVaultsForTests(context)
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
        FeedAccount.accountVaultProvider = null
        FeedAccount.walletVaultProvider = null
        FeedNetwork.offlineForTests = false
        db.wipeAll()
    }

    @Test
    fun `feed reads and own publishes use all six on cold start then best four plus nip65`() {
        val pool = RelayPool.defaultRelays()
        assertEquals(6, pool.size)

        val (myPriv, myPub) = NostrKeyCrypto.generateKeyPair()
        val (followPriv, followPub) = NostrKeyCrypto.generateKeyPair()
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
                pool[5] to "write"
            ),
            publicKeyHex = followPub,
            privateKeyHex = followPriv,
            createdAt = 1_700_000_100
        )
        db.putRelayListIfNewer(ownRl)
        db.putRelayListIfNewer(followRl)

        val coldRead = FeedNetwork.feedReadRelays(context)
        assertTrue(coldRead.containsAll(pool))
        assertTrue("wss://follow-outbox.example" in coldRead)

        val coldPublish = FeedNetwork.ownPublishRelays(context, NostrKind.TEXT_NOTE)
        assertTrue(coldPublish.containsAll(pool))
        assertTrue("wss://my-write.example" in coldPublish)
        assertFalse("wss://my-read.example" in coldPublish)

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

        val warmRead = FeedNetwork.feedReadRelays(context)
        assertEquals(expectedBest4, warmRead.take(4))
        assertTrue("wss://follow-outbox.example" in warmRead)
        assertFalse(pool[0] in warmRead)
        assertFalse(pool[5] in warmRead)

        val warmPublish = FeedNetwork.ownPublishRelays(context, NostrKind.TEXT_NOTE)
        assertEquals(expectedBest4 + "wss://my-write.example", warmPublish)
        assertFalse("wss://my-read.example" in warmPublish)

        val warmProfilePublish = FeedNetwork.ownPublishRelays(context, NostrKind.METADATA)
        assertEquals(expectedBest4 + listOf("wss://my-write.example", "wss://purplepag.es"), warmProfilePublish)
    }

    @Test
    fun `relay manager latency ranking orders higher health scores first and dropped relays last`() {
        val pool = RelayPool.defaultRelays()
        RelayHealth.shared.recordResult(pool[0], RelayHealth.ProbeResult.Success(900L), RelayHealth.Route.DIRECT, 1_000L)
        RelayHealth.shared.recordResult(pool[1], RelayHealth.ProbeResult.Success(150L), RelayHealth.Route.DIRECT, 1_000L)
        repeat(3) { step ->
            RelayHealth.shared.recordResult(pool[2], RelayHealth.ProbeResult.Failure, RelayHealth.Route.DIRECT, 1_000L + step * 400_000L)
        }

        val ranked = RelayPool.getInstance(context).rankRelaysByLatency(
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
        val pool = RelayPool.defaultRelays()
        val store = RelayHealth.SharedPreferencesRelayHealthStore(context)

        RelayHealth.shared.ensureLoaded(context)
        val latencies = listOf(1_200L, 900L, 150L, 250L, 1_500L, 180L)
        pool.forEachIndexed { idx, url ->
            RelayHealth.shared.recordResult(url, RelayHealth.ProbeResult.Success(latencies[idx]), RelayHealth.Route.DIRECT, 2_000_000L)
        }
        RelayHealth.shared.recordResult(pool[0], RelayHealth.ProbeResult.Success(1_100L), RelayHealth.Route.TOR, 2_000_000L)

        RelayHealth.shared.resetForTests()

        val expectedBest4 = listOf(pool[2], pool[5], pool[3], pool[1])
        assertEquals(expectedBest4, FeedNetwork.feedReadRelays(context))
        assertEquals(expectedBest4, FeedNetwork.ownPublishRelays(context, NostrKind.TEXT_NOTE))

        val loadedTor = store.load(RelayHealth.Route.TOR)
        assertEquals(1, loadedTor.size)
        assertEquals(1_100.0, loadedTor[pool[0]]!!.smoothedLatencyMs!!, 1e-6)
    }

    @Test
    fun `publishRelaysForAuthor fans out metadata and notes across healthy pool while excluding dropped relays`() {
        val pool = RelayPool.defaultRelays()
        val (_, pub) = NostrKeyCrypto.generateKeyPair()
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

        for (i in 0..4) {
            assertTrue("kind-0 missing healthy pool[$i]", pool[i] in profileTargets)
            assertTrue("kind-1 missing healthy pool[$i]", pool[i] in noteTargets)
        }
        assertTrue("wss://purplepag.es" in profileTargets)
        assertFalse("dropped relay excluded from kind-0", pool[5] in profileTargets)
        assertFalse("dropped relay excluded from kind-1", pool[5] in noteTargets)

        assertEquals(4, reactionTargets.size)
    }

    @Test
    fun `feedPullSinceTimestamp applies six hour lookback and clamps to zero`() {
        assertEquals(0L, FeedNetwork.feedPullSinceTimestamp(context))

        val (priv, pub) = NostrKeyCrypto.generateKeyPair()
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

    @Test
    fun `read tracker waits for author write relays even after pool relays send EOSE`() = runTest {
        val tracker = FeedNetwork.ReadDoneTracker(
            eoseQuorum = 2,
            requiredRelays = listOf("wss://relay.primal.net/", "wss://relay.snort.social/"),
            minRequiredEose = 2
        )
        val waiter = async { tracker.awaitDone(FeedNetwork.READ_DONE_TIMEOUT_MS) }

        launch {
            delay(50L)
            tracker.onEose("wss://relay.kyrn.app")
            delay(50L)
            tracker.onEose("wss://relay.damus.io")
            delay(100L)
            tracker.onEose("wss://nos.lol")
            delay(200L)
            tracker.onEose("wss://relay.primal.net")
            delay(150L)
            tracker.onEose("wss://relay.snort.social")
        }

        advanceTimeBy(399L)
        runCurrent()
        assertFalse("pool EOSEs must not cut off author write relays", waiter.isCompleted)

        advanceTimeBy(1L)
        runCurrent()
        assertFalse("must wait for second required author write relay", waiter.isCompleted)

        advanceTimeBy(150L)
        runCurrent()
        assertTrue(waiter.isCompleted)
        assertTrue(waiter.await())
        assertEquals(550L, testScheduler.currentTime)
    }

    @Test
    fun `own posts survive global 400-post cache eviction`() {
        assertTrue(FeedAccount.createNew(context))
        val ownPub = FeedAccount.state.value.publicKeyHex!!
        val (_, otherPub) = NostrKeyCrypto.generateKeyPair()

        val ownNote = NostrEvent(
            id = "a".repeat(64),
            pubkey = ownPub,
            createdAt = 1_700_000_000,
            kind = NostrKind.TEXT_NOTE,
            tags = emptyList(),
            content = "my own pinned release announcement",
            sig = "0".repeat(128)
        )
        db.putPost(
            FeedPost(
                id = ownNote.id,
                pubkey = ownPub,
                createdAt = ownNote.createdAt,
                text = ownNote.content
            ),
            ownNote
        )

        for (i in 1..405) {
            val id = i.toString(16).padStart(64, 'b')
            val note = NostrEvent(
                id = id,
                pubkey = otherPub,
                createdAt = 1_750_000_000 + i,
                kind = NostrKind.TEXT_NOTE,
                tags = emptyList(),
                content = "other post $i",
                sig = "0".repeat(128)
            )
            db.putPost(
                FeedPost(
                    id = note.id,
                    pubkey = otherPub,
                    createdAt = note.createdAt,
                    text = note.content
                ),
                note
            )
        }

        val ownPosts = db.getPostsByAuthor(ownPub)
        assertTrue("own post must survive global cache pruning", ownPosts.any { it.id == ownNote.id })
        val otherPosts = db.getPostsByAuthor(otherPub, limit = 500)
        assertTrue("global cache pruning should cap other posts around 400", otherPosts.size <= 400)
    }
}
