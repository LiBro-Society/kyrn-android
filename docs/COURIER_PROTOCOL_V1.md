# Courier Protocol and One-Time Prekeys (v1)

Store-and-forward delivery for offline mesh peers using sealed envelopes (`0x04`) and gossiped one-time prekey bundles (`0x24`).

## Capabilities

- `PeerCapabilities.PREKEYS` (`bit 0`, `0x0001` in `IdentityAnnouncement` TLV `0x05`): indicates support for receiving `0x24` prekey bundles and forward-secret prekey-sealed courier envelopes.

## Packet Types

| Type   | Name               | Max Payload | Addressing              | Signing |
|--------|--------------------|-------------|-------------------------|---------|
| `0x04` | `COURIER_ENVELOPE` | 64 KiB      | 8-byte `recipientID`    | Signed when deposited; courier handover/drop skips inner trust reliance on packet sig (inner Noise X authenticates sender) |
| `0x24` | `PREKEY_BUNDLE`    | 4 KiB       | Broadcast (`null`)      | Signed by owner's Ed25519 key (`bitchat-prekey-bundle-v1` + outer packet signature) |

## `PrekeyBundle` (`0x24`) Wire Layout

Top-level TLV records (`1 B type + 2 B BE unsigned length + value`, unknown TLVs skipped):

- `0x01`: `noiseStaticPublicKey` (`32 B`) — owner's Curve25519 static public key
- `0x02`: `prekeys` (`36 * N` B, `1 <= N <= 8`) — concatenation of `(id: uint32 BE, publicKey: 32 B)` with unique `id`s
- `0x03`: `generatedAt` (`uint64 BE`, milliseconds since Unix epoch; strictly monotonic per device)
- `0x04`: `signature` (`64 B`) — Ed25519 signature over `signableBytes()`

`signableBytes()` layout:

```
[len(context) = 24 (1 B)]
["bitchat-prekey-bundle-v1" (24 B)]
[noiseStaticPublicKey (32 B)]
[prekeys.count (1 B)]
[for each prekey: uint32 BE id (4 B) || publicKey (32 B)]
[generatedAt uint64 BE (8 B)]
```

### Prekey Rotation Policy

- Batch size: `8` one-time Curve25519 prekeys.
- Replenish threshold: when unconsumed count drops below `3`, generate up to `8` new prekeys and gossip immediately.
- Consumed grace period: keep a consumed prekey private key for `48 hours` to allow redelivery of spray-and-wait / bridge duplicates, then purge it permanently.
- Unconsumed expiration: prune unconsumed prekeys older than `30 days` and replace with a fresh batch.
- Receiver bundle cache: cap `200` peers (LRU by `updatedAt`), max sealing age `7 days`, per-`messageID` prekey assignment reuse across retries/couriers.

## `CourierEnvelope` (`0x04`) Wire Layout

Top-level TLV records (`1 B type + 2 B BE unsigned length + value`, unknown TLVs skipped):

- `0x01`: `recipientTag` (`16 B`) — `HMAC-SHA256(key = recipientNoiseStaticKey, message = "bitchat-courier-tag-v1" || uint32_be(epochDay))[0..15]`, where `epochDay = floor(unixSeconds / 86400)`. Receivers check `epochDay - 1`, `epochDay`, and `epochDay + 1`.
- `0x02`: `expiry` (`uint64 BE`, milliseconds since epoch) — `24 h` lifetime (couriers reject `expiry > now + 25 h`).
- `0x03`: `ciphertext` (`1..16384 B`) — Noise X sealed `[0x01 || PrivateMessagePacket]`.
- `0x04`: `copies` (`1 B`, optional) — omitted when `1`; clamped into `1..8`.
- `0x05`: `prekeyID` (`uint32 BE`, optional) — omitted when sealed to the recipient's static key instead of a one-time prekey.

## Noise X Sealing

Uses `Noise_X_25519_ChaChaPoly_SHA256`:

- **Prekey-sealed** (`prekeyID != null`, forward-secret): responder static is the recipient's one-time prekey, prologue is `"bitchat-prekey-v1" || uint32_be(prekeyID)`.
- **Static-sealed fallback** (`prekeyID == null`, not forward-secret): responder static is the recipient's long-term Curve25519 key, prologue is `"bitchat-courier-v1"`. Messages opened without a one-time prekey are flagged in message details.

## Storage Quotas, Trust Tiers, and Spray-and-Wait

- Store capacity: `40` carried envelopes total, max `20` from verified-tier depositors.
- Depositor tiers:
  - **Favorite (`5` max/depositor)**: mutual bitchat favorite or mutual Nostr follow. Favorite mail is never evicted for verified mail.
  - **Verified (`2` max/depositor)**: direct verified nearby peer (`isVerifiedNearby`).
  - Unverified peers cannot deposit.
- Sender deposits each offline message to up to `3` eligible couriers.
- Spray-and-wait splits `copies` in half (`copies / 2`) when encountering other eligible couriers (`copies > 1`), delivers and retires on verified direct encounter, and sends a throttled copy (`copies = 1`) on relayed encounters.

## Relay Drops (`kind 1401`)

When internet relays are available, sealed courier envelopes are also parked on Nostr relays as `kind 1401` events:

- Tags: `["x", <recipientTagHex>]` and `["expiration", <unixSeconds>]` (NIP-40).
- Content: Base64-encoded TLV `CourierEnvelope` (`<= 20 KiB`), `copies = 1`.
- Signing key: fresh ephemeral secp256k1 throwaway keypair generated per drop publish.
- Pending queue cap `20`, held third-party envelope republish cooldown `30 min`, watched verified nearby peer cap `16` (`3` adjacent-day `#x` tags each).
- Persistent SQLite dedup records confirmed publishes and processed drop event IDs for `24 h` and clears on panic wipe.
- Own drop publish/receive runs whenever relays are connected; third-party peer tag watching and held-envelope publishing run while gateway forwarding is enabled (on by default).

