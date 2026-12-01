package com.bitchat.android.identity

import android.annotation.SuppressLint
import android.content.Context
import android.content.SharedPreferences
import androidx.security.crypto.EncryptedSharedPreferences
import androidx.security.crypto.MasterKey
import java.security.MessageDigest
import android.util.Base64
import android.util.Log
import com.bitchat.android.model.AuthenticatedPeerState
import com.bitchat.android.model.PeerCapabilities
import com.bitchat.android.util.hexEncodedString
import androidx.core.content.edit

/**
 * Manages persistent identity storage and peer ID rotation - 100% compatible with iOS implementation
 * 
 * Handles:
 * - Static identity key persistence across app sessions
 * - Secure storage using Android EncryptedSharedPreferences
 * - Fingerprint calculation and identity validation
 */
class SecureIdentityStateManager {
    
    companion object {
        private const val TAG = "SecureIdentityStateManager"
        internal const val PREFS_NAME = "bitchat_identity"
        private const val KEY_STATIC_PRIVATE_KEY = "static_private_key"
        private const val KEY_STATIC_PUBLIC_KEY = "static_public_key"
        private const val KEY_SIGNING_PRIVATE_KEY = "signing_private_key"
        private const val KEY_SIGNING_PUBLIC_KEY = "signing_public_key"
        private const val KEY_VERIFIED_FINGERPRINTS = "verified_fingerprints"
        private const val KEY_CACHED_PEER_FINGERPRINTS = "cached_peer_fingerprints"
        private const val KEY_CACHED_PEER_NOISE_KEYS = "cached_peer_noise_keys"
        private const val KEY_CACHED_NOISE_FINGERPRINTS = "cached_noise_fingerprints"
        private const val KEY_CACHED_FINGERPRINT_NICKNAMES = "cached_fingerprint_nicknames"
        private const val KEY_PRIVATE_MEDIA_CAPABILITY_PINS = "private_media_capability_pins_v1"
        private const val KEY_AUTHENTICATED_PEER_STATES = "authenticated_peer_states_v1"
        private const val KEY_LOCAL_PREKEYS = "local_prekeys_v1"
        private const val KEY_NOSTR_DEVICE_SEED = "nostr_device_seed"

        // BLE, Wi-Fi Aware, and Noise services each hold their own manager
        // instance over the same encrypted preferences. Serialize pin updates
        // process-wide so concurrent promotions cannot lose one another or
        // race a panic wipe.
        private val privateMediaPinsLock = Any()
        private var privateMediaPinsEpoch = 0L
    }
    
    private val prefs: SharedPreferences
    private val lock = Any()
    private var privateMediaPinsEpochAtCreation: Long

    /**
     * True when Android Keystore / EncryptedSharedPreferences failed to open `bitchat_identity`.
     * The on-disk file is left untouched so a user can recover or confirm replacement; non-wallet
     * callers fall back to an ephemeral in-memory map so the app boots to the recovery UI.
     */
    val isUnreadableBackingStore: Boolean

    constructor(context: Context) {
        privateMediaPinsEpochAtCreation = synchronized(privateMediaPinsLock) {
            privateMediaPinsEpoch
        }
        var unreadable = false
        prefs = try {
            // Create master key for encryption
            val masterKey = MasterKey.Builder(context, MasterKey.DEFAULT_MASTER_KEY_ALIAS)
                .setKeyScheme(MasterKey.KeyScheme.AES256_GCM)
                .build()

            // Create encrypted shared preferences
            EncryptedSharedPreferences.create(
                context,
                PREFS_NAME,
                masterKey,
                EncryptedSharedPreferences.PrefKeyEncryptionScheme.AES256_SIV,
                EncryptedSharedPreferences.PrefValueEncryptionScheme.AES256_GCM
            )
        } catch (e: Exception) {
            Log.e(TAG, "Failed to open encrypted identity store; keeping disk store untouched and using ephemeral fallback: ${e.message}")
            unreadable = true
            EphemeralSharedPreferences()
        }
        isUnreadableBackingStore = unreadable
    }

    /** Test-only storage injection; production always uses encrypted prefs. */
    internal constructor(
        prefs: SharedPreferences,
        testOnly: Boolean,
        unreadableBackingStore: Boolean = false
    ) {
        require(testOnly) { "Plain SharedPreferences are test-only" }
        privateMediaPinsEpochAtCreation = synchronized(privateMediaPinsLock) {
            privateMediaPinsEpoch
        }
        this.prefs = prefs
        this.isUnreadableBackingStore = unreadableBackingStore
    }
    
    // MARK: - Static Key Management
    
    /**
     * Load saved static key pair
     * Returns (privateKey, publicKey) or null if none exists
     */
    fun loadStaticKey(): Pair<ByteArray, ByteArray>? {
        return try {
            val privateKeyString = prefs.getString(KEY_STATIC_PRIVATE_KEY, null)
            val publicKeyString = prefs.getString(KEY_STATIC_PUBLIC_KEY, null)
            
            if (privateKeyString != null && publicKeyString != null) {
                val privateKey = android.util.Base64.decode(privateKeyString, android.util.Base64.DEFAULT)
                val publicKey = android.util.Base64.decode(publicKeyString, android.util.Base64.DEFAULT)
                
                // Validate key sizes
                if (privateKey.size == 32 && publicKey.size == 32) {
                    Log.d(TAG, "Loaded static identity key from secure storage")
                    Pair(privateKey, publicKey)
                } else {
                    Log.w(TAG, "Invalid key sizes in storage, returning null")
                    null
                }
            } else {
                Log.d(TAG, "No static identity key found in storage")
                null
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to load static key: ${e.message}")
            null
        }
    }
    
    /**
     * Save static key pair to secure storage
     */
    fun saveStaticKey(privateKey: ByteArray, publicKey: ByteArray) {
        try {
            // Validate key sizes
            if (privateKey.size != 32 || publicKey.size != 32) {
                throw IllegalArgumentException("Invalid key sizes: private=${privateKey.size}, public=${publicKey.size}")
            }
            
            val privateKeyString = android.util.Base64.encodeToString(privateKey, android.util.Base64.DEFAULT)
            val publicKeyString = android.util.Base64.encodeToString(publicKey, android.util.Base64.DEFAULT)
            
            prefs.edit()
                .putString(KEY_STATIC_PRIVATE_KEY, privateKeyString)
                .putString(KEY_STATIC_PUBLIC_KEY, publicKeyString)
                .apply()
            
            Log.d(TAG, "Saved static identity key to secure storage")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to save static key: ${e.message}")
            throw e
        }
    }

    // MARK: - Signing Key Management

    /**
     * Load saved signing key pair
     * Returns (privateKey, publicKey) or null if none exists
     */
    fun loadSigningKey(): Pair<ByteArray, ByteArray>? {
        return try {
            val privateKeyString = prefs.getString(KEY_SIGNING_PRIVATE_KEY, null)
            val publicKeyString = prefs.getString(KEY_SIGNING_PUBLIC_KEY, null)
            
            if (privateKeyString != null && publicKeyString != null) {
                val privateKey = android.util.Base64.decode(privateKeyString, android.util.Base64.DEFAULT)
                val publicKey = android.util.Base64.decode(publicKeyString, android.util.Base64.DEFAULT)
                
                // Validate key sizes
                if (privateKey.size == 32 && publicKey.size == 32) {
                    Log.d(TAG, "Loaded Ed25519 signing key from secure storage")
                    Pair(privateKey, publicKey)
                } else {
                    Log.w(TAG, "Invalid signing key sizes in storage, returning null")
                    null
                }
            } else {
                Log.d(TAG, "No Ed25519 signing key found in storage")
                null
            }
        } catch (e: Exception) {
            Log.e(TAG, "Failed to load signing key: ${e.message}")
            null
        }
    }

    /**
     * Save signing key pair to secure storage
     */
    fun saveSigningKey(privateKey: ByteArray, publicKey: ByteArray) {
        try {
            // Validate key sizes
            if (privateKey.size != 32 || publicKey.size != 32) {
                throw IllegalArgumentException("Invalid signing key sizes: private=${privateKey.size}, public=${publicKey.size}")
            }
            
            val privateKeyString = android.util.Base64.encodeToString(privateKey, android.util.Base64.DEFAULT)
            val publicKeyString = android.util.Base64.encodeToString(publicKey, android.util.Base64.DEFAULT)
            
            prefs.edit()
                .putString(KEY_SIGNING_PRIVATE_KEY, privateKeyString)
                .putString(KEY_SIGNING_PUBLIC_KEY, publicKeyString)
                .apply()
            
            Log.d(TAG, "Saved Ed25519 signing key to secure storage")
        } catch (e: Exception) {
            Log.e(TAG, "Failed to save signing key: ${e.message}")
            throw e
        }
    }
    
    // MARK: - Fingerprint Generation
    
    /**
     * Generate fingerprint from public key (SHA-256 hash)
     */
    fun generateFingerprint(publicKeyData: ByteArray): String {
        val digest = MessageDigest.getInstance("SHA-256")
        val hash = digest.digest(publicKeyData)
        return hash.hexEncodedString()
    }
    
    /**
     * Validate fingerprint format
     */
    fun isValidFingerprint(fingerprint: String): Boolean {
        // SHA-256 fingerprint should be 64 hex characters
        return fingerprint.matches(Regex("^[a-fA-F0-9]{64}$"))
    }

    // MARK: - Verified Fingerprints

    fun getVerifiedFingerprints(): Set<String> {
        return prefs.getStringSet(KEY_VERIFIED_FINGERPRINTS, emptySet())?.toSet() ?: emptySet()
    }

    fun isVerifiedFingerprint(fingerprint: String): Boolean {
        return getVerifiedFingerprints().contains(fingerprint)
    }

    fun setVerifiedFingerprint(fingerprint: String, verified: Boolean) {
        if (!isValidFingerprint(fingerprint)) return
        synchronized(lock) {
            val current = prefs.getStringSet(KEY_VERIFIED_FINGERPRINTS, emptySet())?.toMutableSet() ?: mutableSetOf()
            if (verified) {
                current.add(fingerprint)
            } else {
                current.remove(fingerprint)
            }
            prefs.edit { putStringSet(KEY_VERIFIED_FINGERPRINTS, current) }
        }
    }

    fun getCachedPeerFingerprint(peerID: String): String? {
        val pid = peerID.lowercase()
        // Reading is safe without lock for SharedPreferences, but synchronizing ensures memory visibility
        // if we are paranoid, but SharedPreferences is generally thread-safe for reads.
        // However, to ensure we don't read a partial update (unlikely with SP), we can leave it.
        // The critical part is the write.
        val entries = prefs.getStringSet(KEY_CACHED_PEER_FINGERPRINTS, emptySet()) ?: return null
        val entry = entries.firstOrNull { it.startsWith("$pid:") } ?: return null
        return entry.substringAfter(':').takeIf { isValidFingerprint(it) }
    }

    fun cachePeerFingerprint(peerID: String, fingerprint: String) {
        if (!isValidFingerprint(fingerprint)) return
        updateCache(KEY_CACHED_PEER_FINGERPRINTS, ':', mapOf(peerID.lowercase() to fingerprint))
    }

    fun getCachedNoiseKey(peerID: String): String? {
        val pid = peerID.lowercase()
        val entries = prefs.getStringSet(KEY_CACHED_PEER_NOISE_KEYS, emptySet()) ?: return null
        val entry = entries.firstOrNull { it.startsWith("$pid=") } ?: return null
        return entry.substringAfter('=').takeIf { it.matches(Regex("^[a-fA-F0-9]{64}$")) }
    }

    fun cachePeerNoiseKey(peerID: String, noiseKeyHex: String) {
        if (!noiseKeyHex.matches(Regex("^[a-fA-F0-9]{64}$"))) return
        updateCache(KEY_CACHED_PEER_NOISE_KEYS, '=', mapOf(peerID.lowercase() to noiseKeyHex.lowercase()))
    }

    fun getCachedNoiseFingerprint(noiseKeyHex: String): String? {
        val key = noiseKeyHex.lowercase()
        val entries = prefs.getStringSet(KEY_CACHED_NOISE_FINGERPRINTS, emptySet()) ?: return null
        val entry = entries.firstOrNull { it.startsWith("$key=") } ?: return null
        return entry.substringAfter('=').takeIf { isValidFingerprint(it) }
    }

    fun cacheNoiseFingerprint(noiseKeyHex: String, fingerprint: String) {
        if (!isValidFingerprint(fingerprint)) return
        if (!noiseKeyHex.matches(Regex("^[a-fA-F0-9]{64}$"))) return
        updateCache(KEY_CACHED_NOISE_FINGERPRINTS, '=', mapOf(noiseKeyHex.lowercase() to fingerprint))
    }

    fun getCachedFingerprintNickname(fingerprint: String): String? {
        if (!isValidFingerprint(fingerprint)) return null
        val key = fingerprint.lowercase()
        val entries = prefs.getStringSet(KEY_CACHED_FINGERPRINT_NICKNAMES, emptySet()) ?: return null
        val entry = entries.firstOrNull { it.startsWith("$key=") } ?: return null
        val encoded = entry.substringAfter('=')
        return runCatching {
            val bytes = Base64.decode(encoded, Base64.NO_WRAP)
            String(bytes, Charsets.UTF_8)
        }.getOrNull()
    }

    fun cacheFingerprintNickname(fingerprint: String, nickname: String) {
        if (!isValidFingerprint(fingerprint)) return
        val encoded = Base64.encodeToString(nickname.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
        updateCache(KEY_CACHED_FINGERPRINT_NICKNAMES, '=', mapOf(fingerprint.lowercase() to encoded))
    }

    data class CachedPeerIdentity(
        val peerID: String,
        val fingerprint: String,
        val noiseKeyHex: String?,
        val nickname: String?
    )

    /** Capture before collecting a snapshot that will be persisted on another dispatcher. */
    fun cacheGeneration(): Long = synchronized(privateMediaPinsLock) { privateMediaPinsEpoch }

    /** One read and at most one write per cache, fenced against a concurrent panic wipe. */
    fun cachePeerIdentities(
        identities: List<CachedPeerIdentity>,
        generation: Long = cacheGeneration()
    ) = synchronized(privateMediaPinsLock) {
        if (generation != privateMediaPinsEpoch) return@synchronized
        val valid = identities.filter { isValidFingerprint(it.fingerprint) }
        updateCache(KEY_CACHED_PEER_FINGERPRINTS, ':', valid.associate {
            it.peerID.lowercase() to it.fingerprint
        })
        val withKeys = valid.filter { it.noiseKeyHex?.matches(Regex("^[a-fA-F0-9]{64}$")) == true }
        updateCache(KEY_CACHED_PEER_NOISE_KEYS, '=', withKeys.associate {
            it.peerID.lowercase() to it.noiseKeyHex!!.lowercase()
        })
        updateCache(KEY_CACHED_NOISE_FINGERPRINTS, '=', withKeys.associate {
            it.noiseKeyHex!!.lowercase() to it.fingerprint
        })
        updateCache(KEY_CACHED_FINGERPRINT_NICKNAMES, '=', valid.mapNotNull {
            it.nickname?.takeIf(String::isNotBlank)?.let { nickname ->
                it.fingerprint.lowercase() to Base64.encodeToString(nickname.toByteArray(Charsets.UTF_8), Base64.NO_WRAP)
            }
        }.toMap())
    }

    private fun updateCache(preferenceKey: String, separator: Char, updates: Map<String, String>) {
        if (updates.isEmpty()) return
        synchronized(privateMediaPinsLock) {
            val current = prefs.getStringSet(preferenceKey, emptySet()).orEmpty()
            val updated = current.filterNotTo(mutableSetOf()) {
                it.substringBefore(separator) in updates
            }
            updates.forEach { (key, value) -> updated.add("$key$separator$value") }
            if (updated != current) prefs.edit { putStringSet(preferenceKey, updated) }
        }
    }

    // MARK: - Authenticated private-media capability pins

    fun isPrivateMediaCapable(fingerprint: String): Boolean {
        if (!isValidFingerprint(fingerprint)) return false
        return synchronized(privateMediaPinsLock) {
            if (privateMediaPinsEpochAtCreation != privateMediaPinsEpoch) {
                return@synchronized false
            }
            prefs.getStringSet(KEY_PRIVATE_MEDIA_CAPABILITY_PINS, emptySet())
                ?.any { it.equals(fingerprint, ignoreCase = true) } == true
        }
    }

    /** Persist capabilities and Ed25519 key from a decoded Noise 0x21 proof in one edit. */
    @SuppressLint("UseKtx")
    fun storeAuthenticatedPeerState(
        fingerprint: String,
        state: AuthenticatedPeerState,
        onCommitted: () -> Unit = {}
    ): Boolean {
        if (!isValidFingerprint(fingerprint) || state.signingPublicKey.size != 32) return false
        val normalizedFingerprint = fingerprint.lowercase()
        return synchronized(privateMediaPinsLock) {
            // A controller that survived panic must not republish pre-wipe proof state.
            if (privateMediaPinsEpochAtCreation != privateMediaPinsEpoch) return@synchronized false
            val records = prefs.getStringSet(KEY_AUTHENTICATED_PEER_STATES, emptySet())
                ?.toMutableSet() ?: mutableSetOf()
            records.removeAll { it.startsWith("$normalizedFingerprint:") }
            val capabilitiesHex = java.lang.Long.toUnsignedString(state.capabilities.rawValue, 16)
            records.add(
                "$normalizedFingerprint:$capabilitiesHex:${state.signingPublicKey.hexEncodedString()}"
            )

            val editor = prefs.edit().putStringSet(KEY_AUTHENTICATED_PEER_STATES, records)
            if (state.capabilities.contains(PeerCapabilities.PRIVATE_MEDIA)) {
                val pins = prefs.getStringSet(KEY_PRIVATE_MEDIA_CAPABILITY_PINS, emptySet())
                    ?.mapTo(mutableSetOf()) { it.lowercase() } ?: mutableSetOf()
                pins.add(normalizedFingerprint)
                editor.putStringSet(KEY_PRIVATE_MEDIA_CAPABILITY_PINS, pins)
            }
            // This result is a security boundary: do not publish the Ed key in memory unless the
            // encrypted identity record and its HSTS pin were durably committed together.
            editor.commit().also { committed ->
                if (committed) onCommitted()
            }
        }
    }

    fun getAuthenticatedPeerState(fingerprint: String): AuthenticatedPeerState? {
        if (!isValidFingerprint(fingerprint)) return null
        return synchronized(privateMediaPinsLock) {
            if (privateMediaPinsEpochAtCreation != privateMediaPinsEpoch) return@synchronized null
            val prefix = "${fingerprint.lowercase()}:"
            val record = prefs.getStringSet(KEY_AUTHENTICATED_PEER_STATES, emptySet())
                ?.firstOrNull { it.startsWith(prefix) } ?: return@synchronized null
            val fields = record.split(':', limit = 3)
            if (fields.size != 3) return@synchronized null
            val capabilities = runCatching {
                PeerCapabilities(java.lang.Long.parseUnsignedLong(fields[1], 16))
            }.getOrNull() ?: return@synchronized null
            val signingKeyHex = fields[2]
            if (!signingKeyHex.matches(Regex("^[0-9a-f]{64}$"))) return@synchronized null
            val signingKey = runCatching {
                signingKeyHex.chunked(2).map { it.toInt(16).toByte() }.toByteArray()
            }.getOrNull() ?: return@synchronized null
            AuthenticatedPeerState(capabilities, signingKey)
        }
    }

    fun getAuthenticatedSigningKey(fingerprint: String): ByteArray? =
        getAuthenticatedPeerState(fingerprint)?.signingPublicKey?.copyOf()
    
    // MARK: - Peer ID Rotation Management (removed)
    // Android now derives peer ID from the persisted Noise identity fingerprint.
    // No timed peer ID rotation is performed here.
    
    // MARK: - Identity Validation
    
    /**
     * Validate that a public key is valid for Curve25519
     */
    fun validatePublicKey(publicKey: ByteArray): Boolean {
        if (publicKey.size != 32) return false
        
        // Check for all-zero key (invalid point)
        if (publicKey.all { it == 0.toByte() }) return false
        
        // Check for other known invalid points
        val invalidPoints = setOf(
            ByteArray(32) { 0x00.toByte() }, // All zeros
            ByteArray(32) { 0xFF.toByte() }, // All ones
            // Add other known invalid Curve25519 points if needed
        )
        
        return !invalidPoints.any { it.contentEquals(publicKey) }
    }
    
    /**
     * Validate that a private key is valid for Curve25519
     */
    fun validatePrivateKey(privateKey: ByteArray): Boolean {
        if (privateKey.size != 32) return false
        
        // Check for all-zero key
        if (privateKey.all { it == 0.toByte() }) return false
        
        // Check that clamping bits are correct for Curve25519
        val clampedKey = privateKey.clone()
        clampedKey[0] = (clampedKey[0].toInt() and 248).toByte()
        clampedKey[31] = (clampedKey[31].toInt() and 127).toByte()
        clampedKey[31] = (clampedKey[31].toInt() or 64).toByte()
        
        // After clamping, the key should not be all zeros
        return !clampedKey.all { it == 0.toByte() }
    }
    
    // MARK: - Debug Information
    
    /**
     * Get debug information about identity state
     */
    fun getDebugInfo(): String = buildString {
        appendLine("=== Identity State Manager Debug ===")
        
        val hasIdentity = prefs.contains(KEY_STATIC_PRIVATE_KEY)
        appendLine("Has identity: $hasIdentity")
        
        if (hasIdentity) {
            try {
                val keyPair = loadStaticKey()
                if (keyPair != null) {
                    val fingerprint = generateFingerprint(keyPair.second)
                    appendLine("Identity fingerprint: ${fingerprint.take(16)}...")
                    appendLine("Key validation: private=${validatePrivateKey(keyPair.first)}, public=${validatePublicKey(keyPair.second)}")
                }
            } catch (e: Exception) {
                appendLine("Key validation failed: ${e.message}")
            }
        }
    }
    
    // MARK: - Emergency Clear
    
    /**
     * Clear all identity data (for panic mode)
     */
    @SuppressLint("UseKtx")
    /** Returns true only when the wipe was committed to disk. */
    fun clearIdentityData(): Boolean {
        if (isUnreadableBackingStore) {
            Log.e(TAG, "Identity preference wipe cannot commit: backing store is unreadable")
            return false
        }
        try {
            val committed = synchronized(privateMediaPinsLock) {
                privateMediaPinsEpoch += 1
                privateMediaPinsEpochAtCreation = privateMediaPinsEpoch
                prefs.edit().clear().commit()
            }
            if (!committed) {
                Log.e(TAG, "Identity preference wipe could not be committed")
                return false
            }
            Log.w(TAG, "All identity data cleared")
            return true
        } catch (e: Exception) {
            Log.e(TAG, "Failed to clear identity data: ${e.message}")
            return false
        }
    }

    /**
     * Clears ONLY mesh, peer-cache, prekey, and geohash device-seed entries while preserving
     * `feed_account_privkey_hex`, `nostr_private_key`, and `wallet_seed_hex`.
     */
    @SuppressLint("UseKtx")
    fun clearMeshAndPeerIdentityPreservingAccountKeys(): Boolean {
        if (isUnreadableBackingStore) {
            Log.e(TAG, "Mesh/peer identity clear cannot commit: backing store is unreadable")
            return false
        }
        return try {
            val committed = synchronized(privateMediaPinsLock) {
                privateMediaPinsEpoch += 1
                privateMediaPinsEpochAtCreation = privateMediaPinsEpoch
                prefs.edit()
                    .remove(KEY_STATIC_PRIVATE_KEY)
                    .remove(KEY_STATIC_PUBLIC_KEY)
                    .remove(KEY_SIGNING_PRIVATE_KEY)
                    .remove(KEY_SIGNING_PUBLIC_KEY)
                    .remove(KEY_VERIFIED_FINGERPRINTS)
                    .remove(KEY_CACHED_PEER_FINGERPRINTS)
                    .remove(KEY_CACHED_PEER_NOISE_KEYS)
                    .remove(KEY_CACHED_NOISE_FINGERPRINTS)
                    .remove(KEY_CACHED_FINGERPRINT_NICKNAMES)
                    .remove(KEY_PRIVATE_MEDIA_CAPABILITY_PINS)
                    .remove(KEY_AUTHENTICATED_PEER_STATES)
                    .remove(KEY_LOCAL_PREKEYS)
                    .remove(KEY_NOSTR_DEVICE_SEED)
                    .commit()
            }
            if (!committed) {
                Log.e(TAG, "Mesh/peer identity clear could not be committed")
            }
            committed
        } catch (e: Exception) {
            Log.e(TAG, "Failed to clear mesh/peer identity: ${e.message}")
            false
        }
    }
    
    /**
     * Check if identity data exists
     */
    fun hasIdentityData(): Boolean {
        return prefs.contains(KEY_STATIC_PRIVATE_KEY) && prefs.contains(KEY_STATIC_PUBLIC_KEY)
    }
    
    // MARK: - Public SharedPreferences Access (for favorites and Nostr data)
    
    /**
     * Store a string value in secure preferences
     */
    fun storeSecureValue(key: String, value: String) {
        prefs.edit().putString(key, value).apply()
    }

    /**
     * Synchronously commits key/value pairs to secure preferences (removing keys mapped to null)
     * and returns true only if the commit succeeded.
     */
    fun storeSecureValuesSynchronously(vararg entries: Pair<String, String?>): Boolean {
        if (isUnreadableBackingStore) return false
        val editor = prefs.edit()
        entries.forEach { (key, value) ->
            if (value == null) editor.remove(key) else editor.putString(key, value)
        }
        return editor.commit()
    }
    
    /**
     * Retrieve a string value from secure preferences
     */
    fun getSecureValue(key: String): String? {
        return prefs.getString(key, null)
    }
    
    /**
     * Remove a value from secure preferences
     */
    fun removeSecureValue(key: String) {
        prefs.edit().remove(key).apply()
    }
    
    /**
     * Check if a key exists in secure preferences
     */
    fun hasSecureValue(key: String): Boolean {
        return prefs.contains(key)
    }
    
    /**
     * Clear specific keys from secure preferences
     */
    fun clearSecureValues(vararg keys: String) {
        val editor = prefs.edit()
        keys.forEach { key ->
            editor.remove(key)
        }
        editor.apply()
    }

    /** Use for panic paths that must finish the disk mutation before identity reset continues. */
    fun clearSecureValuesSynchronously(vararg keys: String): Boolean {
        if (isUnreadableBackingStore) return false
        val editor = prefs.edit()
        keys.forEach(editor::remove)
        return editor.commit()
    }

    fun loadLocalPrekeysJson(): String? = synchronized(lock) {
        prefs.getString(KEY_LOCAL_PREKEYS, null)
    }

    fun saveLocalPrekeysJson(json: String?) {
        synchronized(lock) {
            prefs.edit().apply {
                if (json == null) remove(KEY_LOCAL_PREKEYS) else putString(KEY_LOCAL_PREKEYS, json)
            }.apply()
        }
    }
}

/**
 * In-memory [SharedPreferences] fallback used only when Android Keystore / EncryptedSharedPreferences
 * cannot be opened, allowing non-wallet components to boot cleanly without touching the on-disk file.
 */
internal class EphemeralSharedPreferences : SharedPreferences {
    private val mapLock = Any()
    private val values = HashMap<String, Any?>()

    override fun getAll(): MutableMap<String, *> = synchronized(mapLock) {
        HashMap(values)
    }

    override fun getString(key: String?, defValue: String?): String? = synchronized(mapLock) {
        if (key == null) return@synchronized defValue
        (values[key] as? String) ?: defValue
    }

    @Suppress("UNCHECKED_CAST")
    override fun getStringSet(key: String?, defValues: MutableSet<String>?): MutableSet<String>? = synchronized(mapLock) {
        if (key == null) return@synchronized defValues
        val stored = values[key] as? Set<String>
        stored?.let { HashSet(it) } ?: defValues
    }

    override fun getInt(key: String?, defValue: Int): Int = synchronized(mapLock) {
        if (key == null) return@synchronized defValue
        (values[key] as? Int) ?: defValue
    }

    override fun getLong(key: String?, defValue: Long): Long = synchronized(mapLock) {
        if (key == null) return@synchronized defValue
        (values[key] as? Long) ?: defValue
    }

    override fun getFloat(key: String?, defValue: Float): Float = synchronized(mapLock) {
        if (key == null) return@synchronized defValue
        (values[key] as? Float) ?: defValue
    }

    override fun getBoolean(key: String?, defValue: Boolean): Boolean = synchronized(mapLock) {
        if (key == null) return@synchronized defValue
        (values[key] as? Boolean) ?: defValue
    }

    override fun contains(key: String?): Boolean = synchronized(mapLock) {
        key != null && values.containsKey(key)
    }

    override fun edit(): SharedPreferences.Editor = object : SharedPreferences.Editor {
        private val pending = LinkedHashMap<String, Any?>()
        private var clearAll = false

        override fun putString(key: String?, value: String?): SharedPreferences.Editor = apply {
            if (key != null) pending[key] = value
        }

        override fun putStringSet(key: String?, values: MutableSet<String>?): SharedPreferences.Editor = apply {
            if (key != null) pending[key] = values?.let { HashSet(it) }
        }

        override fun putInt(key: String?, value: Int): SharedPreferences.Editor = apply {
            if (key != null) pending[key] = value
        }

        override fun putLong(key: String?, value: Long): SharedPreferences.Editor = apply {
            if (key != null) pending[key] = value
        }

        override fun putFloat(key: String?, value: Float): SharedPreferences.Editor = apply {
            if (key != null) pending[key] = value
        }

        override fun putBoolean(key: String?, value: Boolean): SharedPreferences.Editor = apply {
            if (key != null) pending[key] = value
        }

        override fun remove(key: String?): SharedPreferences.Editor = apply {
            if (key != null) pending[key] = null
        }

        override fun clear(): SharedPreferences.Editor = apply {
            clearAll = true
        }

        override fun commit(): Boolean {
            apply()
            return true
        }

        override fun apply() {
            synchronized(mapLock) {
                if (clearAll) values.clear()
                for ((k, v) in pending) {
                    if (v == null) values.remove(k) else values[k] = v
                }
            }
        }
    }

    override fun registerOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
    override fun unregisterOnSharedPreferenceChangeListener(listener: SharedPreferences.OnSharedPreferenceChangeListener?) = Unit
}
