# Device Monitoring Manager — Design and Integration

DeviceMonitoringManager manages BLE device connections and temporary MAC blocklisting.

## Goals

- Maintain a blocklist of device MAC addresses to deny incoming/outgoing connections.
- Drop and block connections that never ANNOUNCE within 15 seconds of establishment.
- Drop and block connections that go silent (no packets) for over 60 seconds.
- Block devices that experience 5 error disconnects within a 5-minute window.
- Auto-unblock devices after 15 minutes.

## Implementation Overview

File: `app/src/main/java/com/bitchat/android/mesh/DeviceMonitoringManager.kt`

- Thread-safe maps with coroutine-based timers.
- Minimal surface area: a few clearly named entry points to hook into existing flows.
- Callbacks to perform disconnects without coupling to GATT APIs.

Key logic:
- `isBlocked(address)`: check if a MAC is blocked (auto-clears on expiry).
- `block(address, reason)`: add MAC to blocklist (15m), disconnect via callback, auto-unblock later.
- `onConnectionEstablished(address)`: start 15s “first ANNOUNCE” timer and a 60s inactivity timer.
- `onAnnounceReceived(address)`: cancel the 15s ANNOUNCE timer for that device.
- `onAnyPacketReceived(address)`: refresh 60s inactivity timer.
- `onDeviceDisconnected(address, status)`: track error disconnects and block on 5 within 5 minutes.

Timers:
- ANNOUNCE timer: 15 seconds from connection establishment.
- Inactivity timer: resets on any packet; fires after 60 seconds of silence.
- Blocklist TTL: 15 minutes per device (auto-unblock job per entry).

## Integration Points

1) Connection Manager (`BluetoothConnectionManager.kt`)
- Owns the `DeviceMonitoringManager` instance and provides a `disconnectCallback` that:
  - disconnects client GATT connections via `BluetoothConnectionTracker`.
  - cancels server connections via `BluetoothGattServer.cancelConnection`.
- `componentDelegate.onPacketReceived` notifies per-device activity to the monitor.

2) GATT Client (`BluetoothGattClientManager.kt`)
- Receives `deviceMonitor` in its constructor.
- Denies outgoing connections (from scan or direct connect) if the MAC is blocked.
- On connection setup complete (after CCCD enable), calls `deviceMonitor.onConnectionEstablished(addr)`.
- On incoming packet (`onCharacteristicChanged`), calls `deviceMonitor.onAnyPacketReceived(addr)`.
- On disconnect, calls `deviceMonitor.onDeviceDisconnected(addr, status)` to track error bursts.

3) GATT Server (`BluetoothGattServerManager.kt`)
- Receives `deviceMonitor` in its constructor.
- On incoming connection, immediately denies (`cancelConnection`) if blocked, before tracking it.
- On connection setup complete (descriptor enable) and after initial connect, calls `onConnectionEstablished(addr)`.
- On packet write, calls `deviceMonitor.onAnyPacketReceived(addr)`.
- On disconnect, calls `deviceMonitor.onDeviceDisconnected(addr, status)`.

4) ANNOUNCE Binding
- File: `BluetoothMeshService.kt` (in the ANNOUNCE handler where we first map device → peer)

## Behavior Summary

- Blocked devices:
  - Outgoing: client will not initiate connections.
  - Incoming: server cancels the connection immediately.
  - Existing connection: monitor disconnects instantly and blocks for 15 minutes.

- No ANNOUNCE within 15s of connection:
  - Connection is dropped and device is blocked for 15 minutes.

- No packets for >60s:
  - Connection is dropped and device is blocked for 15 minutes.

- >=5 error disconnects within 5 minutes:
  - Device is blocked for 15 minutes.

- Auto-unblock:
  - Every block entry automatically expires after 15 minutes.

## Panic Triple-Tap

- Emergency wipe (triple-tapping the app mark on the Nearby screen) clears the device blocklist and all device tracking:
  - Calls `BluetoothMeshService.clearAllInternalData()` which triggers `BluetoothConnectionManager.clearDeviceMonitoringAndTracking()`.
  - This disconnects active connections, clears the monitor’s blocklist and timers, and resets the `BluetoothConnectionTracker` state.

## Notes and Rationale

- The monitoring manager is intentionally decoupled from GATT specifics via a disconnect callback. This keeps responsibilities separate and avoids plumbing GATT instances through unrelated classes.
- Packet activity is captured in both client and server data paths as early as possible to ensure the inactivity timer is accurate even before higher-level processing.
- The “first ANNOUNCE” check uses the same mapping event that sets `addressPeerMap` to avoid false positives on unverified announces.

