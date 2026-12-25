package app.kyrn.shell

import app.kyrn.service.RadioStatus
import kotlinx.coroutines.flow.MutableStateFlow

enum class NearbyRadioState { READY, NEEDS_PERMISSION, BLUETOOTH_OFF, NOT_SUPPORTED }

object NearbyRadioLogic {
    fun state(bleRequired: Boolean, permissionsGranted: Boolean, status: RadioStatus): NearbyRadioState {
        return when {
            !bleRequired -> NearbyRadioState.READY
            status == RadioStatus.NOT_SUPPORTED -> NearbyRadioState.NOT_SUPPORTED
            !permissionsGranted -> NearbyRadioState.NEEDS_PERMISSION
            status == RadioStatus.DISABLED -> NearbyRadioState.BLUETOOTH_OFF
            else -> NearbyRadioState.READY
        }
    }
}

object NearbyRadio {
    val state: MutableStateFlow<NearbyRadioState> = MutableStateFlow(NearbyRadioState.READY)

    @Volatile var onFix: (() -> Unit)? = null
}
