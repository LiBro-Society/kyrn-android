package app.kyrn.shell

import android.content.Context
import app.kyrn.service.RadioStatus
import app.kyrn.services.KyrnPrefs
import kotlinx.coroutines.flow.MutableStateFlow

enum class NearbyRadioState {
    READY,
    TURNING_ON,
    BLUETOOTH_OFF,
    LOCATION_OFF,
    STOPPED_BY_USER,
    NEEDS_PERMISSION,
    NOT_SUPPORTED;

    val isReady: Boolean
        get() = this == READY

    val isUnavailableForOffline: Boolean
        get() = this != READY && this != TURNING_ON

    val isFixable: Boolean
        get() = this == BLUETOOTH_OFF ||
            this == LOCATION_OFF ||
            this == STOPPED_BY_USER ||
            this == NEEDS_PERMISSION
}

object NearbyRadioLogic {
    fun state(
        bleRequired: Boolean,
        permissionsGranted: Boolean,
        status: RadioStatus,
        locationSatisfied: Boolean = true,
        userStopped: Boolean = false
    ): NearbyRadioState {
        return when {
            !bleRequired -> NearbyRadioState.READY
            status == RadioStatus.NOT_SUPPORTED -> NearbyRadioState.NOT_SUPPORTED
            !permissionsGranted -> NearbyRadioState.NEEDS_PERMISSION
            userStopped -> NearbyRadioState.STOPPED_BY_USER
            status == RadioStatus.TURNING_ON -> NearbyRadioState.TURNING_ON
            status == RadioStatus.DISABLED -> NearbyRadioState.BLUETOOTH_OFF
            !locationSatisfied -> NearbyRadioState.LOCATION_OFF
            else -> NearbyRadioState.READY
        }
    }
}

object NearbyRadio {
    val state: MutableStateFlow<NearbyRadioState> = MutableStateFlow(NearbyRadioState.READY)

    val batteryUnrestricted: MutableStateFlow<Boolean> = MutableStateFlow(true)

    @Volatile var onFix: (() -> Unit)? = null

    @Volatile var onRefresh: (() -> Unit)? = null

    @Volatile var onOpenBatterySettings: (() -> Unit)? = null
}

object NearbyBatteryHintPrefs {
    private const val KEY_DISMISSED = "nearby_battery_hint_dismissed"

    fun isDismissed(context: Context): Boolean = try {
        KyrnPrefs.shell(context).getBoolean(KEY_DISMISSED, false)
    } catch (_: Exception) {
        false
    }

    fun dismiss(context: Context) {
        try {
            KyrnPrefs.shell(context).edit().putBoolean(KEY_DISMISSED, true).apply()
        } catch (_: Exception) {
        }
    }

    fun clear(context: Context) {
        try {
            KyrnPrefs.removeKey(context, KyrnPrefs.SHELL, KEY_DISMISSED)
        } catch (_: Exception) {
        }
    }
}
