package com.bitchat.android.feed

import android.content.Context
import com.bitchat.android.board.BoardWire
import com.bitchat.android.mesh.PeerInfo
import com.bitchat.android.nostr.NostrEvent
import com.bitchat.android.nostr.NostrKind
import com.bitchat.android.nostr.VerifiedEventFilter
import com.bitchat.android.protocol.BitchatPacket
import com.bitchat.android.protocol.MessageType
import com.bitchat.android.protocol.SpecialRecipients
import java.nio.ByteBuffer
import java.nio.charset.CodingErrorAction

/**
 * Seam connecting [NearbyFeedService] to the active mesh service without coupling feed code to
 * `gateway/` or Android service lifecycles.
 */
interface NearbyFeedMeshHost {
    val myPeerID: String
    fun signPacket(packet: BitchatPacket): BitchatPacket?
    fun broadcastPacket(packet: BitchatPacket): Boolean
    fun sendPacketDirected(packet: BitchatPacket, toPeerID: String): Boolean
    fun verifyPacketSignatureStrict(packet: BitchatPacket, peerID: String): Boolean
    fun getPeerInfo(peerID: String): PeerInfo?
}

/**
 * Feed-side sender and receiver for `MessageType.NEARBY_FEED_EVENT` (`0xB8`): TTL-limited mesh
 * broadcast of signed public kind-1 root Nostr notes and NIP-10 replies so offline nearby phones
 * see the exact same posts and thread replies (with real event id, full action row, and time) as
 * the sender.
 *
 * Fail-closed rules:
 * - Strictly public kind-1 root text notes and valid NIP-10 replies (no DMs, no private/non-kind-1
 *   events, no malformed `e`/`p` tags, and no self-reply loops).
 * - Broadcast-only on the wire; outer mesh Ed25519 signature must verify for the sending peer.
 * - Sending peer must have a verified `0xE2`/`0xE3` Nostr account binding matching `event.pubkey`.
 * - Nostr event id and BIP-340 Schnorr signature are verified via [VerifiedEventFilter] before
 *   storage; forged ids are never cached so they cannot block a later genuine event.
 * - Never logs post content, keys, or peer identifiers.
 */
class NearbyFeedService(
    private val hostProvider: () -> NearbyFeedMeshHost?,
    private val onAcceptedEvent: (NostrEvent) -> Boolean,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val eventVerifier: (NostrEvent) -> Boolean = FeedNetwork::isVerifiedEvent
) {
    private data class RecentOwnBroadcast(
        val eventId: String,
        val packet: BitchatPacket,
        val sentAtMs: Long,
        val sentPeers: MutableSet<String> = HashSet(),
        val handshakeSentPeers: MutableSet<String> = HashSet()
    )

    private val lock = Any()
    private var verifiedFilter = VerifiedEventFilter(
        capacity = MAX_TRACKED_IDS,
        verify = eventVerifier
    )
    private val seenValidIds = LinkedHashSet<String>()
    private val verifyTimesByPeer = LinkedHashMap<String, MutableList<Long>>(16, 0.75f, true)
    private val recentOwnBroadcasts = ArrayList<RecentOwnBroadcast>()

    /**
     * Broadcasts an already-signed public kind-1 root text note or valid NIP-10 reply [event] over
     * the nearby mesh as `MessageType.NEARBY_FEED_EVENT` (`0xB8`, TTL = [NEARBY_FEED_TTL_HOPS]).
     */
    fun broadcastEvent(event: NostrEvent): Boolean {
        val host = hostProvider() ?: return false
        val nowMs = clock()
        if (event.kind != NostrKind.TEXT_NOTE) return false
        val trimmed = event.content.trim()
        if (trimmed.isEmpty() || trimmed.toByteArray(Charsets.UTF_8).size > MAX_CONTENT_BYTES) return false
        if (FeedKeys.isSecretKeyInput(trimmed, event.pubkey)) return false
        if (!PostFilter.isReadable(event.content)) return false

        val payload = event.toJsonString().toByteArray(Charsets.UTF_8)
        val parsed = parseStructurallyValidNote(payload, nowMs / 1000L) ?: return false
        if (!eventVerifier(parsed)) return false

        val myIdBytes = hexToBytes8(host.myPeerID) ?: return false
        val unsigned = BitchatPacket(
            version = 1u,
            type = MessageType.NEARBY_FEED_EVENT.value,
            senderID = myIdBytes,
            recipientID = null,
            timestamp = nowMs.toULong(),
            payload = payload,
            signature = null,
            ttl = NEARBY_FEED_TTL_HOPS
        )
        val signed = host.signPacket(unsigned) ?: return false
        if (signed.signature?.size != 64) return false

        rememberOwnBroadcast(parsed.id, signed, nowMs)
        return host.broadcastPacket(signed)
    }

    /**
     * Delivers our own recent offline-mirrored nearby posts (up to [MAX_RECENT_OWN_EVENTS] within
     * [RECENT_OWN_MAX_AGE_MS]) to a newly observed verified direct peer.
     *
     * Allows at most one announce-settled send and one post-handshake send per peer so a catch-up
     * that raced ahead of the peer learning our `ANNOUNCE` recovers once Noise authentication
     * completes without repeating on every subsequent announce.
     */
    fun onVerifiedDirectPeer(peerID: String, afterHandshake: Boolean = false) {
        val host = hostProvider() ?: return
        val normPeer = peerID.trim().lowercase()
        if (normPeer.isEmpty() || normPeer == host.myPeerID.trim().lowercase()) return
        val peerInfo = host.getPeerInfo(peerID) ?: return
        if (!peerInfo.isConnected || !peerInfo.isVerifiedNickname) return

        val nowMs = clock()
        val toSend = synchronized(lock) {
            pruneRecentOwnLocked(nowMs)
            recentOwnBroadcasts
                .filter { entry ->
                    if (afterHandshake) {
                        normPeer !in entry.handshakeSentPeers
                    } else {
                        normPeer !in entry.sentPeers && normPeer !in entry.handshakeSentPeers
                    }
                }
                .map { it.eventId to it.packet }
        }
        for ((eventId, packet) in toSend) {
            if (host.sendPacketDirected(packet, peerID)) {
                synchronized(lock) {
                    val entry = recentOwnBroadcasts.firstOrNull { it.eventId == eventId }
                    if (entry != null) {
                        entry.sentPeers.add(normPeer)
                        if (afterHandshake) {
                            entry.handshakeSentPeers.add(normPeer)
                        }
                    }
                }
            }
        }
    }

    /**
     * Handles an incoming `0xB8` packet. Returns `true` only when the packet is valid and
     * relayable; any failure returns `false` so [com.bitchat.android.mesh.PacketProcessor] drops
     * it without relaying.
     */
    fun handlePacket(packet: BitchatPacket, fromPeerID: String): Boolean {
        val host = hostProvider() ?: return false
        if (packet.type != MessageType.NEARBY_FEED_EVENT.value) return false
        val recipient = packet.recipientID
        if (recipient != null && !recipient.contentEquals(SpecialRecipients.BROADCAST)) return false

        if (packet.senderID.size != 8) return false
        val originPeerID = bytesToHex(packet.senderID)
        val normFromPeer = fromPeerID.trim().lowercase()
        val normMyPeer = host.myPeerID.trim().lowercase()
        if (originPeerID == normMyPeer || normFromPeer == normMyPeer) return false

        // Require a valid outer mesh Ed25519 signature from the origin peer (so relayed LAN hops
        // where fromPeerID is the forwarding neighbor still authenticate the packet creator).
        if (!host.verifyPacketSignatureStrict(packet, originPeerID)) return false

        // Require a verified 0xE2/0xE3 Nostr account binding for the origin peer.
        val peerInfo = host.getPeerInfo(originPeerID) ?: return false
        val boundPubkey = peerInfo.boundNostrPubkeyHex?.trim()?.lowercase()?.takeIf { HEX64.matches(it) }
            ?: return false

        val nowMs = clock()
        val event = parseStructurallyValidNote(packet.payload, nowMs / 1000L) ?: return false

        // Cheap binding match before consuming rate-limit tokens or running BIP-340 verification.
        if (event.pubkey != boundPubkey) return false

        synchronized(lock) {
            if (event.id in seenValidIds) return true
            if (!allowVerifyAttemptLocked(originPeerID, nowMs)) return false
        }

        val admitted = synchronized(lock) {
            if (event.id in seenValidIds) return true
            val ok = verifiedFilter.admit(event)
            if (ok) {
                seenValidIds.add(event.id)
                while (seenValidIds.size > MAX_TRACKED_IDS) {
                    seenValidIds.remove(seenValidIds.first())
                }
            }
            ok
        }
        if (!admitted) return false

        onAcceptedEvent(event)
        return true
    }

    /** Drops a deleted own post from the catch-up queue so newly seen peers will not receive it. */
    fun forgetOwnBroadcast(eventId: String) {
        val normId = eventId.trim().lowercase()
        if (normId.isEmpty()) return
        synchronized(lock) {
            recentOwnBroadcasts.removeAll { it.eventId.trim().lowercase() == normId }
        }
    }

    /** Clears all in-memory dedup, rate-limit, and recent-broadcast state (for Panic Wipe). */
    fun wipe() {
        synchronized(lock) {
            verifiedFilter = VerifiedEventFilter(
                capacity = MAX_TRACKED_IDS,
                verify = eventVerifier
            )
            seenValidIds.clear()
            verifyTimesByPeer.clear()
            recentOwnBroadcasts.clear()
        }
    }

    internal fun trackedRateLimitPeerCountForTest(): Int = synchronized(lock) { verifyTimesByPeer.size }

    private fun rememberOwnBroadcast(eventId: String, signedPacket: BitchatPacket, nowMs: Long) {
        synchronized(lock) {
            pruneRecentOwnLocked(nowMs)
            recentOwnBroadcasts.removeAll { it.eventId == eventId }
            recentOwnBroadcasts.add(RecentOwnBroadcast(eventId, signedPacket, nowMs))
            while (recentOwnBroadcasts.size > MAX_RECENT_OWN_EVENTS) {
                recentOwnBroadcasts.removeAt(0)
            }
        }
    }

    private fun pruneRecentOwnLocked(nowMs: Long) {
        val cutoff = nowMs - RECENT_OWN_MAX_AGE_MS
        recentOwnBroadcasts.removeAll { it.sentAtMs < cutoff }
    }

    private fun allowVerifyAttemptLocked(peerKey: String, nowMs: Long): Boolean {
        val cutoff = nowMs - RATE_WINDOW_MS
        val times = verifyTimesByPeer.getOrPut(peerKey) { ArrayList() }
        times.removeAll { it < cutoff }
        if (times.size >= MAX_VERIFY_PER_MIN_PER_PEER) return false
        times.add(nowMs)
        if (verifyTimesByPeer.size > MAX_TRACKED_PEERS) {
            verifyTimesByPeer.entries.removeAll { (_, list) ->
                list.removeAll { it < cutoff }
                list.isEmpty()
            }
            val iter = verifyTimesByPeer.entries.iterator()
            while (verifyTimesByPeer.size > MAX_TRACKED_PEERS && iter.hasNext()) {
                iter.next()
                iter.remove()
            }
        }
        return true
    }

    companion object {
        val NEARBY_FEED_TTL_HOPS: UByte = 3u
        const val MAX_PAYLOAD_BYTES: Int = 4 * 1024
        const val MAX_CONTENT_BYTES: Int = BoardWire.CONTENT_MAX_BYTES
        const val MAX_TAGS: Int = 32
        const val MAX_E_TAGS: Int = 4
        const val MAX_P_TAGS: Int = 16
        const val FUTURE_SLACK_SECONDS: Long = 300L
        const val MAX_EVENT_AGE_SECONDS: Long = BoardWire.MAX_LIFETIME_MS / 1000L
        const val MAX_VERIFY_PER_MIN_PER_PEER: Int = 10
        const val MAX_RECENT_OWN_EVENTS: Int = 8
        const val RECENT_OWN_MAX_AGE_MS: Long = 15L * 60L * 1000L

        private const val RATE_WINDOW_MS: Long = 60_000L
        private const val MAX_TRACKED_IDS: Int = 1024
        private const val MAX_TRACKED_PEERS: Int = 256
        private val HEX64 = Regex("^[0-9a-f]{64}$")
        private val HEX128 = Regex("^[0-9a-f]{128}$")
        private val ALLOWED_E_MARKERS = setOf("", "root", "reply", "mention")

        internal data class ValidatedReplyTags(
            val replyToId: String?,
            val rootId: String?,
            val replyToPubkey: String?
        )

        @Volatile
        private var shared: NearbyFeedService? = null

        @Volatile
        private var attachedHost: NearbyFeedMeshHost? = null

        fun setShared(service: NearbyFeedService?) {
            shared = service
        }

        fun tryGetShared(): NearbyFeedService? = shared

        fun attach(context: Context, host: NearbyFeedMeshHost): NearbyFeedService {
            AccountBinding.registerVerifier()
            val app = context.applicationContext
            attachedHost = host
            return synchronized(this) {
                shared ?: NearbyFeedService(
                    hostProvider = { attachedHost },
                    onAcceptedEvent = { ev -> FeedNetwork.ingestNearbyPost(app, ev) }
                ).also { shared = it }
            }
        }

        fun detach(host: NearbyFeedMeshHost) {
            if (attachedHost === host) attachedHost = null
        }

        /**
         * Validates tag structure and NIP-10 reply markers for a `0xB8` kind-1 note.
         * Returns `null` on any malformed tag, excessive `e`/`p` tags, invalid marker,
         * mention-only `e` tag without a reply target, or self-reply loop (`target == ev.id`).
         */
        internal fun validateTagsAndExtractReply(ev: NostrEvent): ValidatedReplyTags? {
            @Suppress("USELESS_ELVIS")
            val tags = ev.tags ?: return null
            if (tags.size > MAX_TAGS) return null
            var eCount = 0
            var pCount = 0
            var rootMarkerCount = 0
            var replyMarkerCount = 0
            for (tag in tags) {
                @Suppress("SENSELESS_COMPARISON")
                if (tag == null) return null
                for (entry in tag) {
                    @Suppress("SENSELESS_COMPARISON")
                    if (entry == null) return null
                }
                val key = tag.firstOrNull() ?: return null
                when (key) {
                    "e" -> {
                        eCount += 1
                        if (eCount > MAX_E_TAGS) return null
                        if (tag.size < 2) return null
                        val targetId = tag[1]
                        if (!HEX64.matches(targetId)) return null
                        if (targetId == ev.id) return null
                        if (tag.size >= 4) {
                            val marker = tag[3]
                            if (marker !in ALLOWED_E_MARKERS) return null
                            if (marker == "root") {
                                rootMarkerCount += 1
                                if (rootMarkerCount > 1) return null
                            } else if (marker == "reply") {
                                replyMarkerCount += 1
                                if (replyMarkerCount > 1) return null
                            }
                        }
                    }
                    "p" -> {
                        pCount += 1
                        if (pCount > MAX_P_TAGS) return null
                        if (tag.size < 2) return null
                        if (!HEX64.matches(tag[1])) return null
                    }
                }
            }
            if (eCount == 0) {
                return ValidatedReplyTags(replyToId = null, rootId = null, replyToPubkey = null)
            }
            val (replyToId, rootId, replyToPub) = FeedNetwork.parseTags(ev)
            if (replyToId == null || !HEX64.matches(replyToId) || replyToId == ev.id) return null
            if (rootId == null || !HEX64.matches(rootId) || rootId == ev.id) return null
            val cleanReplyToPub = replyToPub?.takeIf { HEX64.matches(it) }
            return ValidatedReplyTags(
                replyToId = replyToId,
                rootId = rootId,
                replyToPubkey = cleanReplyToPub
            )
        }

        internal fun parseStructurallyValidNote(
            rawPayload: ByteArray,
            nowSec: Long
        ): NostrEvent? {
            if (rawPayload.isEmpty() || rawPayload.size > MAX_PAYLOAD_BYTES) return null
            val text = decodeStrictUtf8(rawPayload) ?: return null
            val trimmedJson = text.trim()
            if (!trimmedJson.startsWith("{") || !trimmedJson.endsWith("}")) return null
            val ev = NostrEvent.fromJsonString(trimmedJson) ?: return null

            @Suppress("USELESS_ELVIS")
            val id = ev.id ?: return null
            @Suppress("USELESS_ELVIS")
            val pubkey = ev.pubkey ?: return null
            @Suppress("USELESS_ELVIS")
            val content = ev.content ?: return null
            val sig = ev.sig ?: return null

            if (!HEX64.matches(id)) return null
            if (!HEX64.matches(pubkey)) return null
            if (!HEX128.matches(sig)) return null
            if (ev.kind != NostrKind.TEXT_NOTE) return null
            if (validateTagsAndExtractReply(ev) == null) return null

            val trimmedContent = content.trim()
            if (trimmedContent.isEmpty()) return null
            if (trimmedContent.toByteArray(Charsets.UTF_8).size > MAX_CONTENT_BYTES) return null
            if (!PostFilter.isReadable(content)) return null
            if (ev.createdAt <= 0) return null
            if (ev.createdAt.toLong() > nowSec + FUTURE_SLACK_SECONDS) return null
            if (ev.createdAt.toLong() < nowSec - MAX_EVENT_AGE_SECONDS) return null
            return ev
        }

        private fun decodeStrictUtf8(bytes: ByteArray): String? = try {
            Charsets.UTF_8.newDecoder()
                .onMalformedInput(CodingErrorAction.REPORT)
                .onUnmappableCharacter(CodingErrorAction.REPORT)
                .decode(ByteBuffer.wrap(bytes))
                .toString()
        } catch (_: Exception) {
            null
        }

        private fun hexToBytes8(hex: String): ByteArray? {
            if (hex.length < 16) return null
            val out = ByteArray(8)
            for (i in 0 until 8) {
                val b = hex.substring(i * 2, i * 2 + 2).toIntOrNull(16) ?: return null
                out[i] = b.toByte()
            }
            return out
        }

        private fun bytesToHex(bytes: ByteArray): String =
            bytes.joinToString("") { "%02x".format(it) }
    }
}
