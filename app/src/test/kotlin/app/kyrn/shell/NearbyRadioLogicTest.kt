package app.kyrn.shell

import app.kyrn.service.RadioStatus
import org.junit.Assert.assertEquals
import org.junit.Test

class NearbyRadioLogicTest {
    @Test
    fun ble_required_granted_enabled() {
        assertEquals(
            NearbyRadioState.READY,
            NearbyRadioLogic.state(bleRequired = true, permissionsGranted = true, status = RadioStatus.ENABLED)
        )
    }

    @Test
    fun ble_required_granted_disabled() {
        assertEquals(
            NearbyRadioState.BLUETOOTH_OFF,
            NearbyRadioLogic.state(bleRequired = true, permissionsGranted = true, status = RadioStatus.DISABLED)
        )
    }

    @Test
    fun ble_required_granted_not_supported() {
        assertEquals(
            NearbyRadioState.NOT_SUPPORTED,
            NearbyRadioLogic.state(bleRequired = true, permissionsGranted = true, status = RadioStatus.NOT_SUPPORTED)
        )
    }

    @Test
    fun ble_required_denied_enabled() {
        assertEquals(
            NearbyRadioState.NEEDS_PERMISSION,
            NearbyRadioLogic.state(bleRequired = true, permissionsGranted = false, status = RadioStatus.ENABLED)
        )
    }

    @Test
    fun ble_required_denied_disabled() {
        assertEquals(
            NearbyRadioState.NEEDS_PERMISSION,
            NearbyRadioLogic.state(bleRequired = true, permissionsGranted = false, status = RadioStatus.DISABLED)
        )
    }

    @Test
    fun ble_required_denied_not_supported() {
        assertEquals(
            NearbyRadioState.NOT_SUPPORTED,
            NearbyRadioLogic.state(bleRequired = true, permissionsGranted = false, status = RadioStatus.NOT_SUPPORTED)
        )
    }

    @Test
    fun ble_not_required_granted_enabled() {
        assertEquals(
            NearbyRadioState.READY,
            NearbyRadioLogic.state(bleRequired = false, permissionsGranted = true, status = RadioStatus.ENABLED)
        )
    }

    @Test
    fun ble_not_required_granted_disabled() {
        assertEquals(
            NearbyRadioState.READY,
            NearbyRadioLogic.state(bleRequired = false, permissionsGranted = true, status = RadioStatus.DISABLED)
        )
    }

    @Test
    fun ble_not_required_granted_not_supported() {
        assertEquals(
            NearbyRadioState.READY,
            NearbyRadioLogic.state(bleRequired = false, permissionsGranted = true, status = RadioStatus.NOT_SUPPORTED)
        )
    }

    @Test
    fun ble_not_required_denied_enabled() {
        assertEquals(
            NearbyRadioState.READY,
            NearbyRadioLogic.state(bleRequired = false, permissionsGranted = false, status = RadioStatus.ENABLED)
        )
    }

    @Test
    fun ble_not_required_denied_disabled() {
        assertEquals(
            NearbyRadioState.READY,
            NearbyRadioLogic.state(bleRequired = false, permissionsGranted = false, status = RadioStatus.DISABLED)
        )
    }

    @Test
    fun ble_not_required_denied_not_supported() {
        assertEquals(
            NearbyRadioState.READY,
            NearbyRadioLogic.state(bleRequired = false, permissionsGranted = false, status = RadioStatus.NOT_SUPPORTED)
        )
    }

    @Test
    fun turning_on_location_off_and_user_stopped_states() {
        assertEquals(
            NearbyRadioState.TURNING_ON,
            NearbyRadioLogic.state(bleRequired = true, permissionsGranted = true, status = RadioStatus.TURNING_ON)
        )
        assertEquals(
            NearbyRadioState.LOCATION_OFF,
            NearbyRadioLogic.state(
                bleRequired = true,
                permissionsGranted = true,
                status = RadioStatus.ENABLED,
                locationSatisfied = false
            )
        )
        assertEquals(
            NearbyRadioState.BLUETOOTH_OFF,
            NearbyRadioLogic.state(
                bleRequired = true,
                permissionsGranted = true,
                status = RadioStatus.DISABLED,
                locationSatisfied = false
            )
        )
        assertEquals(
            NearbyRadioState.STOPPED_BY_USER,
            NearbyRadioLogic.state(
                bleRequired = true,
                permissionsGranted = true,
                status = RadioStatus.ENABLED,
                userStopped = true
            )
        )
        assertEquals(
            NearbyRadioState.STOPPED_BY_USER,
            NearbyRadioLogic.state(
                bleRequired = true,
                permissionsGranted = true,
                status = RadioStatus.DISABLED,
                userStopped = true
            )
        )
        assertEquals(
            NearbyRadioState.NEEDS_PERMISSION,
            NearbyRadioLogic.state(
                bleRequired = true,
                permissionsGranted = false,
                status = RadioStatus.ENABLED,
                userStopped = true
            )
        )
    }
}
