package app.kyrn.link.crypto

import java.io.Closeable
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

class LinkHandshakeThrottle(
    private val clockMs: () -> Long = { System.nanoTime() / 1_000_000L },
    private val maxHandshakesPerSec: Int = DEFAULT_MAX_HANDSHAKES_PER_SEC,
    private val maxConcurrentHandshakes: Int = DEFAULT_MAX_CONCURRENT_HANDSHAKES,
    private val maxConcurrentLinks: Int = DEFAULT_MAX_CONCURRENT_LINKS,
    private val perPeerCooldownMs: Long = DEFAULT_PER_PEER_COOLDOWN_MS,
    private val maxTrackedPeers: Int = DEFAULT_MAX_TRACKED_PEERS
) {
    init {
        require(maxHandshakesPerSec >= 1) { "maxHandshakesPerSec must be >= 1" }
        require(maxConcurrentHandshakes >= 1) { "maxConcurrentHandshakes must be >= 1" }
        require(maxConcurrentLinks >= 1) { "maxConcurrentLinks must be >= 1" }
        require(perPeerCooldownMs >= 0L) { "perPeerCooldownMs must be >= 0" }
        require(maxTrackedPeers >= 1) { "maxTrackedPeers must be >= 1" }
    }

    private data class PeerEntry(
        var inFlightHandshakes: Int = 0,
        var openLinks: Int = 0,
        var consecutiveFailures: Int = 0,
        var hasCooldown: Boolean = false,
        var nextAllowedHandshakeAtMs: Long = 0L,
        var lastTouchedAtMs: Long = 0L
    ) {
        val isIdle: Boolean
            get() = inFlightHandshakes == 0 && openLinks == 0
    }

    inner class HandshakePermit internal constructor(
        private val normalizedPeerKey: String,
        private val issuedGeneration: Long
    ) : Closeable {
        private val released = AtomicBoolean(false)

        fun release(succeeded: Boolean) {
            if (released.compareAndSet(false, true)) {
                releaseHandshakeInternal(normalizedPeerKey, succeeded, issuedGeneration)
            }
        }

        override fun close() {
            release(succeeded = false)
        }
    }

    inner class LinkPermit internal constructor(
        private val normalizedPeerKey: String,
        private val issuedGeneration: Long
    ) : Closeable {
        private val released = AtomicBoolean(false)

        override fun close() {
            if (released.compareAndSet(false, true)) {
                releaseLinkInternal(normalizedPeerKey, issuedGeneration)
            }
        }
    }

    private val lock = Any()
    private val peers = LinkedHashMap<String, PeerEntry>(32, 0.75f, true)
    private val handshakeWindow = ArrayDeque<Long>(maxHandshakesPerSec + 1)
    private var activeHandshakes = 0
    private var activeLinks = 0
    private var generation = 0L

    fun acquireHandshakePermit(peerKey: String): HandshakePermit? {
        val normalized = normalizePeerKey(peerKey) ?: return null
        val gen = synchronized(lock) {
            tryAcquireHandshakeLocked(normalized)
        } ?: return null
        return HandshakePermit(normalized, gen)
    }

    fun canAttemptHandshake(peerKey: String): Boolean {
        val normalized = normalizePeerKey(peerKey) ?: return false
        return synchronized(lock) {
            val now = clockMs()
            pruneWindowLocked(now)
            if (activeHandshakes >= maxConcurrentHandshakes) return@synchronized false
            if (handshakeWindow.size >= maxHandshakesPerSec) return@synchronized false
            val existing = peers[normalized] ?: return@synchronized true
            if (existing.inFlightHandshakes > 0) return@synchronized false
            !(existing.hasCooldown && now - existing.nextAllowedHandshakeAtMs < 0L)
        }
    }

    fun acquireLinkPermit(peerKey: String): LinkPermit? {
        val normalized = normalizePeerKey(peerKey) ?: return null
        val gen = synchronized(lock) {
            tryAcquireLinkLocked(normalized)
        } ?: return null
        return LinkPermit(normalized, gen)
    }

    fun currentGeneration(): Long = synchronized(lock) { generation }

    fun recordFailure(peerKey: String, expectedGeneration: Long) {
        val normalized = normalizePeerKey(peerKey) ?: return
        synchronized(lock) {
            if (generation != expectedGeneration) return
            val now = clockMs()
            val entry = peers[normalized] ?: run {
                if (!ensureCapacityForNewPeerLocked(now)) return
                PeerEntry(lastTouchedAtMs = now).also { peers[normalized] = it }
            }
            entry.lastTouchedAtMs = now
            applyFailureBackoffLocked(entry, now)
        }
    }

    fun recordHelloVerified(peerKey: String, expectedGeneration: Long) {
        val normalized = normalizePeerKey(peerKey) ?: return
        synchronized(lock) {
            if (generation != expectedGeneration) return
            val entry = peers[normalized] ?: return
            val now = clockMs()
            entry.consecutiveFailures = 0
            entry.lastTouchedAtMs = now
            extendCooldownLocked(entry, now + perPeerCooldownMs)
        }
    }

    fun clear() {
        synchronized(lock) {
            generation++
            peers.clear()
            handshakeWindow.clear()
            activeHandshakes = 0
            activeLinks = 0
        }
    }

    fun trackedPeerCount(): Int = synchronized(lock) { peers.size }

    fun activeHandshakeCount(): Int = synchronized(lock) { activeHandshakes }

    fun activeLinkCount(): Int = synchronized(lock) { activeLinks }

    private fun tryAcquireHandshakeLocked(normalizedPeerKey: String): Long? {
        val now = clockMs()
        pruneWindowLocked(now)

        if (activeHandshakes >= maxConcurrentHandshakes) return null
        if (handshakeWindow.size >= maxHandshakesPerSec) return null

        val existing = peers[normalizedPeerKey]
        if (existing != null) {
            if (existing.inFlightHandshakes > 0) return null
            if (existing.hasCooldown && now - existing.nextAllowedHandshakeAtMs < 0L) return null
        } else if (!ensureCapacityForNewPeerLocked(now)) {
            return null
        }

        val entry = existing ?: PeerEntry(lastTouchedAtMs = now).also { peers[normalizedPeerKey] = it }
        entry.inFlightHandshakes++
        entry.lastTouchedAtMs = now
        entry.hasCooldown = true
        entry.nextAllowedHandshakeAtMs = now + perPeerCooldownMs
        activeHandshakes++
        handshakeWindow.addLast(now)
        return generation
    }

    private fun releaseHandshakeInternal(normalizedPeerKey: String, succeeded: Boolean, issuedGeneration: Long) {
        synchronized(lock) {
            if (generation != issuedGeneration) return
            releaseHandshakeLocked(normalizedPeerKey, succeeded)
        }
    }

    private fun releaseHandshakeLocked(normalizedPeerKey: String, succeeded: Boolean) {
        val entry = peers[normalizedPeerKey] ?: return
        if (entry.inFlightHandshakes <= 0) return

        val now = clockMs()
        entry.inFlightHandshakes--
        if (activeHandshakes > 0) {
            activeHandshakes--
        }
        entry.lastTouchedAtMs = now

        if (succeeded) {
            extendCooldownLocked(entry, now + perPeerCooldownMs)
        } else {
            applyFailureBackoffLocked(entry, now)
        }
    }

    private fun applyFailureBackoffLocked(entry: PeerEntry, now: Long) {
        val failures = (entry.consecutiveFailures + 1).coerceAtMost(MAX_FAILURE_BACKOFF_STEP)
        entry.consecutiveFailures = failures
        extendCooldownLocked(entry, now + failureBackoffMs(failures))
    }

    private fun extendCooldownLocked(entry: PeerEntry, targetAtMs: Long) {
        if (!entry.hasCooldown || targetAtMs - entry.nextAllowedHandshakeAtMs > 0L) {
            entry.hasCooldown = true
            entry.nextAllowedHandshakeAtMs = targetAtMs
        }
    }

    private fun tryAcquireLinkLocked(normalizedPeerKey: String): Long? {
        if (activeLinks >= maxConcurrentLinks) return null

        val now = clockMs()
        val existing = peers[normalizedPeerKey]
        if (existing != null) {
            if (existing.openLinks >= MAX_CONCURRENT_LINKS_PER_PEER) return null
        } else if (!ensureCapacityForNewPeerLocked(now)) {
            return null
        }

        val entry = existing ?: PeerEntry(lastTouchedAtMs = now).also { peers[normalizedPeerKey] = it }
        entry.openLinks++
        entry.lastTouchedAtMs = now
        activeLinks++
        return generation
    }

    private fun releaseLinkInternal(normalizedPeerKey: String, issuedGeneration: Long) {
        synchronized(lock) {
            if (generation != issuedGeneration) return
            releaseLinkLocked(normalizedPeerKey)
        }
    }

    private fun releaseLinkLocked(normalizedPeerKey: String) {
        val entry = peers[normalizedPeerKey] ?: return
        if (entry.openLinks <= 0) return

        entry.openLinks--
        if (activeLinks > 0) {
            activeLinks--
        }
        entry.lastTouchedAtMs = clockMs()
    }

    private fun pruneWindowLocked(nowMs: Long) {
        while (handshakeWindow.isNotEmpty()) {
            val oldest = handshakeWindow.first()
            if (nowMs - oldest >= RATE_WINDOW_MS) {
                handshakeWindow.removeFirst()
            } else {
                break
            }
        }
    }

    private fun ensureCapacityForNewPeerLocked(nowMs: Long): Boolean {
        if (peers.size < maxTrackedPeers) return true
        val expiredIter = peers.entries.iterator()
        while (expiredIter.hasNext()) {
            val candidate = expiredIter.next()
            val entry = candidate.value
            if (entry.isIdle && (!entry.hasCooldown || nowMs - entry.nextAllowedHandshakeAtMs >= 0L)) {
                expiredIter.remove()
                return true
            }
        }
        val idleIter = peers.entries.iterator()
        while (idleIter.hasNext()) {
            val candidate = idleIter.next()
            if (candidate.value.isIdle) {
                idleIter.remove()
                return true
            }
        }
        return false
    }

    private fun failureBackoffMs(consecutiveFailures: Int): Long = when (consecutiveFailures) {
        1 -> FAILURE_BACKOFF_1_MS
        2 -> FAILURE_BACKOFF_2_MS
        else -> FAILURE_BACKOFF_3_MS
    }

    private fun normalizePeerKey(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed.length > MAX_PEER_KEY_CHARS) return null
        return trimmed.lowercase(Locale.US)
    }

    companion object {
        const val DEFAULT_MAX_HANDSHAKES_PER_SEC = 4
        const val DEFAULT_MAX_CONCURRENT_HANDSHAKES = 2
        const val DEFAULT_MAX_CONCURRENT_LINKS = 4
        const val DEFAULT_PER_PEER_COOLDOWN_MS = 5_000L
        const val DEFAULT_MAX_TRACKED_PEERS = 128

        const val RATE_WINDOW_MS = 1_000L
        const val FAILURE_BACKOFF_1_MS = 5_000L
        const val FAILURE_BACKOFF_2_MS = 15_000L
        const val FAILURE_BACKOFF_3_MS = 60_000L

        private const val MAX_FAILURE_BACKOFF_STEP = 3
        private const val MAX_CONCURRENT_LINKS_PER_PEER = 1
        private const val MAX_PEER_KEY_CHARS = 128
    }
}
