# Pull Sync Protocol (v1)

Direct peer-to-peer pull synchronization for sealed courier envelopes (`0x04`) between capability-advertising peers, plus parallel mesh-and-internet delivery.

## Capability Bit

- `PeerCapabilities.PULL_SYNC` (`bit 33`, `1L shl 33` in `IdentityAnnouncement` TLV `0x05`): peers that do not advertise this bit (including upstream bitchat clients) are never sent `0xB0`–`0xBF` packets.

## Packet Types (`0xB0`–`0xBF`)

All pull-sync packets are directed (`recipientID` set to the target peer's 8-byte ID), signed with the sender's Ed25519 key, and never flooded:

| Type   | Name             | Max Payload | Purpose |
|--------|------------------|-------------|---------|
| `0xB0` | `PULL_INVENTORY` | 8 KiB       | Lists `0..128` 32-byte `SHA-256(envelope.ciphertext)` inventory IDs |
| `0xB1` | `PULL_WANT`      | 8 KiB       | Requests `1..128` missing inventory IDs from the peer's inventory |
| `0xB2` | `PULL_ENVELOPE`  | 64 KiB      | Streams one requested ID alongside its encoded `CourierEnvelope` |
| `0xB3` | `PULL_ACK`       | 8 KiB       | Acknowledges `1..128` received IDs so the sender clears them from its retry list |

## Wire Format

TLVs use `1 B type + 2 B big-endian unsigned length + value`; unknown TLVs are skipped.

### `PULL_INVENTORY` (`0xB0`), `PULL_WANT` (`0xB1`), `PULL_ACK` (`0xB3`)

- `0x01`: concatenated 32-byte SHA-256 digests (`length % 32 == 0`, `0 <= count <= 128` for `PULL_INVENTORY`, `1 <= count <= 128` for `PULL_WANT`/`PULL_ACK`).

### `PULL_ENVELOPE` (`0xB2`)

- `0x01`: `id` (`32 B`) — `SHA-256(envelope.ciphertext)`
- `0x02`: `envelope` (`1..20480 B`) — TLV-encoded `CourierEnvelope`

## Sync Cadence & Parallel Delivery

- Every `15 s`, each node sends `PULL_INVENTORY` to connected, verified-nearby peers that advertise `PeerCapabilities.PULL_SYNC`.
- Receivers request only inventory IDs neither already carried nor already opened (`PULL_WANT`), verify the digest on `PULL_ENVELOPE`, process via normal courier opening/storage rules, and return `PULL_ACK`.
- When both Bluetooth mesh and Nostr/internet routes are available for a private message, both transports send in parallel and the receiver deduplicates by `messageID`.
