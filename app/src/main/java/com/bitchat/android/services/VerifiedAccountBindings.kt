package com.bitchat.android.services

import android.content.Context
import org.json.JSONObject

/**
 * Proven bindings between a mesh peer and an account key: written only where the announce's 0xE2/0xE3 binding
 * was verified against the peer's mesh keys. Keyed by the peer's Noise fingerprint. This is the only stored source the
 * inbox may use to join a mesh conversation to an account; favorites (which record whatever npub a peer claims) are not.
 */
object VerifiedAccountBindings {
    private const val PREFS = "verified_account_bindings"
    private const val KEY = "by_fingerprint"
    private val HEX64 = Regex("^[0-9a-f]{64}$")

    @Volatile
    private var cache: Map<String, String>? = null

    private fun load(context: Context): Map<String, String> {
        cache?.let { return it }
        val map = HashMap<String, String>()
        try {
            val raw = context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString(KEY, null)
            if (raw != null) {
                val o = JSONObject(raw)
                o.keys().forEach { k -> o.optString(k).lowercase().takeIf { HEX64.matches(it) }?.let { map[k.lowercase()] = it } }
            }
        } catch (_: Exception) {
        }
        cache = map
        return map
    }

    /** Records a binding that has just been verified. */
    @Synchronized
    fun record(context: Context, noisePublicKey: ByteArray, accountPubkeyHex: String) {
        val account = accountPubkeyHex.lowercase()
        if (!HEX64.matches(account)) return
        val fp = ContactIdentityResolver.fingerprintHex(noisePublicKey).lowercase()
        val current = HashMap(load(context))
        if (current[fp] == account) return
        current[fp] = account
        cache = current
        try {
            context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString(KEY, JSONObject(current as Map<*, *>).toString()).commit()
        } catch (_: Exception) {
        }
    }

    @Synchronized
    fun removeForNoiseKey(context: Context, noisePublicKey: ByteArray) {
        val fp = ContactIdentityResolver.fingerprintHex(noisePublicKey).lowercase()
        val current = HashMap(load(context))
        if (current.remove(fp) == null) return
        cache = current
        try {
            context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                .putString(KEY, JSONObject(current as Map<*, *>).toString()).commit()
        } catch (_: Exception) {
        }
    }

    /** The proven account for a Noise fingerprint, or null. */
    fun accountForFingerprint(context: Context, fingerprint: String?): String? =
        fingerprint?.lowercase()?.let { load(context)[it] }

    /** The proven account for a Noise public key, or null. */
    fun accountForNoiseKey(context: Context, noisePublicKey: ByteArray?): String? =
        noisePublicKey?.let { accountForFingerprint(context, ContactIdentityResolver.fingerprintHex(it)) }

    /** True only if [nostrPubkey] (hex or npub) matches the verified 0xE2/0xE3 binding for [noisePublicKey]. */
    fun isVerifiedBinding(context: Context, noisePublicKey: ByteArray?, nostrPubkey: String?): Boolean {
        val claimedHex = nostrPubkey?.let { ContactIdentityResolver.nostrPubkeyHex(it) } ?: return false
        val verifiedHex = accountForNoiseKey(context, noisePublicKey) ?: return false
        return verifiedHex.equals(claimedHex, ignoreCase = true)
    }

    /** The proven Nostr npub for a Noise public key, or null. */
    fun verifiedNpubForNoiseKey(context: Context, noisePublicKey: ByteArray?): String? =
        accountForNoiseKey(context, noisePublicKey)?.let { ContactIdentityResolver.npubFromHex(it) }

    @Synchronized
    fun wipe(context: Context) {
        cache = emptyMap()
        try {
            context.applicationContext.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit().remove(KEY).commit()
        } catch (_: Exception) {
        }
    }
}
