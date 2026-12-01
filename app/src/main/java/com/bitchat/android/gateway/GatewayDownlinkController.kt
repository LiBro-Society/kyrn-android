package com.bitchat.android.gateway

import android.util.Log
import com.bitchat.android.nostr.NostrEvent
import com.bitchat.android.nostr.NostrKind
import com.bitchat.android.protocol.NostrCarrierPacket

/**
 * Policy engine for Gateway downlink (`ACCOUNT_DOWNLINK_DM`, `FEED_PULL_REQUEST`, `FEED_PULL_RESPONSE`).
 *
 * Strictly enforces:
 * - DM fetching and feed pulls only serve currently verified-nearby peers (Noise handshake + direct link).
 * - Directed delivery only (`recipientID == peerId`); downlink account traffic is never broadcast.
 * - Per-peer rate caps on pull requests and delivered downlink events.
 * - Offline receivers re-verify every event's BIP-340 Schnorr signature before storing or decrypting.
 */
internal class GatewayDownlinkController(
    private val clockMs: () -> Long,
    private val signatureVerifier: () -> ((NostrEvent) -> Boolean),
    private val isEnabled: () -> Boolean,
    private val relaysConnected: () -> Boolean,
    private val isPeerVerifiedNearby: () -> ((String) -> Boolean),
    private val selectGatewayPeer: (preferredGatewayPeerId: String?) -> String?,
    private val sendCarrierToPeer: () -> ((String, ByteArray, Boolean) -> Boolean),
    private val recordLoopPreventionSeen: (String) -> Unit,
    private val wasPublishedByThisGateway: (String) -> Boolean,
    private val onGatewayAttempted: (String) -> Unit = {},
    private val onGatewayResponded: (String) -> Unit = {}
) {
    object Limits {
        const val DM_LOOKBACK_SECONDS = 172_800L // 48h NIP-17 randomization window
        const val MAX_DM_AGE_SECONDS = 7L * 24L * 3600L
        const val MAX_FUTURE_SKEW_SECONDS = 900L // tolerance for randomized NIP-17 created_at
        const val MAX_NOTE_FUTURE_SKEW_SECONDS = 300L
        const val DOWNLINK_EVENTS_PER_MIN_PER_PEER = 60
        const val MAX_FEED_PULL_REQUESTS_PER_MIN_PER_PEER = 3
        const val FEED_PULL_REQUEST_COOLDOWN_MS = 15_000L
        const val FEED_PULL_SWEEP_INTERVAL_MS = 2L * 60L * 1000L
        const val DM_DOWNLINK_LEASE_MS = 10L * 60L * 1000L
        const val DM_DOWNLINK_REQUEST_INTERVAL_MS = 2L * 60L * 1000L
        const val MAX_TRACKED_IDS = 1024
        const val MAX_FEED_AUTHORS = NostrCarrierPacket.MAX_FEED_REQUEST_AUTHORS
        const val MAX_FEED_NOTES = NostrCarrierPacket.MAX_FEED_REQUEST_LIMIT
    }

    data class VerifiedNearbyAccountPeer(
        val peerId: String,
        val nostrPubkeyHex: String
    )

    companion object {
        private const val TAG = "GatewayDownlink"
        private val HEX64 = Regex("^[0-9a-f]{64}$")
        private val HEX128 = Regex("^[0-9a-f]{128}$")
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
    private var lastPullSentAtByGateway = HashMap<String, Long>()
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
            lastDmRequestSentAtByGateway.clear()
        }
    }

    fun onRelaysConnected() {
        synchronized(lock) {
            lastDmRequestSentAtByGateway.clear()
        }
    }

    /** Records an explicit or implicit (uplink / feed-pull) DM downlink request from [peerId]. */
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

    /**
     * Offline phone sends a compact signed request roughly every 2 minutes asking its chosen
     * gateway to relay kind-1059 DMs for it while offline.
     */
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
        val payload = NostrCarrierPacket.forDmDownlinkRequest().encode()
        val sent = if (payload != null) sendCarrierToPeer()(gatewayPeer, payload, false) else false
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

    /**
     * Evaluates a kind-1059 event received from relays and forwards it directed (never broadcast)
     * only to verified-nearby peers with an active DM downlink request lease.
     */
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
        if (jsonBytes.isEmpty() || jsonBytes.size > NostrCarrierPacket.MAX_EVENT_JSON_BYTES) return false

        // Skip signature check if every matching peer already received this exact event ID.
        val unsentPeers = synchronized(lock) {
            matchingPeers.filter { !dmDownlinkSentIds.contains("${it.peerId}:${normalized.id}") }
        }
        if (unsentPeers.isEmpty()) return false

        if (!signatureVerifier()(normalized)) {
            Log.d(TAG, "Dropped forged gift wrap ${normalized.id.take(8)}")
            return false
        }

        val payload = NostrCarrierPacket.forEvent(
            direction = NostrCarrierPacket.Direction.ACCOUNT_DOWNLINK_DM,
            eventJson = jsonBytes
        )?.encode() ?: return false

        val sender = sendCarrierToPeer()
        var deliveredCount = 0
        for (peer in unsentPeers) {
            if (!allowDmDownlinkEvent(peer.peerId)) continue
            val sent = sender(peer.peerId, payload, false)
            if (sent) {
                synchronized(lock) {
                    dmDownlinkSentIds.insert("${peer.peerId}:${normalized.id}")
                }
                recordLoopPreventionSeen(normalized.id)
                deliveredCount++
            }
        }
        return deliveredCount > 0
    }

    /** Offline phone requests a bounded feed refresh from a verified nearby gateway peer. */
    fun requestFeedRefreshViaMesh(
        preferredGatewayPeerId: String? = null,
        minIntervalMs: Long = Limits.FEED_PULL_REQUEST_COOLDOWN_MS
    ): Boolean {
        if (relaysConnected()) return false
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
        val payload = if (authors.isNotEmpty()) {
            val sinceSec = feedNewestPostSeconds().coerceAtLeast(0L)
            NostrCarrierPacket.forFeedPullRequest(
                authors = authors,
                sinceSeconds = sinceSec,
                limit = Limits.MAX_FEED_NOTES
            )?.encode()
        } else {
            null
        }
        val sent = if (payload != null) sendCarrierToPeer()(gatewayPeer, payload, false) else false
        if (sent) {
            onGatewayAttempted(gatewayPeer)
        } else {
            synchronized(lock) {
                if (lastPullSentAtByGateway[gatewayPeer] == nowMs) {
                    if (prev != null) lastPullSentAtByGateway[gatewayPeer] = prev
                    else lastPullSentAtByGateway.remove(gatewayPeer)
                }
            }
        }
        return sent
    }

    fun handleCarrierPacket(
        carrier: NostrCarrierPacket,
        fromPeerID: String,
        directedToUs: Boolean
    ): Boolean {
        return when (carrier.direction) {
            NostrCarrierPacket.Direction.DM_DOWNLINK_REQUEST -> {
                if (!isEnabled() || !directedToUs || !isPeerVerifiedNearby()(fromPeerID)) return false
                recordDmDownlinkLeaseIfNearby(fromPeerID)
                true
            }
            NostrCarrierPacket.Direction.FEED_PULL_REQUEST ->
                handleFeedPullRequest(carrier, fromPeerID, directedToUs)
            NostrCarrierPacket.Direction.ACCOUNT_DOWNLINK_DM ->
                handleAccountDownlinkDm(carrier, fromPeerID, directedToUs)
            NostrCarrierPacket.Direction.FEED_PULL_RESPONSE ->
                handleFeedPullResponse(carrier, fromPeerID, directedToUs)
            else -> false
        }
    }

    private fun handleFeedPullRequest(
        carrier: NostrCarrierPacket,
        fromPeerID: String,
        directedToUs: Boolean
    ): Boolean {
        if (!isEnabled() || !directedToUs) return false
        if (!isPeerVerifiedNearby()(fromPeerID)) return false
        val req = carrier.feedRequest ?: return false
        recordDmDownlinkLeaseIfNearby(fromPeerID)
        if (!allowFeedPullRequest(fromPeerID)) {
            Log.d(TAG, "Rate-limited feed pull from ${fromPeerID.take(8)}")
            return false
        }

        val authors = req.authors.take(Limits.MAX_FEED_AUTHORS)
        val authorSet = authors.map { it.lowercase() }.toSet()
        val cappedLimit = req.limit.coerceIn(1, Limits.MAX_FEED_NOTES)
        val sinceSec = req.sinceSeconds.coerceAtLeast(0L)

        fetchFeedForPull(authors, sinceSec, cappedLimit) { fetchedEvents ->
            if (!isEnabled() || !isPeerVerifiedNearby()(fromPeerID)) return@fetchFeedForPull
            val verifier = signatureVerifier()
            val sender = sendCarrierToPeer()
            val nowSec = clockMs() / 1000L
            var notesSent = 0
            val sentIds = HashSet<String>()

            for (rawEv in fetchedEvents) {
                if (rawEv.kind != NostrKind.TEXT_NOTE && rawEv.kind != NostrKind.METADATA) continue
                val ev = normalizeGenericEvent(rawEv, Limits.MAX_NOTE_FUTURE_SKEW_SECONDS, nowSec) ?: continue
                if (!sentIds.add(ev.id)) continue
                if (ev.pubkey !in authorSet) continue
                if (ev.kind == NostrKind.TEXT_NOTE) {
                    if (ev.createdAt.toLong() < sinceSec) continue
                    if (ev.tags.any { it.firstOrNull() == "e" }) continue
                    if (notesSent >= cappedLimit) continue
                }

                val jsonBytes = ev.toJsonString().toByteArray(Charsets.UTF_8)
                if (jsonBytes.isEmpty() || jsonBytes.size > NostrCarrierPacket.MAX_EVENT_JSON_BYTES) continue
                if (!verifier(ev)) continue
                if (!allowFeedDownlinkEvent(fromPeerID)) break

                val respPayload = NostrCarrierPacket.forEvent(
                    direction = NostrCarrierPacket.Direction.FEED_PULL_RESPONSE,
                    eventJson = jsonBytes
                )?.encode() ?: continue

                if (sender(fromPeerID, respPayload, false)) {
                    recordLoopPreventionSeen(ev.id)
                    if (ev.kind == NostrKind.TEXT_NOTE) {
                        notesSent++
                    }
                }
            }
        }
        return true
    }

    private fun handleAccountDownlinkDm(
        carrier: NostrCarrierPacket,
        fromPeerID: String,
        directedToUs: Boolean
    ): Boolean {
        if (!directedToUs) return false
        val rawBytes = carrier.eventJson ?: return false
        if (rawBytes.isEmpty() || rawBytes.size > NostrCarrierPacket.MAX_EVENT_JSON_BYTES) return false
        val parsed = NostrEvent.fromJsonString(rawBytes.toString(Charsets.UTF_8)) ?: return false
        val ev = normalizeGiftWrap(parsed) ?: return false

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
            Log.d(TAG, "Rejected forged downlink DM ${ev.id.take(8)} from ${fromPeerID.take(8)}")
            return false
        }

        val delivered = try {
            deliverDownlinkDm(ev)
        } catch (e: Exception) {
            Log.w(TAG, "Failed to deliver downlink DM ${ev.id.take(8)}: ${e.message}")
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

    private fun handleFeedPullResponse(
        carrier: NostrCarrierPacket,
        fromPeerID: String,
        directedToUs: Boolean
    ): Boolean {
        if (!directedToUs) return false
        val rawBytes = carrier.eventJson ?: return false
        if (rawBytes.isEmpty() || rawBytes.size > NostrCarrierPacket.MAX_EVENT_JSON_BYTES) return false
        val parsed = NostrEvent.fromJsonString(rawBytes.toString(Charsets.UTF_8)) ?: return false
        if (parsed.kind != NostrKind.TEXT_NOTE && parsed.kind != NostrKind.METADATA) return false
        val nowSec = clockMs() / 1000L
        val ev = normalizeGenericEvent(parsed, Limits.MAX_NOTE_FUTURE_SKEW_SECONDS, nowSec) ?: return false

        val duplicate = synchronized(lock) { inboundDownlinkIds.contains(ev.id) }
        if (duplicate) {
            onGatewayResponded(fromPeerID)
            return true
        }

        if (!signatureVerifier()(ev)) {
            Log.d(TAG, "Rejected forged feed response ${ev.id.take(8)} from ${fromPeerID.take(8)}")
            return false
        }

        synchronized(lock) { inboundDownlinkIds.insert(ev.id) }
        recordLoopPreventionSeen(ev.id)
        onGatewayResponded(fromPeerID)
        deliverDownlinkFeedEvent(ev)
        return true
    }

    private fun normalizeGiftWrap(ev: NostrEvent): NostrEvent? {
        if (ev.kind != NostrKind.GIFT_WRAP) return null
        val normId = ev.id.trim().lowercase()
        val normPub = ev.pubkey.trim().lowercase()
        val normSig = ev.sig?.trim()?.lowercase() ?: return null
        if (!HEX64.matches(normId) || !HEX64.matches(normPub) || !HEX128.matches(normSig)) return null
        val nowSec = clockMs() / 1000L
        val ageSec = nowSec - ev.createdAt.toLong()
        if (ageSec > Limits.MAX_DM_AGE_SECONDS || -ageSec > Limits.MAX_FUTURE_SKEW_SECONDS) return null
        return if (normId == ev.id && normPub == ev.pubkey && normSig == ev.sig) ev else ev.copy(
            id = normId,
            pubkey = normPub,
            sig = normSig
        )
    }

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
