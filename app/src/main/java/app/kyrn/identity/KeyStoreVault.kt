package app.kyrn.identity

import android.content.Context
import app.kyrn.BuildConfig
import com.google.gson.Strictness
import com.google.gson.stream.JsonReader
import com.google.gson.stream.JsonToken
import com.google.gson.stream.JsonWriter
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.io.OutputStreamWriter
import java.io.StringReader
import java.nio.ByteBuffer
import java.nio.CharBuffer
import java.nio.charset.CodingErrorAction
import java.util.Collections
import java.util.concurrent.ConcurrentHashMap

class KeyStoreVault private constructor(
    val name: String,
    private val state: SharedState
) {
    init {
        require(isValidVaultName(name)) { "Invalid vault name" }
    }

    internal constructor(
        name: String,
        vault: SecretVault,
        clockMs: () -> Long = ::defaultMonotonicClockMs
    ) : this(
        name = name,
        state = SharedState(vault = vault, clockMs = clockMs)
    )

    constructor(context: Context, name: String) : this(
        name = name,
        state = sharedStateFor(
            vaultDir = TinkFileSecretVault.defaultVaultDir(context),
            name = name,
            kekProvider = AndroidKeystoreKekProvider(context.applicationContext),
            clockMs = ::defaultMonotonicClockMs
        )
    )

    internal constructor(
        context: Context,
        name: String,
        kekProvider: VaultKekProvider,
        clockMs: () -> Long = ::defaultMonotonicClockMs
    ) : this(
        name = name,
        state = sharedStateFor(
            vaultDir = TinkFileSecretVault.defaultVaultDir(context),
            name = name,
            kekProvider = kekProvider,
            clockMs = clockMs
        )
    )

    internal sealed class UpdateAction {
        data class Put(val value: String) : UpdateAction()
        data object Remove : UpdateAction()
        data object NoOp : UpdateAction()
        data object Abort : UpdateAction()
    }

    private class SharedState(
        val vault: SecretVault,
        val clockMs: () -> Long
    ) {
        val lock = Any()
        var loaded: Boolean = false
        var unreadable: Boolean = false
        var lastUnreadableAtMs: Long? = null
        val cache = LinkedHashMap<String, String>()
        var wipeEpoch: Long = 0L
    }

    companion object {
        const val MAX_VAULT_BYTES = 256 * 1024
        const val MAX_ENTRIES = 1024
        const val MAX_KEY_CHARS = 128
        const val MAX_VALUE_CHARS = 160_000

        internal const val ENVELOPE_VERSION = 1
        internal const val UNREADABLE_RETRY_COOLDOWN_MS = 5_000L
        private const val MAX_VAULT_NAME_CHARS = 64
        private const val VAULT_FILE_OVERHEAD_BYTES = 4096
        private val sharedStates = ConcurrentHashMap<String, SharedState>()

        private fun defaultMonotonicClockMs(): Long = System.nanoTime() / 1_000_000L

        internal fun clearSharedStatesForTests() {
            check(BuildConfig.DEBUG) { "clearSharedStatesForTests is debug/test-only" }
            sharedStates.clear()
        }

        internal fun sharedForDir(
            vaultDir: File,
            name: String,
            kekProvider: VaultKekProvider,
            clockMs: () -> Long = ::defaultMonotonicClockMs
        ): KeyStoreVault = KeyStoreVault(
            name = name,
            state = sharedStateFor(vaultDir, name, kekProvider, clockMs)
        )

        internal fun backingVaultName(name: String): String {
            require(isValidVaultName(name)) { "Invalid vault name" }
            return "kv_$name"
        }

        internal fun backingKekAlias(name: String): String {
            require(isValidVaultName(name)) { "Invalid vault name" }
            return "kyrn_kv_${name}_kek_v1"
        }

        internal fun isValidVaultName(name: String): Boolean {
            if (name.isEmpty() || name.length > MAX_VAULT_NAME_CHARS) return false
            for (i in name.indices) {
                val c = name[i]
                val ok = (c in 'A'..'Z') || (c in 'a'..'z') || (c in '0'..'9') || c == '_' || c == '-'
                if (!ok) return false
            }
            return true
        }

        internal fun isValidKey(key: String): Boolean {
            if (key.isEmpty() || key.length > MAX_KEY_CHARS) return false
            for (i in key.indices) {
                val c = key[i]
                val ok = (c in 'A'..'Z') ||
                    (c in 'a'..'z') ||
                    (c in '0'..'9') ||
                    c == '_' ||
                    c == '.' ||
                    c == ':' ||
                    c == '-'
                if (!ok) return false
            }
            return true
        }

        internal fun isValidValue(value: String): Boolean {
            if (value.length > MAX_VALUE_CHARS) return false
            var i = 0
            while (i < value.length) {
                val c = value[i]
                if (Character.isHighSurrogate(c)) {
                    if (i + 1 >= value.length || !Character.isLowSurrogate(value[i + 1])) {
                        return false
                    }
                    i += 2
                } else if (Character.isLowSurrogate(c)) {
                    return false
                } else {
                    i += 1
                }
            }
            return true
        }

        private fun sharedStateKey(vaultDir: File, name: String): String {
            val canonicalDir = try {
                vaultDir.canonicalPath
            } catch (_: Exception) {
                vaultDir.absolutePath
            }
            return "$canonicalDir${File.separator}${backingVaultName(name)}"
        }

        private fun sharedStateFor(
            vaultDir: File,
            name: String,
            kekProvider: VaultKekProvider,
            clockMs: () -> Long
        ): SharedState {
            require(isValidVaultName(name)) { "Invalid vault name" }
            val key = sharedStateKey(vaultDir, name)
            return sharedStates.computeIfAbsent(key) {
                SharedState(
                    vault = TinkFileSecretVault(
                        name = backingVaultName(name),
                        vaultDir = vaultDir,
                        kekAlias = backingKekAlias(name),
                        kekProvider = kekProvider,
                        maxSecretBytes = MAX_VAULT_BYTES,
                        maxVaultFileBytes = MAX_VAULT_BYTES + VAULT_FILE_OVERHEAD_BYTES
                    ),
                    clockMs = clockMs
                )
            }
        }

        internal fun decodeEnvelope(bytes: ByteArray): LinkedHashMap<String, String>? {
            if (bytes.isEmpty() || bytes.size > MAX_VAULT_BYTES) return null
            var charBuf: CharBuffer? = null
            val text = try {
                val decoder = Charsets.UTF_8.newDecoder()
                    .onMalformedInput(CodingErrorAction.REPORT)
                    .onUnmappableCharacter(CodingErrorAction.REPORT)
                val decoded = decoder.decode(ByteBuffer.wrap(bytes))
                charBuf = decoded
                decoded.toString()
            } catch (_: Exception) {
                return null
            } finally {
                val cb = charBuf
                if (cb != null && cb.hasArray()) {
                    cb.array().fill('\u0000')
                }
            }
            return decodeEnvelopeText(text)
        }

        private fun decodeEnvelopeText(text: String): LinkedHashMap<String, String>? {
            if (text.isEmpty() || text[0] == '\uFEFF') return null
            return try {
                val reader = JsonReader(StringReader(text)).apply {
                    strictness = Strictness.STRICT
                }
                if (reader.peek() != JsonToken.BEGIN_OBJECT) return null
                reader.beginObject()
                var seenVersion = false
                var seenEntries = false
                var entries: LinkedHashMap<String, String>? = null
                while (reader.hasNext()) {
                    when (reader.nextName()) {
                        "v" -> {
                            if (seenVersion) return null
                            if (reader.peek() != JsonToken.NUMBER) return null
                            if (reader.nextString() != ENVELOPE_VERSION.toString()) return null
                            seenVersion = true
                        }
                        "entries" -> {
                            if (seenEntries) return null
                            if (reader.peek() != JsonToken.BEGIN_OBJECT) return null
                            val parsed = LinkedHashMap<String, String>()
                            reader.beginObject()
                            while (reader.hasNext()) {
                                val k = reader.nextName()
                                if (!isValidKey(k)) return null
                                if (parsed.containsKey(k)) return null
                                if (parsed.size >= MAX_ENTRIES) return null
                                if (reader.peek() != JsonToken.STRING) return null
                                val v = reader.nextString()
                                if (!isValidValue(v)) return null
                                parsed[k] = v
                            }
                            reader.endObject()
                            entries = parsed
                            seenEntries = true
                        }
                        else -> return null
                    }
                }
                reader.endObject()
                if (!seenVersion || !seenEntries || entries == null) return null
                if (reader.peek() != JsonToken.END_DOCUMENT) return null
                entries
            } catch (_: Exception) {
                null
            }
        }

        internal fun encodeEnvelope(entries: Map<String, String>): ByteArray? {
            if (entries.size > MAX_ENTRIES) return null
            val rawOut = WipeableByteArrayOutputStream(minOf(4096, MAX_VAULT_BYTES))
            val bounded = BoundedOutputStream(rawOut, MAX_VAULT_BYTES)
            return try {
                OutputStreamWriter(bounded, Charsets.UTF_8).use { osw ->
                    val writer = JsonWriter(osw)
                    writer.isHtmlSafe = false
                    writer.beginObject()
                    writer.name("v").value(ENVELOPE_VERSION.toLong())
                    writer.name("entries")
                    writer.beginObject()
                    for ((k, v) in entries) {
                        if (!isValidKey(k) || !isValidValue(v)) return null
                        writer.name(k).value(v)
                    }
                    writer.endObject()
                    writer.endObject()
                    writer.flush()
                }
                val bytes = rawOut.toByteArray()
                if (bytes.isEmpty() || bytes.size > MAX_VAULT_BYTES) {
                    bytes.fill(0)
                    null
                } else {
                    bytes
                }
            } catch (_: Exception) {
                null
            } finally {
                rawOut.wipeBuffer()
            }
        }
    }

    val isUnreadable: Boolean
        get() = synchronized(state.lock) {
            ensureLoadedLocked()
            state.unreadable
        }

    internal fun currentWipeEpoch(): Long = synchronized(state.lock) { state.wipeEpoch }

    internal fun <T> withStateLock(block: () -> T): T = synchronized(state.lock) { block() }

    internal fun isUnreadableLocked(): Boolean {
        ensureLoadedLocked()
        return state.unreadable
    }

    internal fun getLocked(key: String): String? {
        if (!isValidKey(key)) return null
        ensureLoadedLocked()
        if (state.unreadable) return null
        return state.cache[key]
    }

    internal fun wipeEpochLocked(): Long = state.wipeEpoch

    internal fun update(
        key: String,
        onCommitted: ((String?) -> Unit)? = null,
        transform: (currentValue: String?) -> UpdateAction
    ): Boolean = synchronized(state.lock) {
        if (!isValidKey(key)) return@synchronized false
        ensureLoadedLocked()
        if (state.unreadable) return@synchronized false
        val epochBefore = state.wipeEpoch
        val action = transform(state.cache[key])
        if (state.wipeEpoch != epochBefore || state.unreadable) return@synchronized false
        when (action) {
            UpdateAction.Abort -> false
            UpdateAction.NoOp -> true
            UpdateAction.Remove -> {
                if (!state.cache.containsKey(key)) {
                    onCommitted?.invoke(null)
                    true
                } else {
                    val next = LinkedHashMap(state.cache)
                    next.remove(key)
                    val ok = persistLocked(next, expectedEpoch = epochBefore)
                    if (ok) onCommitted?.invoke(null)
                    ok
                }
            }
            is UpdateAction.Put -> {
                if (!isValidValue(action.value)) return@synchronized false
                if (!state.cache.containsKey(key) && state.cache.size >= MAX_ENTRIES) {
                    return@synchronized false
                }
                val next = LinkedHashMap(state.cache)
                next[key] = action.value
                val ok = persistLocked(next, expectedEpoch = epochBefore)
                if (ok) onCommitted?.invoke(action.value)
                ok
            }
        }
    }

    fun get(key: String): String? = synchronized(state.lock) {
        getLocked(key)
    }

    fun put(key: String, value: String): Boolean = synchronized(state.lock) {
        if (!isValidKey(key) || !isValidValue(value)) return@synchronized false
        ensureLoadedLocked()
        if (state.unreadable) return@synchronized false
        if (!state.cache.containsKey(key) && state.cache.size >= MAX_ENTRIES) return@synchronized false
        val epochBefore = state.wipeEpoch
        val next = LinkedHashMap(state.cache)
        next[key] = value
        persistLocked(next, expectedEpoch = epochBefore)
    }

    fun putAll(entries: Map<String, String>): Boolean = synchronized(state.lock) {
        if (entries.size > MAX_ENTRIES) return@synchronized false
        for ((k, v) in entries) {
            if (!isValidKey(k) || !isValidValue(v)) return@synchronized false
        }
        ensureLoadedLocked()
        if (state.unreadable) return@synchronized false
        if (entries.isEmpty()) return@synchronized true
        val epochBefore = state.wipeEpoch
        val next = LinkedHashMap(state.cache)
        next.putAll(entries)
        if (next.size > MAX_ENTRIES) return@synchronized false
        persistLocked(next, expectedEpoch = epochBefore)
    }

    fun remove(key: String): Boolean = synchronized(state.lock) {
        if (!isValidKey(key)) return@synchronized false
        ensureLoadedLocked()
        if (state.unreadable) return@synchronized false
        if (!state.cache.containsKey(key)) return@synchronized true
        val epochBefore = state.wipeEpoch
        val next = LinkedHashMap(state.cache)
        next.remove(key)
        persistLocked(next, expectedEpoch = epochBefore)
    }

    fun keys(): Set<String> = synchronized(state.lock) {
        ensureLoadedLocked()
        if (state.unreadable) return@synchronized emptySet()
        Collections.unmodifiableSet(LinkedHashSet(state.cache.keys))
    }

    fun snapshot(): Map<String, String> = synchronized(state.lock) {
        ensureLoadedLocked()
        if (state.unreadable) return@synchronized emptyMap()
        Collections.unmodifiableMap(LinkedHashMap(state.cache))
    }

    fun wipe(): Boolean = synchronized(state.lock) {
        state.wipeEpoch += 1L
        state.cache.clear()
        val deleted = state.vault.delete()
        state.unreadable = !deleted
        state.loaded = true
        state.lastUnreadableAtMs = null
        deleted
    }

    private fun ensureLoadedLocked() {
        if (state.loaded) return
        if (state.unreadable) {
            val last = state.lastUnreadableAtMs
            if (last != null) {
                val elapsed = state.clockMs() - last
                if (elapsed in 0L until UNREADABLE_RETRY_COOLDOWN_MS) return
            }
        }
        var parsedFromValidator: LinkedHashMap<String, String>? = null
        val result = state.vault.read { rawBytes ->
            val decoded = decodeEnvelope(rawBytes)
            if (decoded != null) {
                parsedFromValidator = decoded
                true
            } else {
                false
            }
        }
        when (result) {
            is VaultReadResult.Present -> {
                val decoded = try {
                    parsedFromValidator ?: decodeEnvelope(result.bytes)
                } finally {
                    result.bytes.fill(0)
                }
                state.cache.clear()
                if (decoded != null) {
                    state.cache.putAll(decoded)
                    state.unreadable = false
                    state.loaded = true
                    state.lastUnreadableAtMs = null
                } else {
                    state.unreadable = true
                    state.loaded = false
                    state.lastUnreadableAtMs = state.clockMs()
                }
            }
            VaultReadResult.Absent -> {
                state.cache.clear()
                state.unreadable = false
                state.loaded = true
                state.lastUnreadableAtMs = null
            }
            VaultReadResult.Unreadable -> {
                state.cache.clear()
                state.unreadable = true
                state.loaded = false
                state.lastUnreadableAtMs = state.clockMs()
            }
        }
    }

    private fun persistLocked(
        next: LinkedHashMap<String, String>,
        expectedEpoch: Long
    ): Boolean {
        if (state.wipeEpoch != expectedEpoch || state.unreadable) return false
        val encoded = encodeEnvelope(next) ?: return false
        return try {
            val ok = state.vault.write(encoded, overwriteUnreadable = false)
            if (state.wipeEpoch != expectedEpoch) return false
            if (ok) {
                state.cache.clear()
                state.cache.putAll(next)
            } else {
                val probe = state.vault.read { decodeEnvelope(it) != null }
                when (probe) {
                    is VaultReadResult.Present -> probe.bytes.fill(0)
                    VaultReadResult.Absent -> Unit
                    VaultReadResult.Unreadable -> {
                        state.cache.clear()
                        state.unreadable = true
                        state.loaded = false
                        state.lastUnreadableAtMs = state.clockMs()
                    }
                }
            }
            ok
        } finally {
            encoded.fill(0)
        }
    }

    private class WipeableByteArrayOutputStream(initialCapacity: Int) : OutputStream() {
        private var buf = ByteArray(maxOf(initialCapacity, 32))
        private var count = 0

        override fun write(b: Int) {
            ensureCapacity(count + 1)
            buf[count++] = b.toByte()
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            if (len < 0 || off < 0 || off > b.size - len) throw IndexOutOfBoundsException()
            if (len == 0) return
            ensureCapacity(count + len)
            System.arraycopy(b, off, buf, count, len)
            count += len
        }

        fun toByteArray(): ByteArray = buf.copyOf(count)

        fun wipeBuffer() {
            buf.fill(0)
            count = 0
        }

        private fun ensureCapacity(minCapacity: Int) {
            if (minCapacity <= buf.size) return
            var newCapacity = buf.size shl 1
            if (newCapacity < minCapacity) newCapacity = minCapacity
            val next = ByteArray(newCapacity)
            System.arraycopy(buf, 0, next, 0, count)
            buf.fill(0)
            buf = next
        }
    }

    private class BoundedOutputStream(
        private val delegate: OutputStream,
        private val maxBytes: Int
    ) : OutputStream() {
        private var written = 0

        override fun write(b: Int) {
            if (written + 1 > maxBytes) throw IOException("Vault size limit exceeded")
            delegate.write(b)
            written += 1
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            if (len < 0 || off < 0 || off > b.size - len) throw IndexOutOfBoundsException()
            if (written > maxBytes - len) throw IOException("Vault size limit exceeded")
            delegate.write(b, off, len)
            written += len
        }

        override fun flush() = delegate.flush()
        override fun close() = delegate.close()
    }
}
