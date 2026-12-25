package app.kyrn.services

import java.security.MessageDigest

class SimpleSpamGuard(
    private val maxPeers: Int = DEFAULT_MAX_PEERS,
    private val maxRecentHashes: Int = DEFAULT_MAX_RECENT_HASHES,
    private val maxTokens: Double = DEFAULT_MAX_TOKENS,
    private val refillPerSecond: Double = DEFAULT_REFILL_PER_SECOND,
    private val duplicateWindowMs: Long = DEFAULT_DUPLICATE_WINDOW_MS,
    private val maxPayloadBytesForHash: Int = DEFAULT_MAX_PAYLOAD_BYTES_FOR_HASH,
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L }
) {
    private data class Bucket(var tokens: Double, var lastMs: Long)

    private val lock = Any()
    private val buckets = object : LinkedHashMap<String, Bucket>(64, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Bucket>?): Boolean =
            size > maxPeers
    }
    private val recentHashes = object : LinkedHashMap<String, Long>(128, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Long>?): Boolean =
            size > maxRecentHashes
    }

    init {
        require(maxPeers > 0) { "maxPeers must be positive" }
        require(maxRecentHashes > 0) { "maxRecentHashes must be positive" }
        require(maxTokens >= 1.0) { "maxTokens must be >= 1" }
        require(refillPerSecond >= 0.0) { "refillPerSecond must be >= 0" }
        require(maxPayloadBytesForHash > 0) { "maxPayloadBytesForHash must be positive" }
    }

    fun allow(peerId: String, content: String): Boolean {
        val normPeer = peerId.trim().lowercase().take(MAX_PEER_ID_CHARS)
        if (normPeer.isEmpty() || content.isEmpty()) return false
        if (content.length > maxPayloadBytesForHash) return false
        val encoded = content.toByteArray(Charsets.UTF_8)
        if (encoded.size > maxPayloadBytesForHash) return false
        val now = clockMs()
        val digestKey = peerContentHash(normPeer, encoded)

        return synchronized(lock) {
            val prevSeen = recentHashes[digestKey]
            if (prevSeen != null && now >= prevSeen && now - prevSeen < duplicateWindowMs) {
                return@synchronized false
            }

            val bucket = buckets[normPeer]
            val currentTokens = if (bucket == null) {
                maxTokens
            } else {
                val elapsedSec = ((now - bucket.lastMs).coerceAtLeast(0L)) / 1000.0
                (bucket.tokens + elapsedSec * refillPerSecond).coerceAtMost(maxTokens)
            }
            if (currentTokens < 1.0) {
                if (bucket != null) {
                    bucket.tokens = currentTokens
                    bucket.lastMs = now
                }
                return@synchronized false
            }

            val updated = bucket ?: Bucket(currentTokens, now)
            updated.tokens = currentTokens - 1.0
            updated.lastMs = now
            buckets[normPeer] = updated
            recentHashes[digestKey] = now
            true
        }
    }

    fun reset() = synchronized(lock) {
        buckets.clear()
        recentHashes.clear()
    }

    internal fun trackedPeerCount(): Int = synchronized(lock) { buckets.size }
    internal fun trackedHashCount(): Int = synchronized(lock) { recentHashes.size }

    private fun peerContentHash(peerId: String, payload: ByteArray): String {
        val md = MessageDigest.getInstance("SHA-256")
        md.update(peerId.toByteArray(Charsets.UTF_8))
        md.update(0.toByte())
        md.update(payload)
        val digest = md.digest()
        return buildString(32) {
            for (i in 0 until 16) {
                val v = digest[i].toInt() and 0xFF
                append(HEX[v ushr 4])
                append(HEX[v and 0x0F])
            }
        }
    }

    companion object {
        const val DEFAULT_MAX_PEERS = 512
        const val DEFAULT_MAX_RECENT_HASHES = 1_024
        const val DEFAULT_MAX_TOKENS = 6.0
        const val DEFAULT_REFILL_PER_SECOND = 1.0
        const val DEFAULT_DUPLICATE_WINDOW_MS = 30_000L
        const val DEFAULT_MAX_PAYLOAD_BYTES_FOR_HASH = 16 * 1024
        private const val MAX_PEER_ID_CHARS = 128
        private const val HEX = "0123456789abcdef"

        val shared: SimpleSpamGuard = SimpleSpamGuard()
    }
}
