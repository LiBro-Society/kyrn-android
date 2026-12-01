# LAN / Hotspot Transport

Enables two phones sharing an offline Wi-Fi network or connected through one phone's hotspot to discover each other via Android NSD and exchange standard `BitchatPacket` frames over TCP while keeping Bluetooth LE active for discovery and fallback.

## Discovery (Android NSD)
- **Eligibility (`LanDiscoveryPolicy`):** NSD registration and discovery run **only** when the phone hosts a hotspot or is on a Wi-Fi network without `NetworkCapabilities.NET_CAPABILITY_VALIDATED`. Eligibility is re-evaluated at `start()`, on Wi-Fi `NetworkCallback` changes, on `android.net.wifi.WIFI_AP_STATE_CHANGED` broadcasts, and on every 30 s keepalive tick so hotspot hosts with no Wi-Fi client network still activate discovery promptly. On normal validated-internet Wi-Fi networks, NSD registration and discovery stay off so no service advertisement or peer identifier leaks onto public/home LANs.
- **Service type:** `_p2pmesh._tcp.` (neutral RFC 6763 DNS-SD type, containing no app name).
- **Instance name:** `m-<8 random hex chars>` freshly generated per session (e.g. `m-4f91a2c8`).
- **TXT attributes:** None. Neither the app name nor the mesh `peerID` appears in NSD service type, instance name, or TXT records; peers learn each other's identity only from the signed `ANNOUNCE` packet exchanged after TCP connect.
- **Multicast lock:** `WifiManager.MulticastLock` (`p2pmesh-nsd`, non-reference-counted) acquired while NSD is active and released immediately when NSD stops or the network becomes validated internet.
- **Port & interfaces:** TCP `ServerSocket(0)` bound on `0.0.0.0` **only while discovery is active** (closed immediately when switching onto a validated-internet Wi-Fi network, keeping already-verified peer links open and closing unverified ones) so both shared Wi-Fi and portable/local-only Wi-Fi hotspot interfaces are reachable when needed without leaving an open port on home/café Wi-Fi.
- **Anti-collision dialing:** Initial dialing uses lexical order of the random NSD session instance names (`localInstanceName < remote.serviceName`), with a `5000 ms` reverse-dial fallback. After both signed `ANNOUNCE` packets verify, simultaneous duplicate sockets between the same pair of peers are deterministically collapsed by `peerID` (smaller `peerID` keeps outbound, larger keeps inbound).

## Wire Framing (TCP Stream)
Each frame over TCP uses a 4-byte big-endian length prefix matching `SyncedSocket`:

```
+---------------------------+----------------------------------------+
| Length (4 bytes, int32 BE)| BitchatPacket binary payload (N bytes) |
+---------------------------+----------------------------------------+
```

- **Maximum frame size:** `65_536` bytes (`64 KiB`). Negative lengths or lengths `> 65_536` close the link immediately.
- **Per-IP link limits:** At most `4` unverified links total and `2` unverified links per remote IP at any time; any link that has not delivered a verified `ANNOUNCE` within `10_000 ms` is closed automatically (empty keepalives do not extend this deadline). At most `2` verified LAN links are allowed per remote IP; a third verified link from the same IP is closed.
- **Keepalive:** Length `0` (empty frame) sent every `30_000 ms`; read timeout `90_000 ms`.
- **Packets, Noise, and Dedup:** Identical `BitchatPacket.toBinaryData()` / `fromBinaryData()` wire bytes flow directly into `BluetoothMeshService`'s `PacketProcessor`, `SecurityManager`, `EncryptionService`, `PacketRelayManager`, and `PeerManager`. The dialer sends its signed `ANNOUNCE` (`ttl = MAX_TTL`) on connect; inbound links emit zero bytes until the remote peer's `ANNOUNCE` passes signature verification, then send our signed `ANNOUNCE` back. Links are promoted for routing only after verification succeeds.
- **Fallback:** Directed sends (`sendToPeer`, courier, carrier) try an active verified LAN link first and fall back to BLE immediately if no LAN link exists or TCP write fails. Broadcasts/relays forward across non-ingress LAN and BLE links with shared dedup.

## Differences from OSHI (`CrossPlatformMesh`)
OSHI (`CrossPlatformMesh.swift`) is Swift/iOS-only (`Network.framework` NWListener/NWBrowser Bonjour + `bridge100` interface and a separate transport stack). This implementation adapts the idea to Android using `android.net.nsd.NsdManager`, `WifiManager.MulticastLock`, `ConnectivityManager` validation gating, and Java `ServerSocket`/`Socket`, integrated directly inside `BluetoothMeshService` so Bluetooth discovery, Noise sessions, and relay deduplication are shared rather than duplicated.
