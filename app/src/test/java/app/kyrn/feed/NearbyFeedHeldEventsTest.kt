package app.kyrn.feed

import app.kyrn.nostr.NostrEvent
import app.kyrn.nostr.NostrKeyCrypto
import app.kyrn.nostr.NostrKind
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Test

class NearbyFeedHeldEventsTest {
    private var nowMs = 1_800_000_000_000L

    private fun signedNote(priv: String, pub: String, text: String, offsetSec: Int = -30): NostrEvent =
        NostrEvent.createTextNote(
            content = text,
            publicKeyHex = pub,
            privateKeyHex = priv,
            createdAt = (nowMs / 1000L + offsetSec).toInt()
        )

    @Test
    fun rateLimitsPerAuthorAndResetsAfterWindow() {
        val (priv, pub) = NostrKeyCrypto.generateKeyPair()
        val accepted = mutableListOf<NostrEvent>()
        val svc = NearbyFeedService(
            enqueueEnvelope = { true },
            onAcceptedEvent = { accepted.add(it); true },
            clock = { nowMs }
        )

        repeat(NearbyFeedService.MAX_VERIFY_PER_MIN_PER_AUTHOR) { i ->
            assertTrue(svc.onEnvelopeEvent(signedNote(priv, pub, "note $i")))
        }
        assertFalse(svc.onEnvelopeEvent(signedNote(priv, pub, "over cap")))
        assertEquals(NearbyFeedService.MAX_VERIFY_PER_MIN_PER_AUTHOR, accepted.size)

        nowMs += 60_001L
        assertTrue(svc.onEnvelopeEvent(signedNote(priv, pub, "after window")))
        assertEquals(NearbyFeedService.MAX_VERIFY_PER_MIN_PER_AUTHOR + 1, accepted.size)
    }

    @Test
    fun rejectsExpiredAndFarFutureEvents() {
        val (priv, pub) = NostrKeyCrypto.generateKeyPair()
        val accepted = mutableListOf<NostrEvent>()
        val svc = NearbyFeedService(
            enqueueEnvelope = { true },
            onAcceptedEvent = { accepted.add(it); true },
            clock = { nowMs }
        )

        assertFalse(svc.onEnvelopeEvent(signedNote(priv, pub, "expired", offsetSec = -(NearbyFeedService.MAX_EVENT_AGE_SECONDS.toInt() + 10))))
        assertFalse(svc.onEnvelopeEvent(signedNote(priv, pub, "future", offsetSec = NearbyFeedService.FUTURE_SLACK_SECONDS.toInt() + 10)))
        assertTrue(accepted.isEmpty())
    }

    @Test
    fun wipeClearsDedupAndRateLimitState() {
        val (priv, pub) = NostrKeyCrypto.generateKeyPair()
        val accepted = mutableListOf<NostrEvent>()
        val svc = NearbyFeedService(
            enqueueEnvelope = { true },
            onAcceptedEvent = { accepted.add(it); true },
            clock = { nowMs }
        )

        val ev = signedNote(priv, pub, "hello before wipe")
        assertTrue(svc.onEnvelopeEvent(ev))
        assertEquals(1, svc.trackedRateLimitPeerCountForTest())

        svc.wipe()
        assertEquals(0, svc.trackedRateLimitPeerCountForTest())

        assertTrue(svc.onEnvelopeEvent(ev))
        assertEquals(2, accepted.size)
    }

    @Test
    fun rejectsSelfReplyLoopAndBadNip10Markers() {
        val (priv, pub) = NostrKeyCrypto.generateKeyPair()
        val createdAt = (nowMs / 1000L - 15L).toInt()
        val selfId = "c".repeat(64)
        val selfLoop = NostrEvent(
            id = selfId,
            pubkey = pub,
            createdAt = createdAt,
            kind = NostrKind.TEXT_NOTE,
            tags = listOf(listOf("e", selfId, "", "root")),
            content = "self loop",
            sig = "ab".repeat(64)
        )
        val svc = NearbyFeedService(
            enqueueEnvelope = { true },
            onAcceptedEvent = { true },
            clock = { nowMs },
            eventVerifier = { true }
        )
        assertFalse(svc.onEnvelopeEvent(selfLoop))

        val badMarker = NostrEvent(
            pubkey = pub,
            createdAt = createdAt,
            kind = NostrKind.TEXT_NOTE,
            tags = listOf(listOf("e", "a".repeat(64), "", "invalid")),
            content = "bad marker"
        ).sign(priv)
        assertFalse(svc.onEnvelopeEvent(badMarker))
    }
}
