// Portions ported from bitchat (iOS), released under the Unlicense; distributed here under GPL-3.0.
package com.bitchat.android.courier

import com.bitchat.android.protocol.CourierEnvelope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import java.security.MessageDigest

/**
 * Trust tier for carried courier mail:
 * - [FAVORITE]: mutual bitchat favorite or mutual Nostr follow (`5` max per depositor, never
 *   evicted to make room for verified-tier mail).
 * - [VERIFIED]: verified nearby peer (`2` max per depositor, shared pool capped at `20`).
 */
enum class CourierDepositTier {
    FAVORITE,
    VERIFIED
}

/**
 * Holds opaque sealed [CourierEnvelope]s carried on behalf of offline third parties with bounded
 * quotas, trust-tier eviction, binary spray-and-wait copy budgets, and SQLite durability.
 */
class CourierStore(
    private val database: CourierDatabase? = null,
    private val clock: () -> Long = { System.currentTimeMillis() }
) {
    private data class StoredEnvelope(
        val ciphertextHash: String,
        val recipientTag: ByteArray,
        val expiryMs: Long,
        val ciphertext: ByteArray,
        val depositorNoiseKey: ByteArray,
        val storedAtMs: Long,
        var tier: CourierDepositTier,
        var copies: Int,
        val sprayedToHex: MutableSet<String> = LinkedHashSet(),
        var lastRemoteHandoverMs: Long? = null,
        var lastBridgePublishMs: Long? = null,
        val prekeyID: UInt? = null
    ) {
        fun toEnvelope(): CourierEnvelope = CourierEnvelope(
            recipientTag = recipientTag.copyOf(),
            expiry = expiryMs.coerceAtLeast(0L).toULong(),
            ciphertext = ciphertext.copyOf(),
            copies = copies,
            prekeyID = prekeyID
        )

        fun toRow() = CourierDatabase.StoredEnvelopeRow(
            ciphertextHash = ciphertextHash,
            recipientTag = recipientTag,
            expiryMs = expiryMs,
            ciphertext = ciphertext,
            depositorNoiseKey = depositorNoiseKey,
            storedAtMs = storedAtMs,
            tier = tier,
            copies = copies,
            sprayedToHex = sprayedToHex,
            lastRemoteHandoverMs = lastRemoteHandoverMs,
            lastBridgePublishMs = lastBridgePublishMs,
            prekeyID = prekeyID
        )
    }

    private val lock = Any()
    private val envelopes = ArrayList<StoredEnvelope>()
    private val _carriedCount = MutableStateFlow(0)
    val carriedCount: StateFlow<Int> = _carriedCount.asStateFlow()

    val isEmpty: Boolean
        get() = synchronized(lock) { envelopes.isEmpty() }

    init {
        val nowMs = clock()
        val expiredHashes = mutableListOf<String>()
        database?.loadAllCarriedEnvelopes()?.forEach { row ->
            val stored = StoredEnvelope(
                ciphertextHash = row.ciphertextHash,
                recipientTag = row.recipientTag,
                expiryMs = row.expiryMs,
                ciphertext = row.ciphertext,
                depositorNoiseKey = row.depositorNoiseKey,
                storedAtMs = row.storedAtMs,
                tier = row.tier,
                copies = row.copies.coerceIn(1, CourierEnvelope.MAX_COPIES),
                sprayedToHex = row.sprayedToHex.toMutableSet(),
                lastRemoteHandoverMs = row.lastRemoteHandoverMs,
                lastBridgePublishMs = row.lastBridgePublishMs,
                prekeyID = row.prekeyID
            )
            if (stored.toEnvelope().isExpired(nowMs)) {
                expiredHashes += row.ciphertextHash
            } else {
                envelopes.add(stored)
            }
        }
        if (expiredHashes.isNotEmpty()) {
            database?.deleteCarriedEnvelopes(expiredHashes)
        }
        _carriedCount.value = envelopes.size
    }

    /** Accept [envelope] from [depositorNoiseKey] under [tier] quota enforcement. */
    fun deposit(
        envelope: CourierEnvelope,
        depositorNoiseKey: ByteArray,
        tier: CourierDepositTier = CourierDepositTier.FAVORITE,
        nowMs: Long = clock()
    ): Boolean {
        if (envelope.recipientTag.size != CourierEnvelope.TAG_LENGTH) return false
        if (envelope.ciphertext.isEmpty() || envelope.ciphertext.size > CourierEnvelope.MAX_CIPHERTEXT_BYTES) return false
        if (envelope.isExpired(nowMs)) return false
        val maxExpiryMs = nowMs + CourierEnvelope.MAX_LIFETIME_MS + MAX_EXPIRY_SLACK_MS
        if (envelope.expiry > maxExpiryMs.toULong()) return false

        val hash = sha256Hex(envelope.ciphertext)
        synchronized(lock) {
            pruneExpiredLocked(nowMs)

            val existing = envelopes.firstOrNull { it.ciphertextHash == hash }
            if (existing != null) {
                if (existing.sprayedToHex.isEmpty()) {
                    existing.copies = maxOf(existing.copies, envelope.copies)
                }
                if (tier == CourierDepositTier.FAVORITE && existing.tier != CourierDepositTier.FAVORITE) {
                    existing.tier = CourierDepositTier.FAVORITE
                }
                database?.upsertCarriedEnvelope(existing.toRow())
                return true
            }

            val perDepositorLimit = if (tier == CourierDepositTier.FAVORITE) {
                MAX_PER_FAVORITE_DEPOSITOR
            } else {
                MAX_PER_VERIFIED_DEPOSITOR
            }
            if (envelopes.count { it.depositorNoiseKey.contentEquals(depositorNoiseKey) } >= perDepositorLimit) {
                return false
            }
            if (tier == CourierDepositTier.VERIFIED &&
                envelopes.count { it.tier == CourierDepositTier.VERIFIED } >= MAX_VERIFIED_ENVELOPES
            ) {
                return false
            }
            if (envelopes.size >= MAX_ENVELOPES) {
                val verifiedVictimIdx = envelopes.indexOfFirst { it.tier == CourierDepositTier.VERIFIED }
                if (verifiedVictimIdx >= 0) {
                    val evicted = envelopes.removeAt(verifiedVictimIdx)
                    database?.deleteCarriedEnvelopes(listOf(evicted.ciphertextHash))
                } else if (tier == CourierDepositTier.FAVORITE) {
                    val evicted = envelopes.removeAt(0)
                    database?.deleteCarriedEnvelopes(listOf(evicted.ciphertextHash))
                } else {
                    return false
                }
            }

            val stored = StoredEnvelope(
                ciphertextHash = hash,
                recipientTag = envelope.recipientTag.copyOf(),
                expiryMs = envelope.expiry.toLong(),
                ciphertext = envelope.ciphertext.copyOf(),
                depositorNoiseKey = depositorNoiseKey.copyOf(),
                storedAtMs = nowMs,
                tier = tier,
                copies = envelope.copies,
                prekeyID = envelope.prekeyID
            )
            envelopes.add(stored)
            database?.upsertCarriedEnvelope(stored.toRow())
            _carriedCount.value = envelopes.size
            return true
        }
    }

    /** Direct handover: deliver envelopes matching [recipientNoiseKey] and retire only accepted ones. */
    fun handoverEnvelopes(
        recipientNoiseKey: ByteArray,
        nowMs: Long = clock(),
        accepting: (CourierEnvelope) -> Boolean
    ): Int {
        val candidates = CourierEnvelope.candidateTags(recipientNoiseKey, nowMs)
        val offered = synchronized(lock) {
            pruneExpiredLocked(nowMs)
            envelopes
                .filter { stored -> candidates.any { it.contentEquals(stored.recipientTag) } }
                .map { it.ciphertextHash to it.toEnvelope() }
        }

        var acceptedCount = 0
        for ((hash, envelope) in offered) {
            if (!accepting(envelope)) continue
            val removed = synchronized(lock) {
                val idx = envelopes.indexOfFirst { it.ciphertextHash == hash }
                if (idx >= 0) {
                    envelopes.removeAt(idx)
                    database?.deleteCarriedEnvelopes(listOf(hash))
                    _carriedCount.value = envelopes.size
                    true
                } else {
                    false
                }
            }
            if (removed) acceptedCount++
        }
        return acceptedCount
    }

    /** Speculative relayed-announce handover (non-destructive, copies = 1, throttled per envelope). */
    fun envelopesForRemoteHandover(
        recipientNoiseKey: ByteArray,
        cooldownMs: Long,
        nowMs: Long = clock()
    ): List<CourierEnvelope> {
        val candidates = CourierEnvelope.candidateTags(recipientNoiseKey, nowMs)
        return synchronized(lock) {
            pruneExpiredLocked(nowMs)
            val matched = ArrayList<CourierEnvelope>()
            for (stored in envelopes) {
                if (candidates.none { it.contentEquals(stored.recipientTag) }) continue
                val last = stored.lastRemoteHandoverMs
                if (last != null && nowMs - last < cooldownMs) continue
                stored.lastRemoteHandoverMs = nowMs
                database?.upsertCarriedEnvelope(stored.toRow())
                matched.add(stored.toEnvelope().withCopies(1))
            }
            matched
        }
    }

    /** Envelopes eligible to publish as bridge drops, without starting cooldown until confirmed. */
    fun envelopesForBridgePublish(cooldownMs: Long, nowMs: Long = clock()): List<CourierEnvelope> {
        return synchronized(lock) {
            pruneExpiredLocked(nowMs)
            envelopes.mapNotNull { stored ->
                val last = stored.lastBridgePublishMs
                if (last != null && nowMs - last < cooldownMs) null
                else stored.toEnvelope().withCopies(1)
            }
        }
    }

    fun markBridgePublished(envelope: CourierEnvelope, nowMs: Long = clock()) {
        val hash = sha256Hex(envelope.ciphertext)
        synchronized(lock) {
            val stored = envelopes.firstOrNull { it.ciphertextHash == hash } ?: return
            stored.lastBridgePublishMs = nowMs
            database?.upsertCarriedEnvelope(stored.toRow())
        }
    }

    /**
     * Spray-and-wait binary copy splitting (`copies / 2`) toward another eligible courier,
     * committing spent budget and `sprayedTo` only when [accepting] returns `true`.
     */
    fun transferSprayCopies(
        courierNoiseKey: ByteArray,
        nowMs: Long = clock(),
        accepting: (CourierEnvelope) -> Boolean
    ): Int {
        val courierHex = bytesToHex(courierNoiseKey)
        val courierTags = CourierEnvelope.candidateTags(courierNoiseKey, nowMs)
        val offered = synchronized(lock) {
            pruneExpiredLocked(nowMs)
            envelopes.mapNotNull { stored ->
                if (stored.copies <= 1 ||
                    stored.depositorNoiseKey.contentEquals(courierNoiseKey) ||
                    courierHex in stored.sprayedToHex ||
                    courierTags.any { it.contentEquals(stored.recipientTag) }
                ) {
                    null
                } else {
                    stored.ciphertextHash to stored.toEnvelope().withCopies(stored.copies / 2)
                }
            }
        }

        var acceptedCount = 0
        for ((hash, copy) in offered) {
            if (!accepting(copy)) continue
            val committed = synchronized(lock) {
                val stored = envelopes.firstOrNull { it.ciphertextHash == hash } ?: return@synchronized false
                if (stored.copies <= copy.copies ||
                    stored.depositorNoiseKey.contentEquals(courierNoiseKey) ||
                    courierHex in stored.sprayedToHex ||
                    courierTags.any { it.contentEquals(stored.recipientTag) }
                ) {
                    return@synchronized false
                }
                stored.copies -= copy.copies
                stored.sprayedToHex.add(courierHex)
                database?.upsertCarriedEnvelope(stored.toRow())
                true
            }
            if (committed) acceptedCount++
        }
        return acceptedCount
    }

    /** SHA-256 inventory IDs of unexpired carried envelopes (`copies >= 1`). */
    fun inventoryIds(nowMs: Long = clock()): List<String> = synchronized(lock) {
        pruneExpiredLocked(nowMs)
        envelopes.map { it.ciphertextHash }
    }

    /** Return an unexpired carried envelope matching [inventoryIdHex], prepared for pull transfer. */
    fun envelopeForInventoryId(inventoryIdHex: String, nowMs: Long = clock()): CourierEnvelope? =
        synchronized(lock) {
            pruneExpiredLocked(nowMs)
            envelopes.firstOrNull { it.ciphertextHash == inventoryIdHex }?.toEnvelope()?.withCopies(1)
        }

    fun containsInventoryId(inventoryIdHex: String, nowMs: Long = clock()): Boolean =
        synchronized(lock) {
            pruneExpiredLocked(nowMs)
            envelopes.any { it.ciphertextHash == inventoryIdHex }
        }

    fun snapshotEnvelopes(nowMs: Long = clock()): List<CourierEnvelope> = synchronized(lock) {
        pruneExpiredLocked(nowMs)
        envelopes.map { it.toEnvelope() }
    }

    /** Panic wipe: drop all carried envelopes from memory and SQLite. */
    fun wipe() {
        synchronized(lock) {
            envelopes.clear()
            database?.clearCarriedEnvelopes()
            _carriedCount.value = 0
        }
    }

    private fun pruneExpiredLocked(nowMs: Long) {
        val expiredHashes = mutableListOf<String>()
        val iter = envelopes.iterator()
        while (iter.hasNext()) {
            val stored = iter.next()
            if (stored.toEnvelope().isExpired(nowMs)) {
                expiredHashes += stored.ciphertextHash
                iter.remove()
            }
        }
        if (expiredHashes.isNotEmpty()) {
            database?.deleteCarriedEnvelopes(expiredHashes)
            _carriedCount.value = envelopes.size
        }
    }

    companion object {
        const val MAX_ENVELOPES = 40
        const val MAX_VERIFIED_ENVELOPES = 20
        const val MAX_PER_FAVORITE_DEPOSITOR = 5
        const val MAX_PER_VERIFIED_DEPOSITOR = 2
        const val MAX_EXPIRY_SLACK_MS = 60L * 60L * 1000L

        fun sha256Hex(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256")
                .digest(bytes)
                .joinToString("") { "%02x".format(it) }

        private fun bytesToHex(bytes: ByteArray): String =
            bytes.joinToString("") { "%02x".format(it) }
    }
}
