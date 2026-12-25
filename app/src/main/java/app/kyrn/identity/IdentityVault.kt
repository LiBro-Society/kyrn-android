package app.kyrn.identity

import android.content.Context
import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import com.google.gson.stream.JsonWriter
import java.io.StringReader
import java.io.StringWriter
import java.security.SecureRandom
import java.util.Base64
import java.util.Collections

data class VerifiedPeerBinding(
    val accountPubkeyHex: String,
    val verifiedAtMs: Long
)

class IdentityVault internal constructor(
    private val vault: KeyStoreVault
) {
    constructor(context: Context) : this(
        KeyStoreVault(context.applicationContext, VAULT_NAME)
    )

    companion object {
        const val VAULT_NAME = "kyrn_identity_v2"
        const val MAX_VERIFIED_ACCOUNTS = 2048
        const val MAX_PEER_BINDINGS = 1024

        internal const val KEY_VERIFIED_NPUBS = "verified_npubs"
        internal const val KEY_VERIFIED_PEER_BINDINGS = "verified_peer_bindings"
        internal const val KEY_DEVICE_SEED = "device_seed"

        private const val HEX_32_BYTES_LEN = 64
        private const val DEVICE_SEED_BYTES = 32
        private const val CANONICAL_B64_32_BYTES_LEN = 44
        private val HEX_CHARS = "0123456789abcdef".toCharArray()
        private val secureRandom = SecureRandom()

        internal fun normalizeHex64(raw: String): String? {
            if (raw.length != HEX_32_BYTES_LEN) return null
            val out = CharArray(HEX_32_BYTES_LEN)
            for (i in 0 until HEX_32_BYTES_LEN) {
                val c = raw[i]
                out[i] = when (c) {
                    in '0'..'9', in 'a'..'f' -> c
                    in 'A'..'F' -> (c.code + ('a'.code - 'A'.code)).toChar()
                    else -> return null
                }
            }
            return String(out)
        }

        private fun isStrictLowerHex64(raw: String): Boolean {
            if (raw.length != HEX_32_BYTES_LEN) return false
            for (i in 0 until HEX_32_BYTES_LEN) {
                val c = raw[i]
                if (c !in '0'..'9' && c !in 'a'..'f') return false
            }
            return true
        }

        private fun hexVal(c: Char): Int = when (c) {
            in '0'..'9' -> c.code - '0'.code
            in 'a'..'f' -> 10 + (c.code - 'a'.code)
            else -> -1
        }

        private fun strictLowerHex64ToBytes(hex: String): ByteArray? {
            if (!isStrictLowerHex64(hex)) return null
            val out = ByteArray(DEVICE_SEED_BYTES)
            for (i in 0 until DEVICE_SEED_BYTES) {
                val hi = hexVal(hex[i * 2])
                val lo = hexVal(hex[i * 2 + 1])
                if (hi < 0 || lo < 0) {
                    out.fill(0)
                    return null
                }
                out[i] = ((hi shl 4) or lo).toByte()
            }
            return out
        }

        private fun bytesToLowerHex(bytes: ByteArray): String {
            val out = CharArray(bytes.size * 2)
            return try {
                for (i in bytes.indices) {
                    val b = bytes[i].toInt() and 0xFF
                    out[i * 2] = HEX_CHARS[b ushr 4]
                    out[i * 2 + 1] = HEX_CHARS[b and 0x0F]
                }
                String(out)
            } finally {
                out.fill('\u0000')
            }
        }

        private fun lowerHex64ToCanonicalBase64(hex: String): String {
            val bytes = requireNotNull(strictLowerHex64ToBytes(hex)) { "Invalid hex64" }
            return try {
                Base64.getEncoder().encodeToString(bytes)
            } finally {
                bytes.fill(0)
            }
        }

        private fun canonicalBase64ToLowerHex64(encoded: String): String? {
            if (encoded.length != CANONICAL_B64_32_BYTES_LEN) return null
            val decoded = try {
                Base64.getDecoder().decode(encoded)
            } catch (_: IllegalArgumentException) {
                return null
            }
            if (decoded.size != DEVICE_SEED_BYTES) return null
            if (Base64.getEncoder().encodeToString(decoded) != encoded) return null
            return bytesToLowerHex(decoded)
        }

        private fun parseExactNonNegativeLong(reader: JsonReader): Long? {
            if (reader.peek() != JsonToken.NUMBER) return null
            val raw = reader.nextString()
            if (raw.isEmpty() || raw.length > 19) return null
            if (raw.length > 1 && raw[0] == '0') return null
            for (i in raw.indices) {
                if (raw[i] !in '0'..'9') return null
            }
            val parsed = raw.toLongOrNull() ?: return null
            return if (parsed >= 0L) parsed else null
        }

        private fun decodeVerifiedAccounts(raw: String): LinkedHashSet<String>? {
            if (raw.isEmpty() || raw[0] == '\uFEFF') return null
            return try {
                val reader = JsonReader(StringReader(raw)).apply {
                    strictness = Strictness.STRICT
                }
                if (reader.peek() != JsonToken.BEGIN_ARRAY) return null
                reader.beginArray()
                val set = LinkedHashSet<String>()
                while (reader.hasNext()) {
                    if (set.size >= MAX_VERIFIED_ACCOUNTS) return null
                    if (reader.peek() != JsonToken.STRING) return null
                    val hex = canonicalBase64ToLowerHex64(reader.nextString()) ?: return null
                    if (!set.add(hex)) return null
                }
                reader.endArray()
                if (reader.peek() != JsonToken.END_DOCUMENT) return null
                set
            } catch (_: Exception) {
                null
            }
        }

        private fun encodeVerifiedAccounts(accounts: Set<String>): String {
            val sw = StringWriter()
            val writer = JsonWriter(sw)
            writer.isHtmlSafe = false
            writer.beginArray()
            for (hex in accounts) {
                writer.value(lowerHex64ToCanonicalBase64(hex))
            }
            writer.endArray()
            writer.flush()
            return sw.toString()
        }

        private fun decodePeerBindings(raw: String): LinkedHashMap<String, VerifiedPeerBinding>? {
            if (raw.isEmpty() || raw[0] == '\uFEFF') return null
            return try {
                val reader = JsonReader(StringReader(raw)).apply {
                    strictness = Strictness.STRICT
                }
                if (reader.peek() != JsonToken.BEGIN_OBJECT) return null
                reader.beginObject()
                val map = LinkedHashMap<String, VerifiedPeerBinding>()
                while (reader.hasNext()) {
                    if (map.size >= MAX_PEER_BINDINGS) return null
                    val peerHex = canonicalBase64ToLowerHex64(reader.nextName()) ?: return null
                    if (map.containsKey(peerHex)) return null
                    if (reader.peek() != JsonToken.BEGIN_ARRAY) return null
                    reader.beginArray()
                    if (reader.peek() != JsonToken.STRING) return null
                    val accountHex = canonicalBase64ToLowerHex64(reader.nextString()) ?: return null
                    val verifiedAtMs = parseExactNonNegativeLong(reader) ?: return null
                    if (reader.hasNext()) return null
                    reader.endArray()
                    map[peerHex] = VerifiedPeerBinding(
                        accountPubkeyHex = accountHex,
                        verifiedAtMs = verifiedAtMs
                    )
                }
                reader.endObject()
                if (reader.peek() != JsonToken.END_DOCUMENT) return null
                map
            } catch (_: Exception) {
                null
            }
        }

        private fun encodePeerBindings(bindings: Map<String, VerifiedPeerBinding>): String {
            val sw = StringWriter()
            val writer = JsonWriter(sw)
            writer.isHtmlSafe = false
            writer.beginObject()
            for ((peerHex, binding) in bindings) {
                writer.name(lowerHex64ToCanonicalBase64(peerHex))
                writer.beginArray()
                writer.value(lowerHex64ToCanonicalBase64(binding.accountPubkeyHex))
                writer.value(binding.verifiedAtMs)
                writer.endArray()
            }
            writer.endObject()
            writer.flush()
            return sw.toString()
        }
    }

    private sealed class DomainState<out T> {
        data class Valid<T>(val value: T) : DomainState<T>()
        data object Corrupt : DomainState<Nothing>()
    }

    private var cachedAccountsRaw: String? = null
    private var cachedAccounts: LinkedHashSet<String>? = null
    private var cachedBindingsRaw: String? = null
    private var cachedBindings: LinkedHashMap<String, VerifiedPeerBinding>? = null
    private var cachedWipeEpoch: Long = Long.MIN_VALUE

    val isUnreadable: Boolean
        get() = vault.withStateLock {
            if (vault.isUnreadableLocked()) {
                clearCachesLocked()
                return@withStateLock true
            }
            val accountsCorrupt = loadAccountsLocked() is DomainState.Corrupt
            val bindingsCorrupt = loadBindingsLocked() is DomainState.Corrupt
            val seedRaw = vault.getLocked(KEY_DEVICE_SEED)
            val seedCorrupt = seedRaw != null && !isStrictLowerHex64(seedRaw)
            accountsCorrupt || bindingsCorrupt || seedCorrupt
        }

    fun isAccountVerified(pubkeyHex: String): Boolean {
        val normalized = normalizeHex64(pubkeyHex) ?: return false
        return vault.withStateLock {
            when (val state = loadAccountsLocked()) {
                is DomainState.Valid -> normalized in state.value
                DomainState.Corrupt -> false
            }
        }
    }

    fun setAccountVerified(pubkeyHex: String, verified: Boolean): Boolean {
        val normalized = normalizeHex64(pubkeyHex) ?: return false
        var updatedNext: LinkedHashSet<String>? = null
        return vault.update(
            key = KEY_VERIFIED_NPUBS,
            onCommitted = { committedRaw ->
                cachedAccountsRaw = committedRaw
                cachedAccounts = updatedNext
                cachedWipeEpoch = vault.wipeEpochLocked()
            }
        ) { raw ->
            val current = when (val state = decodeAccountsStateLocked(raw)) {
                is DomainState.Valid -> state.value
                DomainState.Corrupt -> return@update KeyStoreVault.UpdateAction.Abort
            }
            if (verified) {
                if (normalized in current) return@update KeyStoreVault.UpdateAction.NoOp
                if (current.size >= MAX_VERIFIED_ACCOUNTS) return@update KeyStoreVault.UpdateAction.Abort
            } else {
                if (normalized !in current) return@update KeyStoreVault.UpdateAction.NoOp
            }
            val next = LinkedHashSet(current)
            if (verified) {
                next.add(normalized)
            } else {
                next.remove(normalized)
            }
            updatedNext = next
            KeyStoreVault.UpdateAction.Put(encodeVerifiedAccounts(next))
        }
    }

    fun verifiedAccounts(): Set<String> = vault.withStateLock {
        when (val state = loadAccountsLocked()) {
            is DomainState.Valid -> Collections.unmodifiableSet(LinkedHashSet(state.value))
            DomainState.Corrupt -> emptySet()
        }
    }

    fun recordVerifiedBinding(
        peerIdHex: String,
        accountPubkeyHex: String,
        verifiedAtMs: Long = System.currentTimeMillis()
    ): Boolean {
        val peer = normalizeHex64(peerIdHex) ?: return false
        val account = normalizeHex64(accountPubkeyHex) ?: return false
        if (verifiedAtMs < 0L) return false
        var updatedNext: LinkedHashMap<String, VerifiedPeerBinding>? = null
        return vault.update(
            key = KEY_VERIFIED_PEER_BINDINGS,
            onCommitted = { committedRaw ->
                cachedBindingsRaw = committedRaw
                cachedBindings = updatedNext
                cachedWipeEpoch = vault.wipeEpochLocked()
            }
        ) { raw ->
            val current = when (val state = decodeBindingsStateLocked(raw)) {
                is DomainState.Valid -> state.value
                DomainState.Corrupt -> return@update KeyStoreVault.UpdateAction.Abort
            }
            val next = LinkedHashMap(current)
            if (!next.containsKey(peer) && next.size >= MAX_PEER_BINDINGS) {
                val victimKey = selectOldestPeerKey(next) ?: return@update KeyStoreVault.UpdateAction.Abort
                next.remove(victimKey)
            }
            next[peer] = VerifiedPeerBinding(
                accountPubkeyHex = account,
                verifiedAtMs = verifiedAtMs
            )
            updatedNext = next
            KeyStoreVault.UpdateAction.Put(encodePeerBindings(next))
        }
    }

    fun accountForPeer(peerIdHex: String): String? {
        val peer = normalizeHex64(peerIdHex) ?: return null
        return vault.withStateLock {
            when (val state = loadBindingsLocked()) {
                is DomainState.Valid -> state.value[peer]?.accountPubkeyHex
                DomainState.Corrupt -> null
            }
        }
    }

    fun peersForAccount(accountPubkeyHex: String): Set<String> {
        val account = normalizeHex64(accountPubkeyHex) ?: return emptySet()
        return vault.withStateLock {
            val current = when (val state = loadBindingsLocked()) {
                is DomainState.Valid -> state.value
                DomainState.Corrupt -> return@withStateLock emptySet()
            }
            val matches = LinkedHashSet<String>()
            for ((peerHex, binding) in current) {
                if (binding.accountPubkeyHex == account) {
                    matches.add(peerHex)
                }
            }
            Collections.unmodifiableSet(matches)
        }
    }

    fun removeBinding(peerIdHex: String): Boolean {
        val peer = normalizeHex64(peerIdHex) ?: return false
        var updatedNext: LinkedHashMap<String, VerifiedPeerBinding>? = null
        return vault.update(
            key = KEY_VERIFIED_PEER_BINDINGS,
            onCommitted = { committedRaw ->
                cachedBindingsRaw = committedRaw
                cachedBindings = updatedNext
                cachedWipeEpoch = vault.wipeEpochLocked()
            }
        ) { raw ->
            val current = when (val state = decodeBindingsStateLocked(raw)) {
                is DomainState.Valid -> state.value
                DomainState.Corrupt -> return@update KeyStoreVault.UpdateAction.Abort
            }
            if (!current.containsKey(peer)) return@update KeyStoreVault.UpdateAction.NoOp
            val next = LinkedHashMap(current)
            next.remove(peer)
            updatedNext = next
            KeyStoreVault.UpdateAction.Put(encodePeerBindings(next))
        }
    }

    fun allBindings(): Map<String, VerifiedPeerBinding> = vault.withStateLock {
        when (val state = loadBindingsLocked()) {
            is DomainState.Valid -> Collections.unmodifiableMap(LinkedHashMap(state.value))
            DomainState.Corrupt -> emptyMap()
        }
    }

    fun getOrCreateDeviceSeed(): ByteArray? {
        var existingSeed: ByteArray? = null
        var generatedSeed: ByteArray? = null
        val ok = vault.update(KEY_DEVICE_SEED) { existing ->
            if (existing != null) {
                val parsed = strictLowerHex64ToBytes(existing)
                    ?: return@update KeyStoreVault.UpdateAction.Abort
                existingSeed = parsed
                KeyStoreVault.UpdateAction.NoOp
            } else {
                val seed = ByteArray(DEVICE_SEED_BYTES)
                secureRandom.nextBytes(seed)
                generatedSeed = seed
                KeyStoreVault.UpdateAction.Put(bytesToLowerHex(seed))
            }
        }
        if (!ok) {
            existingSeed?.fill(0)
            generatedSeed?.fill(0)
            return null
        }
        return existingSeed ?: generatedSeed
    }

    fun hasDeviceSeed(): Boolean = vault.withStateLock {
        if (vault.isUnreadableLocked()) {
            clearCachesLocked()
            return@withStateLock false
        }
        val raw = vault.getLocked(KEY_DEVICE_SEED) ?: return@withStateLock false
        isStrictLowerHex64(raw)
    }

    fun wipe(): Boolean = vault.withStateLock {
        clearCachesLocked()
        vault.wipe()
    }

    private fun clearCachesLocked() {
        cachedAccountsRaw = null
        cachedAccounts = null
        cachedBindingsRaw = null
        cachedBindings = null
    }

    private fun loadAccountsLocked(): DomainState<LinkedHashSet<String>> {
        if (vault.isUnreadableLocked()) {
            clearCachesLocked()
            return DomainState.Corrupt
        }
        return decodeAccountsStateLocked(vault.getLocked(KEY_VERIFIED_NPUBS))
    }

    private fun decodeAccountsStateLocked(raw: String?): DomainState<LinkedHashSet<String>> {
        val epoch = vault.wipeEpochLocked()
        if (epoch != cachedWipeEpoch) {
            clearCachesLocked()
        }
        if (raw == null) {
            cachedAccountsRaw = null
            cachedAccounts = null
            cachedWipeEpoch = epoch
            return DomainState.Valid(LinkedHashSet())
        }
        val cached = cachedAccounts
        if (raw === cachedAccountsRaw && cached != null) {
            return DomainState.Valid(cached)
        }
        val decoded = decodeVerifiedAccounts(raw)
        if (decoded == null) {
            cachedAccountsRaw = null
            cachedAccounts = null
            return DomainState.Corrupt
        }
        cachedAccountsRaw = raw
        cachedAccounts = decoded
        cachedWipeEpoch = epoch
        return DomainState.Valid(decoded)
    }

    private fun loadBindingsLocked(): DomainState<LinkedHashMap<String, VerifiedPeerBinding>> {
        if (vault.isUnreadableLocked()) {
            clearCachesLocked()
            return DomainState.Corrupt
        }
        return decodeBindingsStateLocked(vault.getLocked(KEY_VERIFIED_PEER_BINDINGS))
    }

    private fun decodeBindingsStateLocked(raw: String?): DomainState<LinkedHashMap<String, VerifiedPeerBinding>> {
        val epoch = vault.wipeEpochLocked()
        if (epoch != cachedWipeEpoch) {
            clearCachesLocked()
        }
        if (raw == null) {
            cachedBindingsRaw = null
            cachedBindings = null
            cachedWipeEpoch = epoch
            return DomainState.Valid(LinkedHashMap())
        }
        val cached = cachedBindings
        if (raw === cachedBindingsRaw && cached != null) {
            return DomainState.Valid(cached)
        }
        val decoded = decodePeerBindings(raw)
        if (decoded == null) {
            cachedBindingsRaw = null
            cachedBindings = null
            return DomainState.Corrupt
        }
        cachedBindingsRaw = raw
        cachedBindings = decoded
        cachedWipeEpoch = epoch
        return DomainState.Valid(decoded)
    }

    private fun selectOldestPeerKey(map: Map<String, VerifiedPeerBinding>): String? {
        var victimKey: String? = null
        var victimTs = Long.MAX_VALUE
        for ((peerKey, binding) in map) {
            val ts = binding.verifiedAtMs
            if (victimKey == null || ts < victimTs || (ts == victimTs && peerKey < victimKey)) {
                victimKey = peerKey
                victimTs = ts
            }
        }
        return victimKey
    }
}
