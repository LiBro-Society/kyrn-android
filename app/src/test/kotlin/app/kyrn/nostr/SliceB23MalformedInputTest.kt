package app.kyrn.nostr

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.Random

class SliceB23MalformedInputTest {
    companion object {
        private const val FUZZ_SEED = 0x4B59524E_B203L
    }

    @Test
    fun parseRelayResponse_fixedSeedMalformedFrames_rejectCleanlyWithoutCrash() {
        val rng = Random(FUZZ_SEED)
        val sender = NostrIdentity.generate()
        val validEvent = sender.signEvent(
            NostrEvent(
                pubkey = sender.publicKeyHex,
                createdAt = 1_750_000_000,
                kind = NostrKind.TEXT_NOTE,
                tags = listOf(listOf("t", "kyrn")),
                content = "hello relay"
            )
        )
        val validFrames = listOf(
            """["EVENT","sub-1",${validEvent.toJsonString()}]""",
            """["OK","${validEvent.id}",true,""]""",
            """["EOSE","sub-1"]""",
            """["CLOSED","sub-1","rate-limited"]""",
            """["NOTICE","hello"]"""
        )

        validFrames.forEach { frame ->
            assertNotNull("Expected valid frame to parse: $frame", RelayPool.parseRelayResponse(frame))
        }

        validFrames.forEach { frame ->
            for (cut in 0 until frame.length step maxOf(1, frame.length / 25)) {
                val truncated = frame.substring(0, cut)
                assertNull("Truncated frame ($cut) must be rejected", RelayPool.parseRelayResponse(truncated))
            }
        }

        repeat(400) { idx ->
            val mutated = when (idx % 4) {
                0 -> {
                    val len = rng.nextInt(512)
                    buildString(len) {
                        repeat(len) { append((rng.nextInt(127 - 1) + 1).toChar()) }
                    }
                }
                1 -> {
                    val base = validFrames[rng.nextInt(validFrames.size)].toCharArray()
                    val pos = rng.nextInt(base.size)
                    base[pos] = (rng.nextInt(94) + 33).toChar()
                    String(base)
                }
                2 -> {
                    val depth = 50 + rng.nextInt(200)
                    "[".repeat(depth) + "]".repeat(depth)
                }
                else -> {
                    val base = validFrames[rng.nextInt(validFrames.size)]
                    base + " trailing"
                }
            }
            val parsed = RelayPool.parseRelayResponse(mutated)
            if (idx % 4 == 2 || idx % 4 == 3) {
                assertNull("Deep nesting / trailing token must be rejected", parsed)
            }
        }

        val oversized = """["NOTICE","${"a".repeat(RelayPool.MAX_RELAY_FRAME_CHARS)}"]"""
        assertNull(RelayPool.parseRelayResponse(oversized))

        val longSubId = "s".repeat(RelayPool.MAX_SUB_ID_LEN + 1)
        assertNull(RelayPool.parseRelayResponse("""["EOSE","$longSubId"]"""))
        assertNull(RelayPool.parseRelayResponse("""["EOSE",""]"""))
        assertNull(RelayPool.parseRelayResponse("""["EOSE","bad sub"]"""))
        assertNull(RelayPool.parseRelayResponse("""["CLOSED","bad\u0007sub","msg"]"""))
        assertNull(RelayPool.parseRelayResponse("""["EVENT","$longSubId",${validEvent.toJsonString()}]"""))
        assertNull(RelayPool.parseRelayResponse("""["OK","not-hex-64",true,""]"""))
        assertNull(RelayPool.parseRelayResponse("""["UNKNOWN_TYPE","x"]"""))
    }

    @Test
    fun reconnectBackoff_followsScheduleJitterAndAttemptCap() {
        val noJitter = ReconnectBackoff(jitterFraction = 0.20, randomDouble = { 0.5 })
        assertEquals(1_000L, noJitter.nextDelayMs(0))
        assertEquals(2_000L, noJitter.nextDelayMs(1))
        assertEquals(5_000L, noJitter.nextDelayMs(2))
        assertEquals(15_000L, noJitter.nextDelayMs(3))
        assertEquals(30_000L, noJitter.nextDelayMs(4))
        assertEquals(60_000L, noJitter.nextDelayMs(5))
        assertEquals(60_000L, noJitter.nextDelayMs(99))

        val minJitter = ReconnectBackoff(jitterFraction = 0.20, randomDouble = { 0.0 })
        val maxJitter = ReconnectBackoff(jitterFraction = 0.20, randomDouble = { 1.0 })
        assertEquals(800L, minJitter.nextDelayMs(0))
        assertEquals(1_200L, maxJitter.nextDelayMs(0))
        assertEquals(48_000L, minJitter.nextDelayMs(5))
        assertEquals(72_000L, maxJitter.nextDelayMs(5))

        assertTrue(noJitter.shouldRetry(0))
        assertTrue(noJitter.shouldRetry(ReconnectBackoff.MAX_RECONNECT_ATTEMPTS - 1))
        assertFalse(noJitter.shouldRetry(ReconnectBackoff.MAX_RECONNECT_ATTEMPTS))
        assertFalse(noJitter.shouldRetry(-1))
    }

    @Test
    fun eventDedupRing_boundsCapacityAndEvictsOldest() {
        val ring = EventDedupRing(capacity = 3)
        assertFalse(ring.record(""))
        assertTrue(ring.record("a"))
        assertFalse(ring.record("a"))
        assertTrue(ring.record("b"))
        assertTrue(ring.record("c"))
        assertEquals(3, ring.size())

        assertTrue(ring.record("d"))
        assertEquals(3, ring.size())
        assertFalse(ring.contains("a"))
        assertTrue(ring.contains("b"))
        assertTrue(ring.contains("d"))

        ring.clear()
        assertEquals(0, ring.size())
    }

    @Test
    fun verifiedEventGate_forgedCopyNeverPoisonsGenuineEvent() {
        val sender = NostrIdentity.generate()
        val genuine = sender.signEvent(
            NostrEvent(
                pubkey = sender.publicKeyHex,
                createdAt = 1_750_000_000,
                kind = NostrKind.TEXT_NOTE,
                tags = emptyList(),
                content = "real note"
            )
        )
        val forged = genuine.copy(sig = "00".repeat(64))

        val gate = VerifiedEventGate(capacity = 100)
        assertFalse("Forged event must be rejected", gate.admit(forged))
        assertTrue("Genuine event with same id must still be admitted", gate.admit(genuine))
        assertFalse("Duplicate genuine event must be dropped", gate.admit(genuine))
    }

    @Test
    fun pendingPublishQueue_boundsSizeExpiresTtlAndDrainsPerRelay() {
        var now = 1_000L
        val queue = PendingPublishQueue(maxEntries = 3, ttlMs = 5_000L, nowMs = { now })
        fun dummy(id: String) = NostrEvent(
            id = id,
            pubkey = "11".repeat(32),
            createdAt = 1,
            kind = 1,
            tags = emptyList(),
            content = id,
            sig = "22".repeat(64)
        )

        queue.enqueue(dummy("e1"), setOf("wss://a.example", "wss://b.example"))
        queue.enqueue(dummy("e2"), setOf("wss://a.example"))
        queue.enqueue(dummy("e3"), setOf("wss://b.example"))
        queue.enqueue(dummy("e4"), setOf("wss://b.example"))
        assertEquals(3, queue.size())

        val drainedA = queue.drainForRelay("wss://a.example")
        assertEquals(listOf("e2"), drainedA.map { it.id })
        assertEquals(2, queue.size())

        now += 6_000L
        assertEquals(0, queue.drainForRelay("wss://b.example").size)
        assertEquals(0, queue.size())
    }

    @Test
    fun gateP_ownRelaysOnlySubscription_neverTargetsThirdPartyContactRelay() {
        val pool = RelayPool()
        val thirdPartyRelay = "wss://stranger-inbox.example"
        val ownPoolRelay = RelayPool.defaultRelays().first()
        val ownForeignRelay = "wss://my-other-client.example"

        pool.connectToRelays(listOf(thirdPartyRelay))
        pool.registerOwnExtraInboxRelays(listOf(ownForeignRelay))

        val filter = NostrFilter.giftWrapsFor("aa".repeat(32), since = 0L)
        val subId = pool.subscribe(
            filter = filter,
            id = "dm-inbox-gate-p-test",
            handler = {},
            owner = RelayPool.OWNER_BACKGROUND,
            observeOnly = true,
            ownRelaysOnly = true
        )

        assertTrue("Own pool relay must be eligible", pool.isEligibleForSubscription(ownPoolRelay, subId))
        assertTrue("Own registered kind-10050 extra relay must be eligible", pool.isEligibleForSubscription(ownForeignRelay, subId))
        assertFalse(
            "Gate P: third-party contact relay must NEVER receive own kind-1059 subscription",
            pool.isEligibleForSubscription(thirdPartyRelay, subId)
        )

        pool.clearAllOnPanic()
    }

    @Test
    fun pqUnwrapBatcher_enforcesQueueCapFailClosed() = runBlocking {
        val gate = CompletableDeferred<Unit>()
        val entered = CompletableDeferred<Unit>()
        val sk = PqKeys.privateKeyFromSeed64(ByteArray(64) { (it + 7).toByte() })

        val batcher = PqUnwrapBatcher(
            keyScope = { block ->
                entered.complete(Unit)
                runBlocking { gate.await() }
                block(sk)
                true
            },
            dispatcher = Dispatchers.IO,
            batchMax = 1,
            maxPending = 2
        )

        val first = async { batcher.withKey { "ok-1" } }
        entered.await()

        val second = async { batcher.withKey { "ok-2" } }
        val third = async { batcher.withKey { "ok-3" } }
        kotlinx.coroutines.delay(50)

        val overflow = batcher.withKey { "should-drop" }
        assertNull("Overflow pq1 unwrap must fail closed with null", overflow)

        gate.complete(Unit)
        assertEquals("ok-1", first.await())
        assertEquals("ok-2", second.await())
        assertEquals("ok-3", third.await())
    }

    @Test
    fun dmRecipientKind_remainsCleanAfterRemovingNostrEmbeddedBitChat() {
        val now = 10_000L
        val unknown = DmRecipientResolver.resolve(null, false, false, DmInboxLookup.None, now)
        assertEquals(DmRecipientKind.UNKNOWN, unknown.kind)

        val nip17 = DmRecipientResolver.resolve(
            cached = null,
            hasValidPrekey = false,
            isAppContact = false,
            lookup = DmInboxLookup.Found(listOf("wss://relay.primal.net")),
            nowMs = now
        )
        assertEquals(DmRecipientKind.NIP17, nip17.kind)

        val pq = DmRecipientResolver.resolve(
            cached = nip17,
            hasValidPrekey = true,
            isAppContact = false,
            lookup = null,
            nowMs = now
        )
        assertEquals(DmRecipientKind.APP_PQ, pq.kind)
        val stillPq = DmRecipientResolver.resolve(
            cached = pq,
            hasValidPrekey = false,
            isAppContact = false,
            lookup = DmInboxLookup.None,
            nowMs = now + DmRecipientResolver.CACHE_TTL_MS + 1
        )
        assertEquals(DmRecipientKind.APP_PQ, stillPq.kind)
    }

    @Test
    fun relayPool_rejectsUnsubscribedRelayAndFilterMismatchAndDeliversToMultipleSubs() {
        val pool = RelayPool(verifyDispatcher = Dispatchers.Unconfined)
        val author = NostrIdentity.generate()
        val ownRelay = RelayUrlRule.normalize(RelayPool.defaultRelays().first())!!
        val foreignRelay = "wss://foreign-attacker.example.com"

        var inboxEvents = 0
        var inboxEose = 0
        val inboxSub = pool.subscribe(
            filter = NostrFilter(kinds = listOf(NostrKind.GIFT_WRAP), authors = listOf(author.publicKeyHex)),
            id = "dm-test-inbox",
            handler = { inboxEvents++ },
            observeOnly = true,
            ownRelaysOnly = true,
            onEose = { inboxEose++ }
        )
        pool.attachSubscriptionForTest(ownRelay, inboxSub)

        val giftWrap = NostrEvent.createTextNote("hi", author.publicKeyHex, author.privateKeyHex)
            .copy(kind = NostrKind.GIFT_WRAP, id = "", sig = null)
            .sign(author.privateKeyHex)
        val wrongKind = NostrEvent.createTextNote("wrong kind", author.publicKeyHex, author.privateKeyHex)

        pool.handleIncomingFrame(foreignRelay, """["EVENT","$inboxSub",${giftWrap.toJsonString()}]""")
        pool.handleIncomingFrame(foreignRelay, """["EOSE","$inboxSub"]""")
        assertEquals(0, inboxEvents)
        assertEquals(0, inboxEose)

        pool.handleIncomingFrame(ownRelay, """["EVENT","$inboxSub",${wrongKind.toJsonString()}]""")
        assertEquals(0, inboxEvents)

        pool.handleIncomingFrame(ownRelay, """["EVENT","$inboxSub",${giftWrap.toJsonString()}]""")
        pool.handleIncomingFrame(ownRelay, """["EOSE","$inboxSub"]""")
        assertEquals(1, inboxEvents)
        assertEquals(1, inboxEose)

        var subACount = 0
        var subBCount = 0
        val subA = pool.subscribe(filter = NostrFilter(kinds = listOf(1)), id = "sub-a", handler = { subACount++ })
        val subB = pool.subscribe(filter = NostrFilter(kinds = listOf(1)), id = "sub-b", handler = { subBCount++ })
        pool.attachSubscriptionForTest(ownRelay, subA)
        pool.attachSubscriptionForTest(ownRelay, subB)
        pool.handleIncomingFrame(ownRelay, """["EVENT","$subA",${wrongKind.toJsonString()}]""")
        pool.handleIncomingFrame(ownRelay, """["EVENT","$subB",${wrongKind.toJsonString()}]""")
        assertEquals(1, subACount)
        assertEquals(1, subBCount)

        var forgedCount = 0
        val subC = pool.subscribe(filter = NostrFilter(kinds = listOf(0)), id = "sub-c", handler = { forgedCount++ })
        pool.attachSubscriptionForTest(ownRelay, subC)
        val forgedReuse = wrongKind.copy(kind = 0, content = """{"name":"spoof"}""", sig = "00".repeat(64))
        pool.handleIncomingFrame(ownRelay, """["EVENT","$subC",${forgedReuse.toJsonString()}]""")
        assertEquals("Forged event reusing verified event.id must be rejected", 0, forgedCount)

        pool.registerOwnExtraInboxRelays(listOf("wss://old-extra.example.com"))
        assertTrue("wss://old-extra.example.com" in pool.ownInboxRelaySet())
        pool.registerOwnExtraInboxRelays(listOf("wss://new-extra.example.com"))
        assertFalse("wss://old-extra.example.com" in pool.ownInboxRelaySet())
        assertTrue("wss://new-extra.example.com" in pool.ownInboxRelaySet())
    }
}
