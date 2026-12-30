package app.kyrn.service

import android.Manifest
import android.bluetooth.BluetoothAdapter
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.os.Build
import android.os.PowerManager
import androidx.core.content.ContextCompat
import app.kyrn.shell.NearbyRadio
import app.kyrn.shell.NearbyRadioLogic
import app.kyrn.shell.NearbyRadioState

enum class RadioStatus {
    ENABLED,
    TURNING_ON,
    DISABLED,
    NOT_SUPPORTED
}

object PermissionController {
    fun requiredBlePermissions(sdkInt: Int = Build.VERSION.SDK_INT): List<String> =
        if (sdkInt >= Build.VERSION_CODES.S) {
            listOf(
                Manifest.permission.BLUETOOTH_SCAN,
                Manifest.permission.BLUETOOTH_ADVERTISE,
                Manifest.permission.BLUETOOTH_CONNECT
            )
        } else {
            listOf(Manifest.permission.ACCESS_FINE_LOCATION)
        }

    fun optionalNotificationPermissions(sdkInt: Int = Build.VERSION.SDK_INT): List<String> =
        if (sdkInt >= Build.VERSION_CODES.TIRAMISU) {
            listOf(Manifest.permission.POST_NOTIFICATIONS)
        } else {
            emptyList()
        }

    fun hasRequiredBlePermissions(
        context: Context,
        sdkInt: Int = Build.VERSION.SDK_INT,
        isGranted: (String) -> Boolean = { perm ->
            ContextCompat.checkSelfPermission(context, perm) == PackageManager.PERMISSION_GRANTED
        }
    ): Boolean = requiredBlePermissions(sdkInt).all(isGranted)

    fun permissionsToRequest(
        context: Context,
        sdkInt: Int = Build.VERSION.SDK_INT,
        isGranted: (String) -> Boolean = { perm ->
            ContextCompat.checkSelfPermission(context, perm) == PackageManager.PERMISSION_GRANTED
        }
    ): Array<String> {
        val required = requiredBlePermissions(sdkInt).filterNot(isGranted)
        val optional = optionalNotificationPermissions(sdkInt).filterNot(isGranted)
        return (required + optional).toTypedArray()
    }

    fun radioStatus(context: Context): RadioStatus {
        val hasBle = runCatching {
            context.packageManager.hasSystemFeature(PackageManager.FEATURE_BLUETOOTH_LE)
        }.getOrDefault(false)
        if (!hasBle) return RadioStatus.NOT_SUPPORTED
        val adapter = runCatching {
            (context.getSystemService(Context.BLUETOOTH_SERVICE) as? BluetoothManager)?.adapter
        }.getOrNull() ?: return RadioStatus.NOT_SUPPORTED
        val adapterState = runCatching { adapter.state }.getOrNull()
        return when {
            adapterState == BluetoothAdapter.STATE_ON -> RadioStatus.ENABLED
            adapterState == BluetoothAdapter.STATE_TURNING_ON -> RadioStatus.TURNING_ON
            adapterState == BluetoothAdapter.STATE_OFF ||
                adapterState == BluetoothAdapter.STATE_TURNING_OFF -> RadioStatus.DISABLED
            runCatching { adapter.isEnabled }.getOrDefault(false) -> RadioStatus.ENABLED
            else -> RadioStatus.DISABLED
        }
    }

    fun isLocationServiceSatisfied(context: Context, sdkInt: Int = Build.VERSION.SDK_INT): Boolean {
        if (sdkInt >= Build.VERSION_CODES.S) return true
        val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return false
        return runCatching { lm.isLocationEnabled }.getOrDefault(false)
    }

    fun isBatteryUnrestricted(context: Context): Boolean {
        val pm = context.getSystemService(Context.POWER_SERVICE) as? PowerManager ?: return true
        return runCatching { pm.isIgnoringBatteryOptimizations(context.packageName) }.getOrDefault(true)
    }

    data class RadioSnapshot(
        val status: RadioStatus,
        val hasBlePermissions: Boolean,
        val locationSatisfied: Boolean,
        val userStopped: Boolean,
        val uiState: NearbyRadioState
    )

    fun snapshotAndPublish(context: Context, bleRequired: Boolean = true): RadioSnapshot {
        val status = radioStatus(context)
        val hasBle = hasRequiredBlePermissions(context)
        val locationOk = isLocationServiceSatisfied(context)
        val stopped = SyncForegroundService.userStoppedNearby
        val state = NearbyRadioLogic.state(
            bleRequired = bleRequired,
            permissionsGranted = hasBle,
            status = status,
            locationSatisfied = locationOk,
            userStopped = stopped
        )
        NearbyRadio.state.value = state
        return RadioSnapshot(
            status = status,
            hasBlePermissions = hasBle,
            locationSatisfied = locationOk,
            userStopped = stopped,
            uiState = state
        )
    }

    fun publishRadioState(context: Context, bleRequired: Boolean = true): NearbyRadioState =
        snapshotAndPublish(context, bleRequired).uiState
}
