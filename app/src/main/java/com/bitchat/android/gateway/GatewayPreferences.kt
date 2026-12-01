package com.bitchat.android.gateway

import android.content.Context
import com.bitchat.android.model.LocalGatewayState
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow

/**
 * Persistent preference for Gateway mode ("Help nearby phones without internet").
 * Defaults to ON (`true`) so any device with internet relays for nearby offline peers until opted out.
 */
object GatewayPreferences {
    private const val PREFS_NAME = "bitchat_gateway_prefs"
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
            LocalGatewayState.enabled = saved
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
        LocalGatewayState.enabled = enabled
        if (changed) {
            GatewayService.shared.setEnabled(enabled)
            onToggleChanged?.invoke(enabled)
        }
    }

    /** Reset gateway preference to default during a panic wipe (does not alter user's own outbox). */
    fun resetForPanic(context: Context) {
        val app = context.applicationContext
        app.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE).edit().clear().apply()
        initialized = false
        _enabledFlow.value = true
        LocalGatewayState.enabled = true
    }
}
