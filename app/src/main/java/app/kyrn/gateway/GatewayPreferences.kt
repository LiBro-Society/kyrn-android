package app.kyrn.gateway

import android.content.Context
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

object GatewayLinkState {
    @Volatile
    var enabled: Boolean = true

    @Volatile
    var isOnlineProvider: () -> Boolean = { false }

    @Volatile
    var isKaspaOnlineProvider: () -> Boolean = { false }

    fun isAdvertisingGateway(): Boolean = enabled && isOnlineProvider()

    fun isAdvertisingKaspaGateway(): Boolean = enabled && isKaspaOnlineProvider()
}

object GatewayPreferences {
    private const val PREFS_NAME = "kyrn_gateway_prefs"
    private const val KEY_ENABLED = "help_nearby_phones_enabled"

    private val _enabledFlow = MutableStateFlow(true)
    val enabledFlow: StateFlow<Boolean> = _enabledFlow.asStateFlow()

    val isEnabled: Boolean
        get() = _enabledFlow.value

    @Volatile
    private var initialized = false

    @Volatile
    var onToggleChanged: ((Boolean) -> Unit)? = null

    fun init(context: Context) {
        if (initialized) return
        synchronized(this) {
            if (initialized) return
            val prefs = context.applicationContext.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            val saved = prefs.getBoolean(KEY_ENABLED, true)
            _enabledFlow.value = saved
            GatewayLinkState.enabled = saved
            initialized = true
        }
    }

    fun setEnabled(context: Context, enabled: Boolean) {
        val app = context.applicationContext
        init(app)
        app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)
            .edit()
            .putBoolean(KEY_ENABLED, enabled)
            .apply()
        val changed = _enabledFlow.value != enabled
        _enabledFlow.value = enabled
        GatewayLinkState.enabled = enabled
        if (changed) {
            GatewayService.shared.setEnabled(enabled)
            onToggleChanged?.invoke(enabled)
        }
    }

    fun resetForPanic(context: Context): Boolean {
        val app = context.applicationContext
        val committed = runCatching {
            app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit().clear().commit()
        }.getOrDefault(false)
        initialized = false
        _enabledFlow.value = true
        GatewayLinkState.enabled = true
        return committed
    }
}
