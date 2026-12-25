package app.kyrn.kaspa

import android.content.Context
import app.kyrn.kaspa.core.KaspaAddress
import app.kyrn.kaspa.core.KaspaPeerDirectory
import app.kyrn.kaspa.core.KaspaPinStore
import app.kyrn.kaspa.core.LocalKaspaAddress
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import app.kyrn.feed.FeedAccount
import app.kyrn.wallet.AssetAmount
import app.kyrn.wallet.AssetId
import java.math.BigInteger

object KaspaPreferenceManager {
    private const val PREFS_NAME = "kaspa_settings"
    private const val PINS_NAME = "kaspa_peer_pins"
    private const val KEY_ADDRESS = "own_address"
    private const val KEY_SHARE = "share_address"
    private const val KEY_DEFAULT_AMOUNT = "default_amount_sompi"
    private const val KEY_LAST_TIP_ASSET = "last_tip_asset"
    private const val KEY_DEFAULT_USDC_UNITS = "default_amount_usdc_units"
    private const val KEY_DEFAULT_ETH_WEI = "default_amount_eth_wei"

    private val _addressFlow = MutableStateFlow<String?>(null)
    val addressFlow: StateFlow<String?> = _addressFlow
    private val _shareFlow = MutableStateFlow(false)
    val shareFlow: StateFlow<Boolean> = _shareFlow
    private val _defaultAmountFlow = MutableStateFlow(0L)
    val defaultAmountFlow: StateFlow<Long> = _defaultAmountFlow
    private val _lastTipAssetFlow = MutableStateFlow<AssetId?>(null)
    val lastTipAssetFlow: StateFlow<AssetId?> = _lastTipAssetFlow
    private val _defaultUsdcAmountFlow = MutableStateFlow<BigInteger?>(null)
    val defaultUsdcAmountFlow: StateFlow<BigInteger?> = _defaultUsdcAmountFlow
    private val _defaultEthAmountFlow = MutableStateFlow<BigInteger?>(null)
    val defaultEthAmountFlow: StateFlow<BigInteger?> = _defaultEthAmountFlow

    private fun prefs(c: Context) = c.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

    fun init(context: Context) {
        val app = context.applicationContext
        val p = prefs(app)
        _addressFlow.value = p.getString(KEY_ADDRESS, null)?.takeIf { KaspaAddress.isValid(it) }
        _shareFlow.value = p.getBoolean(KEY_SHARE, false)
        _defaultAmountFlow.value = p.getLong(KEY_DEFAULT_AMOUNT, 0L).coerceAtLeast(0L)
        _lastTipAssetFlow.value = AssetId.fromWireId(p.getString(KEY_LAST_TIP_ASSET, null))
        _defaultUsdcAmountFlow.value = parsePositiveBigInt(p.getString(KEY_DEFAULT_USDC_UNITS, null))
        _defaultEthAmountFlow.value = parsePositiveBigInt(p.getString(KEY_DEFAULT_ETH_WEI, null))
        KaspaPeerDirectory.pinStore = PrefsPinStore(app)
        applyAnnounced()
    }

    private fun applyAnnounced() {
        LocalKaspaAddress.value = if (_shareFlow.value) _addressFlow.value else null
    }

    fun saveAddress(context: Context, input: String): Boolean {
        val address = KaspaAddress.normalizeOrNull(input) ?: return false
        prefs(context).edit().putString(KEY_ADDRESS, address).apply()
        _addressFlow.value = address
        applyAnnounced()
        return true
    }

    fun removeAddress(context: Context) {
        prefs(context).edit().remove(KEY_ADDRESS).putBoolean(KEY_SHARE, false).apply()
        _addressFlow.value = null
        _shareFlow.value = false
        applyAnnounced()
        FeedAccount.clearKaspaInProfile(context)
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

    fun rememberedAmountFor(asset: AssetId): AssetAmount? = when (asset) {
        AssetId.KAS -> _defaultAmountFlow.value.takeIf { it > 0L }?.let {
            AssetAmount(AssetId.KAS, BigInteger.valueOf(it))
        }
        AssetId.USDC_BASE -> _defaultUsdcAmountFlow.value?.takeIf { it > BigInteger.ZERO }?.let {
            AssetAmount(AssetId.USDC_BASE, it)
        }
        AssetId.ETH_BASE -> _defaultEthAmountFlow.value?.takeIf { it > BigInteger.ZERO }?.let {
            AssetAmount(AssetId.ETH_BASE, it)
        }
    }

    fun saveRememberedTip(context: Context, amount: AssetAmount) {
        if (!amount.isPositive) return
        val editor = prefs(context).edit()
        when (amount.asset) {
            AssetId.KAS -> {
                if (amount.units > BigInteger.valueOf(Long.MAX_VALUE)) return
                val sompi = amount.units.toLong()
                if (sompi <= 0L) return
                editor.putLong(KEY_DEFAULT_AMOUNT, sompi)
                _defaultAmountFlow.value = sompi
            }
            AssetId.USDC_BASE -> {
                editor.putString(KEY_DEFAULT_USDC_UNITS, amount.units.toString())
                _defaultUsdcAmountFlow.value = amount.units
            }
            AssetId.ETH_BASE -> {
                editor.putString(KEY_DEFAULT_ETH_WEI, amount.units.toString())
                _defaultEthAmountFlow.value = amount.units
            }
        }
        editor.putString(KEY_LAST_TIP_ASSET, amount.asset.wireId)
        editor.apply()
        _lastTipAssetFlow.value = amount.asset
    }

    private fun parsePositiveBigInt(raw: String?): BigInteger? {
        val trimmed = raw?.trim() ?: return null
        if (trimmed.isEmpty() || !trimmed.all { it in '0'..'9' }) return null
        val parsed = try {
            BigInteger(trimmed)
        } catch (_: NumberFormatException) {
            return null
        }
        return parsed.takeIf { it > BigInteger.ZERO }
    }

    fun wipe(context: Context): Boolean {
        val app = context.applicationContext
        val prefsCleared = try {
            prefs(app).edit().clear().commit()
        } catch (_: Exception) {
            false
        }
        val pinsCleared = try {
            app.getSharedPreferences(PINS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
        } catch (_: Exception) {
            false
        }
        KaspaPeerDirectory.clearMemory()
        _addressFlow.value = null
        _shareFlow.value = false
        _defaultAmountFlow.value = 0L
        _lastTipAssetFlow.value = null
        _defaultUsdcAmountFlow.value = null
        _defaultEthAmountFlow.value = null
        LocalKaspaAddress.value = null
        return prefsCleared && pinsCleared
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
