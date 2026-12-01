package com.bitchat.android.board

import android.content.Context
import com.bitchat.android.mesh.PeerInfo
import com.bitchat.android.model.BitchatFilePacket
import com.bitchat.android.model.RequestSyncPacket
import com.bitchat.android.protocol.BitchatPacket
import com.bitchat.android.protocol.MessageType
import com.bitchat.android.protocol.SpecialRecipients
import com.bitchat.android.sync.GCSFilter
import com.bitchat.android.sync.PacketIdUtil
import com.bitchat.android.sync.SyncDefaults
import com.bitchat.android.util.AppConstants
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.security.SecureRandom

/** What the board needs from the running mesh. Implemented by the mesh service. */
interface BoardMeshHost {
    val myPeerID: String
    fun signingPublicKey(): ByteArray?
    fun signData(data: ByteArray): ByteArray?
    fun signPacket(packet: BitchatPacket): BitchatPacket?
    fun broadcastPacket(packet: BitchatPacket)
    fun sendPacketDirected(packet: BitchatPacket, toPeerID: String): Boolean
    fun sendPublicMessage(text: String)

    /** Peers with a verified announce (any link state); used to attribute a signing key to a peer. */
    fun verifiedPeers(): List<PeerInfo>
    fun myNickname(): String
}

/**
 * Engine of the "Around you" board (`docs/BOARD_V1.md`): receives `0x23` board packets and stock
 * public mesh messages, keeps them in [BoardStore], serves and requests board sync, and posts.
 * No UI. Never logs text or keys.
 */
class BoardService(
    val store: BoardStore,
    private val hostProvider: () -> BoardMeshHost?,
    private val scope: CoroutineScope = CoroutineScope(Dispatchers.IO + SupervisorJob()),
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val random: SecureRandom = SecureRandom(),
    private val replyPacingMs: Long = REPLY_PACING_MS
) {
    private val lock = Any()
    private val boardPeers = LinkedHashMap<String, Long>() // peerID -> last evidence
    private val lastReplyToPeerMs = HashMap<String, Long>()
    private val lastRequestToPeerMs = HashMap<String, Long>()
    private val inboundBroadcastTimes = LinkedHashMap<String, ArrayDeque<Long>>(MAX_PACKET_RATE_PEERS, 0.75f, true)
    private val inboundSyncTimes = LinkedHashMap<String, ArrayDeque<Long>>(MAX_PACKET_RATE_PEERS, 0.75f, true)
    private var periodicJob: Job? = null

    /** Live items, newest first. */
    val items: StateFlow<List<BoardItem>> get() = store.items

    fun start() {
        store.refresh(clock())
        synchronized(lock) {
            if (periodicJob?.isActive == true) return
            periodicJob = scope.launch {
                while (isActive) {
                    delay(SYNC_INTERVAL_MS)
                    runCatching {
                        store.sweep(clock())
                        syncWithNeighbours()
                    }
                }
            }
        }
    }

    fun stop() {
        synchronized(lock) {
            periodicJob?.cancel()
            periodicJob = null
        }
    }

    /** Clears all persisted board items, tombstones, and peer/rate maps. */
    fun wipeAll() {
        synchronized(lock) {
            boardPeers.clear()
            lastReplyToPeerMs.clear()
            lastRequestToPeerMs.clear()
            inboundBroadcastTimes.clear()
            inboundSyncTimes.clear()
        }
        store.wipeAll()
    }

    // ----------------------------------------------------------------------------- receiving

    /**
     * Handles a received `0x23` packet. Returns true only if it is valid and worth relaying;
     * anything that fails a check is dropped and never relayed.
     */
    fun handleBoardPacket(packet: BitchatPacket, fromPeerID: String): Boolean {
        val recipient = packet.recipientID
        if (recipient != null && !recipient.contentEquals(SpecialRecipients.BROADCAST)) return false
        val now = clock()
        if (!allowInboundPacket(fromPeerID, isSyncReply = packet.ttl == 0u.toUByte(), nowMs = now)) {
            return false
        }
        val host = hostProvider()
        val payload = BoardWire.decode(packet.payload) ?: return false
        if (!payload.verifySignature()) return false
        val encoded = packet.toBinaryData(padding = false) ?: return false
        val author = attribute(host, payload.authorSigningKey)

        return when (payload) {
            is BoardWire.Post -> {
                val isOwn = host != null && host.signingPublicKey()?.contentEquals(payload.authorSigningKey) == true
                val result = store.ingestPost(
                    post = payload,
                    packetBytes = encoded,
                    senderPeer = if (isOwn) host?.myPeerID else author?.id,
                    accountKey = author?.boundNostrPubkeyHex,
                    isOwn = isOwn,
                    nowMs = now
                )
                val ok = result != IngestResult.REJECTED
                if (ok && author != null) noteBoardPeer(author.id, now)
                ok
            }
            is BoardWire.Tombstone -> {
                val result = store.ingestTombstone(payload, encoded, now)
                val ok = result == IngestResult.ACCEPTED || result == IngestResult.DUPLICATE
                if (ok && author != null) noteBoardPeer(author.id, now)
                ok
            }
        }
    }

    /**
     * Records a public mesh message heard from [peer] (any bitchat client). The caller has already
     * dropped unverified senders and our own packets.
     */
    fun onPublicMessage(packet: BitchatPacket, peer: PeerInfo): IngestResult {
        if (packet.type != MessageType.MESSAGE.value) return IngestResult.REJECTED
        val recipient = packet.recipientID
        if (recipient != null && !recipient.contentEquals(SpecialRecipients.BROADCAST)) return IngestResult.REJECTED
        if (!peer.isVerifiedNickname) return IngestResult.REJECTED
        if (packet.payload.size > BoardLimits.MAX_PUBLIC_TEXT_BYTES) return IngestResult.REJECTED
        // File, image and voice messages ride the same type; they are not board text.
        if (BitchatFilePacket.decode(packet.payload) != null) return IngestResult.REJECTED
        val text = strictUtf8(packet.payload) ?: return IngestResult.REJECTED
        val ts = packet.timestamp
        val created = if (ts > Long.MAX_VALUE.toULong()) clock() else ts.toLong()
        return store.ingestPublic(
            packetIdHex = PacketIdUtil.computeIdHex(packet),
            senderPeer = peer.id,
            nickname = peer.nickname,
            accountKey = peer.boundNostrPubkeyHex,
            text = text,
            createdAtMs = created,
            nowMs = clock()
        )
    }

    // ------------------------------------------------------------------------------- posting

    /** Signs and sends a board packet and a public mesh message; the local list shows one item. Returns false if nothing was sent. */
    fun post(text: String): Boolean {
        val host = hostProvider() ?: return false
        val trimmed = text.trim()
        if (trimmed.isEmpty() || trimmed.toByteArray(Charsets.UTF_8).size > BoardWire.CONTENT_MAX_BYTES) return false
        val key = host.signingPublicKey() ?: return false
        if (key.size != BoardWire.SIGNING_KEY_LENGTH) return false

        var nickname = host.myNickname()
        while (nickname.toByteArray(Charsets.UTF_8).size > BoardWire.NICKNAME_MAX_BYTES) {
            nickname = nickname.dropLast(1)
        }
        val now = clock()
        val postId = ByteArray(BoardWire.POST_ID_LENGTH).also { random.nextBytes(it) }
        val expires = now + BoardWire.MAX_LIFETIME_MS
        val toSign = BoardWire.postSigningBytes(postId, "", trimmed, key, nickname, now, expires, 0)
        val signature = host.signData(toSign) ?: return false
        val post = BoardWire.Post(postId, "", trimmed, key, nickname, now, expires, 0, signature)
        if (!post.verifySignature()) return false // never send something we would reject ourselves

        val packet = BitchatPacket(
            version = 1u,
            type = BOARD_POST_TYPE,
            senderID = peerIdBytes(host.myPeerID),
            recipientID = null,
            timestamp = now.toULong(),
            payload = post.encode(),
            signature = null,
            ttl = AppConstants.MESSAGE_TTL_HOPS
        )
        val signed = host.signPacket(packet) ?: return false
        val encoded = signed.toBinaryData(padding = false) ?: return false
        val ownAccount = com.bitchat.android.feed.FeedAccount.state.value.publicKeyHex?.lowercase()
        if (store.ingestPost(post, encoded, host.myPeerID, ownAccount, true, now) != IngestResult.ACCEPTED) return false
        host.broadcastPacket(signed)
        host.sendPublicMessage(trimmed)
        return true
    }

    /** Signs and sends a tombstone for one of our own posts (item id from [BoardItem.id]). */
    fun deletePost(itemId: String): Boolean {
        val now = clock()
        val host = hostProvider() ?: return store.deleteOwnPostLocally(itemId, now)
        val (postId, authorKey) = store.ownPost(itemId) ?: return false
        val signature = host.signData(BoardWire.tombstoneSigningBytes(postId, now)) ?: return false
        val tombstone = BoardWire.Tombstone(postId, authorKey, now, signature)
        if (!tombstone.verifySignature()) return false
        val packet = BitchatPacket(
            version = 1u,
            type = BOARD_POST_TYPE,
            senderID = peerIdBytes(host.myPeerID),
            recipientID = null,
            timestamp = now.toULong(),
            payload = tombstone.encode(),
            signature = null,
            ttl = AppConstants.MESSAGE_TTL_HOPS
        )
        val signed = host.signPacket(packet) ?: return false
        val encoded = signed.toBinaryData(padding = false) ?: return false
        if (store.ingestTombstone(tombstone, encoded, now) != IngestResult.ACCEPTED) return false
        host.broadcastPacket(signed)
        return true
    }

    // ------------------------------------------------------------------------------------ sync

    /** True once [peerID] has shown it speaks board (a valid `0x23` from it, or a board request). */
    fun hasBoardEvidence(peerID: String): Boolean = synchronized(lock) { boardPeers.containsKey(peerID) }

    private fun noteBoardPeer(peerID: String, nowMs: Long) {
        synchronized(lock) {
            boardPeers.remove(peerID)
            boardPeers[peerID] = nowMs
            while (boardPeers.size > MAX_EVIDENCE_PEERS) {
                boardPeers.remove(boardPeers.keys.first())
            }
        }
    }

    /**
     * Answers a board-type sync request. At most one reply per peer per 30 s and at most
     * [MAX_REPLY_PACKETS] packets; returns the number of packets sent (0 if rate limited).
     */
    fun handleBoardSyncRequest(fromPeerID: String, request: RequestSyncPacket): Int {
        if (!request.wantsBoard || request.m <= 0L) return 0
        val host = hostProvider() ?: return 0
        val now = clock()
        noteBoardPeer(fromPeerID, now) // a board request is evidence the peer speaks board
        synchronized(lock) {
            val last = lastReplyToPeerMs[fromPeerID]
            if (last != null && now - last < REPLY_MIN_INTERVAL_MS) return 0
            lastReplyToPeerMs[fromPeerID] = now
            trimMap(lastReplyToPeerMs)
        }
        val sorted = try {
            GCSFilter.decodeToSortedSet(request.p, request.m, request.data)
        } catch (_: Exception) {
            return 0
        }
        fun mightContain(id: ByteArray): Boolean {
            val v = GCSFilter.h64(id) % request.m
            val nonZero = if (v == 0L) 1L else v
            return GCSFilter.contains(sorted, nonZero)
        }
        val missing = ArrayList<BitchatPacket>()
        for (bytes in store.syncPackets(now)) {
            if (missing.size >= MAX_REPLY_PACKETS) break
            val pkt = BitchatPacket.fromBinaryData(bytes) ?: continue
            if (!mightContain(PacketIdUtil.computeIdBytes(pkt))) {
                missing += pkt.copy(ttl = AppConstants.SYNC_TTL_HOPS)
            }
        }
        if (missing.isEmpty()) return 0
        scope.launch {
            missing.forEachIndexed { i, pkt ->
                if (i > 0 && replyPacingMs > 0) delay(replyPacingMs)
                host.sendPacketDirected(pkt, fromPeerID)
            }
        }
        return missing.size
    }

    /** Sends a board request to every direct neighbour known to speak board. Returns how many. */
    fun syncWithNeighbours(): Int {
        val host = hostProvider() ?: return 0
        var sent = 0
        for (peer in host.verifiedPeers()) {
            if (requestBoardSync(host, peer)) sent++
        }
        return sent
    }

    /**
     * Sends a board-type sync request directly to [peerID], but only if it is a connected direct
     * neighbour with board evidence. Never a broadcast: a stock Android peer would answer a request
     * it cannot read with its whole normal message set.
     */
    fun requestBoardSync(peerID: String): Boolean {
        val host = hostProvider() ?: return false
        val peer = host.verifiedPeers().firstOrNull { it.id == peerID } ?: return false
        return requestBoardSync(host, peer)
    }

    private fun requestBoardSync(host: BoardMeshHost, peer: PeerInfo): Boolean {
        if (!peer.isConnected || !peer.isDirectConnection) return false
        if (!hasBoardEvidence(peer.id)) return false
        val now = clock()
        synchronized(lock) {
            val last = lastRequestToPeerMs[peer.id]
            if (last != null && now - last < REPLY_MIN_INTERVAL_MS) return false
            lastRequestToPeerMs[peer.id] = now
            trimMap(lastRequestToPeerMs)
        }
        val ids = store.syncPackets(now).mapNotNull { BitchatPacket.fromBinaryData(it) }
            .map { PacketIdUtil.computeIdBytes(it) }
        val filter = GCSFilter.buildFilter(ids, SyncDefaults.DEFAULT_FILTER_BYTES, SyncDefaults.DEFAULT_FPR_PERCENT / 100.0)
        val payload = RequestSyncPacket(
            p = filter.p,
            m = filter.m.coerceAtLeast(1),
            data = filter.data,
            types = RequestSyncPacket.TYPE_BOARD
        ).encode()
        val packet = BitchatPacket(
            version = 1u,
            type = MessageType.REQUEST_SYNC.value,
            senderID = peerIdBytes(host.myPeerID),
            recipientID = peerIdBytes(peer.id),
            timestamp = now.toULong(),
            payload = payload,
            signature = null,
            ttl = AppConstants.SYNC_TTL_HOPS
        )
        val signed = host.signPacket(packet) ?: return false
        return host.sendPacketDirected(signed, peer.id)
    }

    // --------------------------------------------------------------------------------- helpers

    /** The verified peer whose announce carries [signingKey], if any. */
    private fun attribute(host: BoardMeshHost?, signingKey: ByteArray): PeerInfo? =
        host?.verifiedPeers()?.firstOrNull { it.signingPublicKey?.contentEquals(signingKey) == true }

    private fun trimMap(map: HashMap<String, Long>) {
        if (map.size > MAX_EVIDENCE_PEERS * 2) {
            val cutoff = clock() - REPLY_MIN_INTERVAL_MS
            map.entries.removeAll { it.value < cutoff }
        }
    }

    private fun allowInboundPacket(fromPeerID: String, isSyncReply: Boolean, nowMs: Long): Boolean = synchronized(lock) {
        val key = fromPeerID.trim().lowercase()
        if (key.isEmpty()) return@synchronized false
        val table = if (isSyncReply) inboundSyncTimes else inboundBroadcastTimes
        val maxInWindow = if (isSyncReply) MAX_SYNC_PACKETS_PER_WINDOW else MAX_BROADCAST_PACKETS_PER_WINDOW
        val windowStart = nowMs - PACKET_RATE_WINDOW_MS
        val deque = table.getOrPut(key) { ArrayDeque() }
        while (deque.isNotEmpty() && deque.first() < windowStart) {
            deque.removeFirst()
        }
        if (deque.size >= maxInWindow) return@synchronized false
        deque.addLast(nowMs)
        while (table.size > MAX_PACKET_RATE_PEERS) {
            val eldest = table.entries.firstOrNull()?.key ?: break
            table.remove(eldest)
        }
        true
    }

    private fun peerIdBytes(hex: String): ByteArray {
        val out = ByteArray(8)
        var i = 0
        while (i < 8 && i * 2 + 2 <= hex.length) {
            out[i] = hex.substring(i * 2, i * 2 + 2).toIntOrNull(16)?.toByte() ?: 0
            i++
        }
        return out
    }

    private fun strictUtf8(bytes: ByteArray): String? = try {
        Charsets.UTF_8.newDecoder()
            .onMalformedInput(java.nio.charset.CodingErrorAction.REPORT)
            .onUnmappableCharacter(java.nio.charset.CodingErrorAction.REPORT)
            .decode(java.nio.ByteBuffer.wrap(bytes))
            .toString()
    } catch (_: java.nio.charset.CharacterCodingException) {
        null
    }

    companion object {
        val BOARD_POST_TYPE: UByte = 0x23u
        const val SYNC_INTERVAL_MS = 60_000L
        const val REPLY_MIN_INTERVAL_MS = 30_000L
        const val REPLY_PACING_MS = 20L
        const val MAX_REPLY_PACKETS = 200
        const val PACKET_RATE_WINDOW_MS = 10_000L
        const val MAX_BROADCAST_PACKETS_PER_WINDOW = 30
        const val MAX_SYNC_PACKETS_PER_WINDOW = MAX_REPLY_PACKETS + 10
        private const val MAX_PACKET_RATE_PEERS = 256
        private const val MAX_EVIDENCE_PEERS = 64

        @Volatile
        private var shared: BoardService? = null

        @Volatile
        private var attachedHost: BoardMeshHost? = null

        fun setShared(service: BoardService?) {
            shared = service
        }

        fun tryGetShared(): BoardService? = shared

        /**
         * Points the one shared service (and its one store) at the running mesh. A recreated mesh
         * service calls this again; the store and its flow are kept.
         */
        fun attach(context: Context, host: BoardMeshHost): BoardService {
            attachedHost = host
            return synchronized(this) {
                shared ?: BoardService(BoardStore.open(context), { attachedHost }).also { shared = it }
            }
        }

        /** Detaches [host] when the mesh service that owns it stops, if it is still the attached one. */
        fun detach(host: BoardMeshHost) {
            if (attachedHost === host) attachedHost = null
        }

        /**
         * Deletes own board posts matching [predicate] even when Nearby is off (through the live
         * shared service when detached, or directly from `board.db` if the mesh has not started
         * in this process).
         */
        fun deleteMatchingOwnPosts(context: Context, predicate: (BoardItem) -> Boolean): Int {
            shared?.let { return deleteThroughLive(it, predicate) }
            val app = context.applicationContext
            // Same lock as attach(), so the mesh can't open its own store while this one deletes.
            return synchronized(this) {
                shared?.let { return@synchronized deleteThroughLive(it, predicate) }
                if (!app.getDatabasePath("board.db").exists()) return@synchronized 0
                val store = BoardStore.open(app)
                try {
                    val now = System.currentTimeMillis()
                    var removed = 0
                    store.currentItems(now)
                        .filter { it.isOwn && predicate(it) }
                        .forEach { if (store.deleteOwnPostLocally(it.id, now)) removed++ }
                    removed
                } finally {
                    runCatching { store.close() }
                }
            }
        }

        private fun deleteThroughLive(live: BoardService, predicate: (BoardItem) -> Boolean): Int {
            var removed = 0
            live.items.value
                .filter { it.isOwn && predicate(it) }
                .forEach { if (runCatching { live.deletePost(it.id) }.getOrDefault(false)) removed++ }
            return removed
        }

        /** Wipes board.db and in-memory peer/rate maps on Panic Wipe or Remove Account. */
        fun wipeForPanic(context: Context) {
            val existing = shared
            if (existing != null) {
                existing.wipeAll()
            } else {
                try {
                    context.applicationContext.deleteDatabase("board.db")
                } catch (_: Exception) {
                }
            }
        }
    }
}
