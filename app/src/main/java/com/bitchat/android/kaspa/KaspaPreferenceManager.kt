package com.bitchat.android.kaspa

import android.content.Context
import com.bitchat.android.kaspa.core.KaspaAddress
import com.bitchat.android.kaspa.core.KaspaPeerDirectory
import com.bitchat.android.kaspa.core.KaspaPinStore
import com.bitchat.android.kaspa.core.LocalKaspaAddress
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow

/**
 * Settings for Kaspa tipping. Holds only public data (no keys):
 * - the user's own receive address,
 * - whether to share it with mesh peers (OFF until the user switches it on),
 * - the remembered default tip amount in sompi (0 = none chosen yet).
 * Everything here is erased by [wipe], which the panic function calls.
 */
object KaspaPreferenceManager {
    private const val PREFS_NAME = "kaspa_settings"
    private const val PINS_NAME = "kaspa_peer_pins"
    private const val KEY_ADDRESS = "own_address"
    private const val KEY_SHARE = "share_address"
    private const val KEY_DEFAULT_AMOUNT = "default_amount_sompi"

    private val _addressFlow = MutableStateFlow<String?>(null)
    val addressFlow: StateFlow<String?> = _addressFlow
    private val _shareFlow = MutableStateFlow(false)
    val shareFlow: StateFlow<Boolean> = _shareFlow
    private val _defaultAmountFlow = MutableStateFlow(0L)
    val defaultAmountFlow: StateFlow<Long> = _defaultAmountFlow

    private fun prefs(c: Context) = c.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun init(context: Context) {
        val app = context.applicationContext
        val p = prefs(app)
        _addressFlow.value = p.getString(KEY_ADDRESS, null)?.takeIf { KaspaAddress.isValid(it) }
        _shareFlow.value = p.getBoolean(KEY_SHARE, false)
        _defaultAmountFlow.value = p.getLong(KEY_DEFAULT_AMOUNT, 0L)
        KaspaPeerDirectory.pinStore = PrefsPinStore(app)
        applyAnnounced()
    }

    /** Announce the address only if one is saved and sharing is switched on. */
    private fun applyAnnounced() {
        LocalKaspaAddress.value = if (_shareFlow.value) _addressFlow.value else null
    }

    /** Saves [input] if it is a valid mainnet address (surrounding spaces ignored). Returns false if rejected. */
    fun saveAddress(context: Context, input: String): Boolean {
        val address = KaspaAddress.normalizeOrNull(input) ?: return false
        prefs(context).edit().putString(KEY_ADDRESS, address).apply()
        _addressFlow.value = address
        applyAnnounced()
        return true
    }

    fun removeAddress(context: Context) {
        // No address means nothing to share, so sharing goes back off too.
        prefs(context).edit().remove(KEY_ADDRESS).putBoolean(KEY_SHARE, false).apply()
        _addressFlow.value = null
        _shareFlow.value = false
        applyAnnounced()
        // The "show in public profile" switch must not carry over to a later address.
        com.bitchat.android.feed.FeedAccount.clearKaspaInProfile(context)
    }

    fun setShare(context: Context, share: Boolean) {
        val effective = share && _addressFlow.value != null
        prefs(context).edit().putBoolean(KEY_SHARE, effective).apply()
        _shareFlow.value = effective
        applyAnnounced()
    }

    fun setDefaultAmount(context: Context, sompi: Long) {
        prefs(context).edit().putLong(KEY_DEFAULT_AMOUNT, sompi.coerceAtLeast(0)).apply()
        _defaultAmountFlow.value = sompi.coerceAtLeast(0)
    }

    /** Panic wipe: own address, share switch, default amount and every remembered peer address. */
    fun wipe(context: Context) {
        val app = context.applicationContext
        prefs(app).edit().clear().commit()
        PrefsPinStore(app).clear()
        KaspaPeerDirectory.clearMemory()
        _addressFlow.value = null
        _shareFlow.value = false
        _defaultAmountFlow.value = 0L
        LocalKaspaAddress.value = null
    }

    private class PrefsPinStore(context: Context) : KaspaPinStore {
        private val p = context.getSharedPreferences(PINS_NAME, Context.MODE_PRIVATE)
        override fun get(peerID: String): String? = p.getString(peerID, null)
        override fun put(peerID: String, address: String) {
            p.edit().putString(peerID, address).apply()
        }
        override fun clear() {
            p.edit().clear().commit()
        }
    }
}
