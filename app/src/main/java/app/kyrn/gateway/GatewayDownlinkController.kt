package app.kyrn.gateway

import android.util.Log
import app.kyrn.link.sync.ControlPayload
import app.kyrn.link.sync.LinkEnvelope
import app.kyrn.link.sync.LinkFrameCodec
import app.kyrn.nostr.NostrEvent
import app.kyrn.nostr.NostrKind
import app.kyrn.nostr.hexToByteArray
import app.kyrn.nostr.toHexString

internal class GatewayDownlinkController(
    private val clockMs: () -> Long,
    private val signatureVerifier: () -> ((NostrEvent) -> Boolean),
    private val isEnabled: () -> Boolean,
    private val relaysConnected: () -> Boolean,
    private val isPeerVerifiedNearby: () -> ((String) -> Boolean),
    private val selectGatewayPeer: (preferredGatewayPeerId: String?) -> String?,
    private val sendControlToPeer: () -> ((String, ControlPayload) -> Boolean),
    private val enqueueDownlinkEvent: (event: NostrEvent, isGiftWrap: Boolean, targetPeerId: String?) -> Boolean,
    private val recordLoopPreventionSeen: (String) -> Unit,
    private val wasPublishedByThisGateway: (String) -> Boolean,
    private val onGatewayAttempted: (String) -> Unit = {},
    private val onGatewayResponded: (String) -> Unit = {}
) {
    object Limits {
        const val DM_LOOKBACK_SECONDS = 172_800L
        const val MAX_DM_AGE_SECONDS = 7L * 24L * 3600L
        const val MAX_FUTURE_SKEW_SECONDS = 900L
        const val MAX_NOTE_FUTURE_SKEW_SECONDS = 300L
        const val DOWNLINK_EVENTS_PER_MIN_PER_PEER = 60
        const val MAX_FEED_PULL_REQUESTS_PER_MIN_PER_PEER = 3
        const val FEED_PULL_REQUEST_COOLDOWN_MS = 15_000L
        const val FEED_PULL_RESPONSE_WINDOW_MS = 5L * 60L * 1000L
        const val FEED_PULL_SWEEP_INTERVAL_MS = 2L * 60L * 1000L
        const val DM_DOWNLINK_LEASE_MS = 10L * 60L * 1000L
        const val DM_DOWNLINK_REQUEST_INTERVAL_MS = 2L * 60L * 1000L
        const val MAX_TRACKED_IDS = 1024
        const val MAX_FEED_AUTHORS = LinkFrameCodec.MAX_FEED_PULL_AUTHORS
        const val MAX_FEED_NOTES = LinkFrameCodec.MAX_FEED_PULL_LIMIT
    }

    data class VerifiedNearbyAccountPeer(
        val peerId: String,
        val nostrPubkeyHex: String
    )

    companion object {
        private const val TAG = "GatewayDownlink"
        private val HEX64 = Regex("^[0-9a-f]{64}$")
        private val HEX128 = Regex("^[0-9a-f]{128}$")

        internal fun normalizeGiftWrap(ev: NostrEvent, nowSec: Long): NostrEvent? {
            if (ev.kind != NostrKind.GIFT_WRAP) return null
            val rawId: String? = ev.id
            val rawPub: String? = ev.pubkey
            val rawContent: String? = ev.content
            val rawTags: List<List<String>?>? = ev.tags
            if (rawId == null || rawPub == null || rawContent.isNullOrEmpty() || rawTags == null) return null
            if (rawTags.any { tag -> tag == null || tag.any { value: String? -> value == null } }) return null
            val normId = rawId.trim().lowercase()
            val normPub = rawPub.trim().lowercase()
            val normSig = ev.sig?.trim()?.lowercase() ?: return null
            if (!HEX64.matches(normId) || !HEX64.matches(normPub) || !HEX128.matches(normSig)) return null
            val ageSec = nowSec - ev.createdAt.toLong()
            if (ageSec > Limits.MAX_DM_AGE_SECONDS || -ageSec > Limits.MAX_FUTURE_SKEW_SECONDS) return null
            return if (normId == ev.id && normPub == ev.pubkey && normSig == ev.sig) ev else ev.copy(
                id = normId,
                pubkey = normPub,
                sig = normSig
            )
        }
    }

    var verifiedNearbyAccountPeers: () -> List<VerifiedNearbyAccountPeer> = { emptyList() }
    var localNostrPubkeyHex: () -> String? = { null }
    var feedFollowAuthors: () -> List<String> = { emptyList() }
    var feedNewestPostSeconds: () -> Long = { 0L }
    var subscribeGiftWrapsForPubkeys: (pubkeys: List<String>, sinceSeconds: Long, onEvent: (NostrEvent) -> Unit) -> Unit =
        { _, _, _ -> }
    var unsubscribeGiftWraps: () -> Unit = {}
    var fetchFeedForPull: (
        authors: List<String>,
        sinceSeconds: Long,
        limit: Int,
        onResult: (List<NostrEvent>) -> Unit
    ) -> Unit = { _, _, _, onResult -> onResult(emptyList()) }
    var deliverDownlinkDm: (NostrEvent) -> Boolean = { false }
    var deliverDownlinkFeedEvent: (NostrEvent) -> Boolean = { false }

    private val lock = Any()
    private val dmDownlinkSentIds = BoundedIDSet(Limits.MAX_TRACKED_IDS)
    private val inboundDownlinkIds = BoundedIDSet(Limits.MAX_TRACKED_IDS)
    private val dmDownlinkEventTimes = HashMap<String, MutableList<Long>>()
    private val feedDownlinkEventTimes = HashMap<String, MutableList<Long>>()
    private val feedPullRequestTimes = HashMap<String, MutableList<Long>>()
    private var lastSubscribedDmPubkeys: Set<String> = emptySet()
    private val lastPullSentAtByGateway = HashMap<String, Long>()
    private val lastPullAuthorsByGateway = HashMap<String, Set<String>>()
    private val dmDownlinkLeases = HashMap<String, Long>()
    private val lastDmRequestSentAtByGateway = HashMap<String, Long>()

    fun resetServerState() {
        synchronized(lock) {
            dmDownlinkSentIds.clear()
            dmDownlinkEventTimes.clear()
            feedDownlinkEventTimes.clear()
            feedPullRequestTimes.clear()
            dmDownlinkLeases.clear()
            lastSubscribedDmPubkeys = emptySet()
        }
        try {
            unsubscribeGiftWraps()
        } catch (_: Exception) { }
    }

    fun resetAllForPanic() {
        resetServerState()
        synchronized(lock) {
            inboundDownlinkIds.clear()
            lastPullSentAtByGateway.clear()
            lastPullAuthorsByGateway.clear()
            lastDmRequestSentAtByGateway.clear()
        }
    }

    fun onRelaysConnected() {
        synchronized(lock) {
            lastDmRequestSentAtByGateway.clear()
            lastPullSentAtByGateway.clear()
            lastPullAuthorsByGateway.clear()
        }
    }

    fun recordDmDownlinkLeaseIfNearby(peerId: String) {
        if (!isEnabled() || !isPeerVerifiedNearby()(peerId)) return
        val nowMs = clockMs()
        val isNewPeer = synchronized(lock) {
            val prev = dmDownlinkLeases.put(peerId, nowMs)
            prev == null || nowMs - prev > Limits.DM_DOWNLINK_LEASE_MS
        }
        if (isNewPeer) {
            syncVerifiedNearbyDms()
        }
    }

    fun requestDmDownlinkIfOffline(preferredGatewayPeerId: String? = null): Boolean {
        if (relaysConnected()) {
            onRelaysConnected()
            return false
        }
        val gatewayPeer = selectGatewayPeer(preferredGatewayPeerId) ?: return false
        val nowMs = clockMs()
        val prev = synchronized(lock) {
            val last = lastDmRequestSentAtByGateway[gatewayPeer]
            if (last != null && nowMs - last < Limits.DM_DOWNLINK_REQUEST_INTERVAL_MS) {
                return false
            }
            lastDmRequestSentAtByGateway.put(gatewayPeer, nowMs)
        }
        val sent = sendControlToPeer()(gatewayPeer, ControlPayload.DmDownlinkRequest)
        if (!sent) {
            synchronized(lock) {
                if (lastDmRequestSentAtByGateway[gatewayPeer] == nowMs) {
                    if (prev != null) lastDmRequestSentAtByGateway[gatewayPeer] = prev
                    else lastDmRequestSentAtByGateway.remove(gatewayPeer)
                }
            }
        }
        return sent
    }

    fun syncVerifiedNearbyDms(forceResubscribe: Boolean = false) {
        if (!isEnabled() || !relaysConnected()) {
            val hadSub = synchronized(lock) {
                val nonEmpty = lastSubscribedDmPubkeys.isNotEmpty()
                lastSubscribedDmPubkeys = emptySet()
                nonEmpty
            }
            if (hadSub) {
                try { unsubscribeGiftWraps() } catch (_: Exception) { }
            }
            return
        }

        val nowMs = clockMs()
        val nearbyChecker = isPeerVerifiedNearby()
        val activeLeasedPeers = synchronized(lock) {
            val it = dmDownlinkLeases.entries.iterator()
            while (it.hasNext()) {
                val entry = it.next()
                if (nowMs - entry.value > Limits.DM_DOWNLINK_LEASE_MS || !nearbyChecker(entry.key)) {
                    it.remove()
                }
            }
            dmDownlinkLeases.keys.toSet()
        }

        val pubkeys = verifiedNearbyAccountPeers()
            .asSequence()
            .filter { it.peerId in activeLeasedPeers && nearbyChecker(it.peerId) }
            .map { it.nostrPubkeyHex.trim().lowercase() }
            .filter { HEX64.matches(it) }
            .distinct()
            .toList()

        if (pubkeys.isEmpty()) {
            val hadSub = synchronized(lock) {
                val nonEmpty = lastSubscribedDmPubkeys.isNotEmpty()
                lastSubscribedDmPubkeys = emptySet()
                nonEmpty
            }
            if (hadSub) {
                try { unsubscribeGiftWraps() } catch (_: Exception) { }
            }
            return
        }

        val pubkeySet = pubkeys.toSet()
        val shouldSubscribe = synchronized(lock) {
            if (!forceResubscribe && lastSubscribedDmPubkeys == pubkeySet) {
                false
            } else {
                lastSubscribedDmPubkeys = pubkeySet
                true
            }
        }
        if (!shouldSubscribe) return

        val sinceSec = ((nowMs / 1000L) - Limits.DM_LOOKBACK_SECONDS).coerceAtLeast(0L)
        subscribeGiftWrapsForPubkeys(pubkeys, sinceSec) { event ->
            onGatewayGiftWrapEvent(event)
        }
    }

    fun onGatewayGiftWrapEvent(event: NostrEvent): Boolean {
        if (!isEnabled()) return false
        val normalized = normalizeGiftWrap(event) ?: return false
        if (wasPublishedByThisGateway(normalized.id)) return false

        val recipientPubkey = normalized.tags
            .firstOrNull { it.size >= 2 && it[0] == "p" }
            ?.get(1)
            ?.trim()
            ?.lowercase()
            ?.takeIf { HEX64.matches(it) }
            ?: return false

        val nowMs = clockMs()
        val nearbyChecker = isPeerVerifiedNearby()
        val activeLeasedPeers = synchronized(lock) {
            dmDownlinkLeases.entries
                .asSequence()
                .filter { nowMs - it.value <= Limits.DM_DOWNLINK_LEASE_MS }
                .map { it.key }
                .toSet()
        }
        val matchingPeers = verifiedNearbyAccountPeers().filter { peer ->
            peer.peerId in activeLeasedPeers &&
                nearbyChecker(peer.peerId) &&
                peer.nostrPubkeyHex.equals(recipientPubkey, ignoreCase = true)
        }
        if (matchingPeers.isEmpty()) return false

        val jsonBytes = normalized.toJsonString().toByteArray(Charsets.UTF_8)
        if (jsonBytes.isEmpty() || jsonBytes.size > LinkEnvelope.MAX_BODY_BYTES) return false

        val unsentPeers = synchronized(lock) {
            matchingPeers.filter { !dmDownlinkSentIds.contains("${it.peerId}:${normalized.id}") }
        }
        if (unsentPeers.isEmpty()) return false

        if (!signatureVerifier()(normalized)) {
            Log.d(TAG, "Dropped forged gift wrap")
            return false
        }

        val eligiblePeers = unsentPeers.filter { allowDmDownlinkEvent(it.peerId) }
        if (eligiblePeers.isEmpty()) return false

        val targetPeerId = eligiblePeers.first().peerId
        val enqueued = enqueueDownlinkEvent(normalized, true, targetPeerId)
        if (!enqueued) return false

        synchronized(lock) {
            for (peer in eligiblePeers) {
                dmDownlinkSentIds.insert("${peer.peerId}:${normalized.id}")
            }
        }
        recordLoopPreventionSeen(normalized.id)
        return true
    }

    fun requestFeedRefreshViaMesh(
        preferredGatewayPeerId: String? = null,
        minIntervalMs: Long = Limits.FEED_PULL_REQUEST_COOLDOWN_MS
    ): Boolean {
        if (relaysConnected()) {
            onRelaysConnected()
            return false
        }
        val gatewayPeer = selectGatewayPeer(preferredGatewayPeerId) ?: return false

        val nowMs = clockMs()
        val effectiveIntervalMs = minIntervalMs.coerceAtLeast(Limits.FEED_PULL_REQUEST_COOLDOWN_MS)
        val prev = synchronized(lock) {
            val last = lastPullSentAtByGateway[gatewayPeer]
            if (last != null && nowMs - last < effectiveIntervalMs) {
                return false
            }
            lastPullSentAtByGateway.put(gatewayPeer, nowMs)
        }

        val authors = feedFollowAuthors()
            .asSequence()
            .map { it.trim().lowercase() }
            .filter { HEX64.matches(it) }
            .distinct()
            .take(Limits.MAX_FEED_AUTHORS)
            .toList()
        val control = if (authors.isNotEmpty()) {
            val sinceSec = feedNewestPostSeconds().coerceAtLeast(0L)
            val authorBytes = authors.mapNotNull { hex ->
                runCatching { hex.hexToByteArray() }.getOrNull()?.takeIf { it.size == LinkFrameCodec.ID_BYTES }
            }
            if (authorBytes.isEmpty()) null else {
                ControlPayload.FeedPullRequest(
                    sinceSec = sinceSec,
                    limit = Limits.MAX_FEED_NOTES,
                    authorPubkeys = authorBytes
                )
            }
        } else {
            null
        }
        val prevAuthors = if (control != null) {
            synchronized(lock) { lastPullAuthorsByGateway.put(gatewayPeer, authors.toSet()) }
        } else null
        val sent = if (control != null) sendControlToPeer()(gatewayPeer, control) else false
        if (sent) {
            onGatewayAttempted(gatewayPeer)
        } else {
            synchronized(lock) {
                if (lastPullSentAtByGateway[gatewayPeer] == nowMs) {
                    if (prev != null) lastPullSentAtByGateway[gatewayPeer] = prev
                    else lastPullSentAtByGateway.remove(gatewayPeer)
                }
                if (control != null) {
                    if (prevAuthors != null) lastPullAuthorsByGateway[gatewayPeer] = prevAuthors
                    else lastPullAuthorsByGateway.remove(gatewayPeer)
                }
            }
        }
        return sent
    }

    fun handleControl(control: ControlPayload, fromPeerID: String): Boolean {
        return when (control) {
            ControlPayload.DmDownlinkRequest -> {
                if (!isEnabled() || !isPeerVerifiedNearby()(fromPeerID)) return false
                recordDmDownlinkLeaseIfNearby(fromPeerID)
                true
            }
            is ControlPayload.FeedPullRequest -> handleFeedPullRequest(control, fromPeerID)
            else -> false
        }
    }

    fun handleIncomingGiftWrapEnvelope(event: NostrEvent, fromPeerID: String): Boolean {
        if (!isPeerVerifiedNearby()(fromPeerID)) return false
        val ev = normalizeGiftWrap(event) ?: return false

        val expectedSelfPub = localNostrPubkeyHex()?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        val pTagPub = ev.tags.firstOrNull { it.size >= 2 && it[0] == "p" }?.get(1)?.trim()?.lowercase()?.takeIf { it.isNotEmpty() }
        if (expectedSelfPub == null || pTagPub == null || !pTagPub.equals(expectedSelfPub, ignoreCase = true)) {
            return false
        }

        val duplicate = synchronized(lock) { inboundDownlinkIds.contains(ev.id) }
        if (duplicate) {
            onGatewayResponded(fromPeerID)
            return true
        }

        if (!signatureVerifier()(ev)) {
            Log.d(TAG, "Rejected forged downlink DM")
            return false
        }

        val delivered = try {
            deliverDownlinkDm(ev)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to deliver downlink DM: ${e.javaClass.simpleName}")
            false
        }
        if (!delivered) {
            return false
        }

        synchronized(lock) { inboundDownlinkIds.insert(ev.id) }
        recordLoopPreventionSeen(ev.id)
        onGatewayResponded(fromPeerID)
        return true
    }

    fun isExpectedFeedDownlink(event: NostrEvent, fromPeerID: String): Boolean {
        if (relaysConnected()) return false
        if (event.kind != NostrKind.TEXT_NOTE) return false
        if (event.tags.any { it.firstOrNull() == "e" }) return false
        if (!isPeerVerifiedNearby()(fromPeerID)) return false
        val nowMs = clockMs()
        val requestedAuthors = synchronized(lock) {
            val pulledAt = lastPullSentAtByGateway[fromPeerID] ?: return@synchronized null
            if (nowMs < pulledAt || nowMs - pulledAt > Limits.FEED_PULL_RESPONSE_WINDOW_MS) {
                return@synchronized null
            }
            lastPullAuthorsByGateway[fromPeerID]
        } ?: return false
        return event.pubkey.trim().lowercase() in requestedAuthors
    }

    fun handleIncomingFeedNoteEnvelope(event: NostrEvent, fromPeerID: String): Boolean {
        if (relaysConnected()) return false
        if (!isPeerVerifiedNearby()(fromPeerID)) return false
        if (event.kind != NostrKind.TEXT_NOTE) return false
        if (event.tags.any { it.firstOrNull() == "e" }) return false
        val nowMs = clockMs()
        val requestedAuthors = synchronized(lock) {
            val pulledAt = lastPullSentAtByGateway[fromPeerID] ?: return@synchronized null
            if (nowMs < pulledAt || nowMs - pulledAt > Limits.FEED_PULL_RESPONSE_WINDOW_MS) {
                return@synchronized null
            }
            lastPullAuthorsByGateway[fromPeerID]
        } ?: return false
        val nowSec = nowMs / 1000L
        val ev = normalizeGenericEvent(event, Limits.MAX_NOTE_FUTURE_SKEW_SECONDS, nowSec) ?: return false
        if (ev.pubkey !in requestedAuthors) return false

        val duplicate = synchronized(lock) { inboundDownlinkIds.contains(ev.id) }
        if (duplicate) {
            onGatewayResponded(fromPeerID)
            return true
        }

        if (!signatureVerifier()(ev)) {
            Log.d(TAG, "Rejected forged feed response")
            return false
        }

        synchronized(lock) { inboundDownlinkIds.insert(ev.id) }
        recordLoopPreventionSeen(ev.id)
        onGatewayResponded(fromPeerID)
        deliverDownlinkFeedEvent(ev)
        return true
    }

    private fun handleFeedPullRequest(req: ControlPayload.FeedPullRequest, fromPeerID: String): Boolean {
        if (!isEnabled()) return false
        if (!isPeerVerifiedNearby()(fromPeerID)) return false
        recordDmDownlinkLeaseIfNearby(fromPeerID)
        if (!allowFeedPullRequest(fromPeerID)) {
            Log.d(TAG, "Rate-limited feed pull request")
            return false
        }

        val authors = req.authorPubkeys
            .map { it.toHexString() }
            .filter { HEX64.matches(it) }
            .take(Limits.MAX_FEED_AUTHORS)
        if (authors.isEmpty()) return false
        val authorSet = authors.toSet()
        val cappedLimit = req.limit.coerceIn(1, Limits.MAX_FEED_NOTES)
        val sinceSec = req.sinceSec.coerceAtLeast(0L)

        fetchFeedForPull(authors, sinceSec, cappedLimit) { fetchedEvents ->
            if (!isEnabled() || !isPeerVerifiedNearby()(fromPeerID)) return@fetchFeedForPull
            val verifier = signatureVerifier()
            val nowSec = clockMs() / 1000L
            var notesSent = 0
            val sentIds = HashSet<String>()

            for (rawEv in fetchedEvents) {
                if (rawEv.kind != NostrKind.TEXT_NOTE) continue
                val ev = normalizeGenericEvent(rawEv, Limits.MAX_NOTE_FUTURE_SKEW_SECONDS, nowSec) ?: continue
                if (!sentIds.add(ev.id)) continue
                if (ev.pubkey !in authorSet) continue
                if (ev.createdAt.toLong() < sinceSec) continue
                if (ev.tags.any { it.firstOrNull() == "e" }) continue
                if (notesSent >= cappedLimit) continue

                val jsonBytes = ev.toJsonString().toByteArray(Charsets.UTF_8)
                if (jsonBytes.isEmpty() || jsonBytes.size > LinkEnvelope.MAX_BODY_BYTES) continue
                if (!verifier(ev)) continue
                if (!allowFeedDownlinkEvent(fromPeerID)) break

                if (enqueueDownlinkEvent(ev, false, fromPeerID)) {
                    recordLoopPreventionSeen(ev.id)
                    notesSent++
                }
            }
        }
        return true
    }

    private fun normalizeGiftWrap(ev: NostrEvent): NostrEvent? = normalizeGiftWrap(ev, clockMs() / 1000L)

    private fun normalizeGenericEvent(ev: NostrEvent, maxFutureSkewSec: Long, nowSec: Long): NostrEvent? {
        if (ev.createdAt <= 0 || ev.createdAt.toLong() > nowSec + maxFutureSkewSec) return null
        val normId = ev.id.trim().lowercase()
        val normPub = ev.pubkey.trim().lowercase()
        val normSig = ev.sig?.trim()?.lowercase() ?: return null
        if (!HEX64.matches(normId) || !HEX64.matches(normPub) || !HEX128.matches(normSig)) return null
        return if (normId == ev.id && normPub == ev.pubkey && normSig == ev.sig) ev else ev.copy(
            id = normId,
            pubkey = normPub,
            sig = normSig
        )
    }

    private fun allowDmDownlinkEvent(peerId: String): Boolean =
        allowInWindow(dmDownlinkEventTimes, peerId, Limits.DOWNLINK_EVENTS_PER_MIN_PER_PEER)

    private fun allowFeedDownlinkEvent(peerId: String): Boolean =
        allowInWindow(feedDownlinkEventTimes, peerId, Limits.DOWNLINK_EVENTS_PER_MIN_PER_PEER)

    private fun allowFeedPullRequest(peerId: String): Boolean =
        allowInWindow(feedPullRequestTimes, peerId, Limits.MAX_FEED_PULL_REQUESTS_PER_MIN_PER_PEER)

    private fun allowInWindow(
        tracker: HashMap<String, MutableList<Long>>,
        peerId: String,
        maxPerMinute: Int
    ): Boolean = synchronized(lock) {
        val nowMs = clockMs()
        val cutoffMs = nowMs - 60_000L
        val times = tracker.getOrPut(peerId) { ArrayList(maxPerMinute) }
        times.removeAll { it < cutoffMs }
        if (times.size >= maxPerMinute) return false
        times.add(nowMs)
        if (tracker.size > Limits.MAX_TRACKED_IDS) {
            val it = tracker.entries.iterator()
            while (it.hasNext()) {
                val entry = it.next()
                entry.value.removeAll { t -> t < cutoffMs }
                if (entry.value.isEmpty()) it.remove()
            }
        }
        true
    }
}
