package app.kyrn.service

import android.Manifest
import android.bluetooth.BluetoothManager
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import android.os.Build
import androidx.core.content.ContextCompat
import app.kyrn.shell.NearbyRadio
import app.kyrn.shell.NearbyRadioLogic
import app.kyrn.shell.NearbyRadioState

enum class RadioStatus {
    ENABLED,
    DISABLED,
    NOT_SUPPORTED
}

/**
 * Clean-room permission and radio-readiness helper (pure MPL-2.0).
 * Replaces the legacy `app.kyrn.onboarding.*` package.
 */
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
        return if (runCatching { adapter.isEnabled }.getOrDefault(false)) {
            RadioStatus.ENABLED
        } else {
            RadioStatus.DISABLED
        }
    }

    fun isLocationServiceSatisfied(context: Context, sdkInt: Int = Build.VERSION.SDK_INT): Boolean {
        if (sdkInt >= Build.VERSION_CODES.S) return true
        val lm = context.getSystemService(Context.LOCATION_SERVICE) as? LocationManager ?: return false
        return runCatching { lm.isLocationEnabled }.getOrDefault(false)
    }

    fun publishRadioState(context: Context, bleRequired: Boolean = true): NearbyRadioState {
        val status = radioStatus(context)
        val granted = hasRequiredBlePermissions(context) && isLocationServiceSatisfied(context)
        val state = NearbyRadioLogic.state(
            bleRequired = bleRequired,
            permissionsGranted = granted,
            status = status
        )
        NearbyRadio.state.value = state
        return state
    }
}
