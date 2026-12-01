// Portions ported from bitchat (iOS), released under the Unlicense; distributed here under GPL-3.0.
package com.bitchat.android.courier

import com.bitchat.android.identity.SecureIdentityStateManager
import com.bitchat.android.noise.southernstorm.crypto.Curve25519
import com.bitchat.android.noise.southernstorm.protocol.Noise
import com.bitchat.android.protocol.PrekeyBundle
import com.google.gson.JsonArray
import com.google.gson.JsonObject
import com.google.gson.JsonParser

/**
 * Persistence seam for [LocalPrekeyStore] so unit tests can use in-memory storage while
 * production writes only into Keystore-backed [SecureIdentityStateManager] preferences (never
 * exported in portable account backups).
 */
interface PrekeySecretStorage {
    fun load(): String?
    fun save(serialized: String?)
}

class SecureIdentityPrekeyStorage(
    private val identityStateManager: SecureIdentityStateManager
) : PrekeySecretStorage {
    override fun load(): String? = identityStateManager.loadLocalPrekeysJson()
    override fun save(serialized: String?) = identityStateManager.saveLocalPrekeysJson(serialized)
}

/**
 * Manages this device's one-time Curve25519 prekeys (`BATCH_SIZE = 8`, replenish below `3`,
 * `48 h` grace after consumption before deleting private key material, and `30 d` rotation
 * for unconsumed prekeys).
 */
class LocalPrekeyStore(
    private val storage: PrekeySecretStorage,
    private val clock: () -> Long = { System.currentTimeMillis() },
    private val keyPairGenerator: () -> Pair<ByteArray, ByteArray> = ::generateCurve25519KeyPair
) {
    private data class Record(
        val id: UInt,
        val privateKey: ByteArray,
        val publicKey: ByteArray,
        val createdAtMs: Long,
        var consumedAtMs: Long?
    )

    private val lock = Any()
    private var loaded = false
    private val records = mutableListOf<Record>()
    private var nextID: UInt = 1u
    private var generatedAt: ULong = 0uL

    /** Active unconsumed prekeys and strictly monotonic bundle stamp, minting initial keys if needed. */
    fun currentBundlePrekeys(nowMs: Long = clock()): Pair<List<PrekeyBundle.Prekey>, ULong> =
        synchronized(lock) {
            loadLocked()
            replenishLocked(nowMs)
            val prekeys = records
                .asSequence()
                .filter { it.consumedAtMs == null }
                .take(BATCH_SIZE)
                .map { PrekeyBundle.Prekey(id = it.id, publicKey = it.publicKey.copyOf()) }
                .toList()
            prekeys to generatedAt
        }

    /** Private key for [prekeyID] if it has not aged past its grace or unconsumed lifetime. */
    fun privateKey(forPrekeyID: UInt, nowMs: Long = clock()): ByteArray? =
        synchronized(lock) {
            loadLocked()
            val changed = pruneLocked(nowMs)
            val match = records.firstOrNull { it.id == forPrekeyID }?.privateKey?.copyOf()
            if (changed) {
                if (records.count { it.consumedAtMs == null } < REPLENISH_THRESHOLD) {
                    replenishLocked(nowMs)
                } else {
                    persistLocked()
                }
            }
            match
        }

    /**
     * Marks [prekeyID] consumed. Returns `true` only when transitioning from unconsumed to
     * consumed (so callers re-gossip the shrunken bundle); returns `false` on redeliveries.
     */
    fun markConsumed(prekeyID: UInt, nowMs: Long = clock()): Boolean =
        synchronized(lock) {
            loadLocked()
            val record = records.firstOrNull { it.id == prekeyID } ?: return false
            if (record.consumedAtMs != null) return false
            record.consumedAtMs = nowMs
            advanceGeneratedAtLocked(nowMs)
            persistLocked()
            true
        }

    /** Prunes expired keys and tops up to [BATCH_SIZE] if unconsumed count falls below [REPLENISH_THRESHOLD]. */
    fun replenishIfNeeded(nowMs: Long = clock()): Boolean = synchronized(lock) {
        loadLocked()
        replenishLocked(nowMs)
    }

    /** Panic wipe: zero private keys in memory and erase secure storage. */
    fun wipe() {
        synchronized(lock) {
            loadLocked()
            records.forEach { record ->
                record.privateKey.fill(0)
                record.publicKey.fill(0)
            }
            records.clear()
            nextID = 1u
            generatedAt = 0uL
            loaded = true
            storage.save(null)
        }
    }

    private fun replenishLocked(nowMs: Long): Boolean {
        val beforeCount = records.size
        var bundleChanged = pruneLocked(nowMs)
        val unconsumed = records.count { it.consumedAtMs == null }
        if (unconsumed < REPLENISH_THRESHOLD) {
            repeat(BATCH_SIZE - unconsumed) {
                val (priv, pub) = keyPairGenerator()
                val assignedId = nextID
                nextID = if (nextID == UInt.MAX_VALUE) 1u else nextID + 1u
                while (records.any { it.id == nextID }) {
                    nextID = if (nextID == UInt.MAX_VALUE) 1u else nextID + 1u
                }
                records.add(
                    Record(
                        id = assignedId,
                        privateKey = priv.copyOf(),
                        publicKey = pub.copyOf(),
                        createdAtMs = nowMs,
                        consumedAtMs = null
                    )
                )
            }
            advanceGeneratedAtLocked(nowMs)
            bundleChanged = true
        }
        if (bundleChanged || records.size != beforeCount) {
            persistLocked()
        }
        return bundleChanged
    }

    private fun pruneLocked(nowMs: Long): Boolean {
        var unconsumedRemoved = false
        val iterator = records.iterator()
        while (iterator.hasNext()) {
            val rec = iterator.next()
            val consumedAt = rec.consumedAtMs
            val expired = if (consumedAt != null) {
                nowMs - consumedAt >= CONSUMED_GRACE_MS
            } else {
                nowMs - rec.createdAtMs >= UNCONSUMED_RETENTION_MS
            }
            if (expired) {
                if (consumedAt == null) unconsumedRemoved = true
                rec.privateKey.fill(0)
                rec.publicKey.fill(0)
                iterator.remove()
            }
        }
        return unconsumedRemoved
    }

    private fun advanceGeneratedAtLocked(nowMs: Long) {
        val safeNow = nowMs.coerceAtLeast(0L).toULong()
        generatedAt = maxOf(safeNow, generatedAt + 1uL)
    }

    private fun loadLocked() {
        if (loaded) return
        loaded = true
        val raw = storage.load() ?: return
        runCatching {
            val root = JsonParser.parseString(raw).asJsonObject
            nextID = (root.get("next_id")?.asLong ?: 1L).toUInt().takeIf { it > 0u } ?: 1u
            generatedAt = (root.get("generated_at")?.asLong ?: 0L).coerceAtLeast(0L).toULong()
            val array = root.getAsJsonArray("records") ?: JsonArray()
            for (elem in array) {
                val item = elem.asJsonObject
                val priv = hexToBytes(item.get("priv").asString) ?: continue
                if (priv.size != 32) continue
                val pub = ByteArray(32)
                Curve25519.eval(pub, 0, priv, null)
                val consumedEl = item.get("consumed_at_ms")
                val consumedAt = if (consumedEl != null && !consumedEl.isJsonNull) consumedEl.asLong else null
                records.add(
                    Record(
                        id = item.get("id").asLong.toUInt(),
                        privateKey = priv,
                        publicKey = pub,
                        createdAtMs = item.get("created_at_ms").asLong,
                        consumedAtMs = consumedAt
                    )
                )
            }
        }
    }

    private fun persistLocked() {
        val root = JsonObject().apply {
            addProperty("next_id", nextID.toLong())
            addProperty("generated_at", generatedAt.toLong())
            val array = JsonArray()
            for (rec in records) {
                array.add(JsonObject().apply {
                    addProperty("id", rec.id.toLong())
                    addProperty("priv", bytesToHex(rec.privateKey))
                    addProperty("created_at_ms", rec.createdAtMs)
                    if (rec.consumedAtMs != null) {
                        addProperty("consumed_at_ms", rec.consumedAtMs)
                    }
                })
            }
            add("records", array)
        }
        storage.save(root.toString())
    }

    companion object {
        const val BATCH_SIZE = 8
        const val REPLENISH_THRESHOLD = 3
        const val CONSUMED_GRACE_MS = 48L * 3600L * 1000L
        const val UNCONSUMED_RETENTION_MS = 30L * 24L * 3600L * 1000L

        fun generateCurve25519KeyPair(): Pair<ByteArray, ByteArray> {
            val dh = Noise.createDH("25519")
            return try {
                dh.generateKeyPair()
                val priv = ByteArray(32)
                val pub = ByteArray(32)
                dh.getPrivateKey(priv, 0)
                dh.getPublicKey(pub, 0)
                priv to pub
            } finally {
                dh.destroy()
            }
        }

        private fun bytesToHex(bytes: ByteArray): String =
            bytes.joinToString("") { "%02x".format(it) }

        private fun hexToBytes(hex: String): ByteArray? {
            if (hex.length % 2 != 0) return null
            val out = ByteArray(hex.length / 2)
            for (i in out.indices) {
                val parsed = hex.substring(i * 2, i * 2 + 2).toIntOrNull(16) ?: return null
                out[i] = parsed.toByte()
            }
            return out
        }
    }
}
