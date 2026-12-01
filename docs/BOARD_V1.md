# Nearby Board (v1)

A 7-day local board. It merges signed board posts with public mesh messages heard nearby on this mesh, kept on disk with caps. This document specifies the engine in `com.bitchat.android.board`.

## Sources

- Upstream: `permissionlesstech/bitchat` (iOS/Swift), `bitchat/Protocols/BoardPackets.swift`, `bitchat/Services/Board/BoardStore.swift`, `bitchat/Sync/GossipSyncManager.swift`, `SyncTypeFlags.swift`. Introduced July 2026 ("Geohash bulletin board", upstream PR #1379). It has tests and golden-style round-trip tests.
- Licence: upstream bitchat is the Unlicense (public domain), so porting is unrestricted. (`bitchat-android` is GPL-3.0 and has no board code.)
- Dependencies: none on `announceV2` (`0x2C`) or `PeerIDRotation`. A post is self-authenticating: it embeds the author's Ed25519 key and signature, so it verifies without the author's announce.
- Wire format: uses type byte `0x23` (`MessageType.BOARD_POST`) and the upstream TLV payload byte for byte.
- Board sync uses the optional `types` TLV (`0x04`) of `REQUEST_SYNC`.
- Upstream's own board has no public-message twin; the pairing with a stock public message is our addition (see Posting).

## Packet

`BitchatPacket.type = 0x23`, broadcast (no recipient), signed with the normal packet signature, relayed like other public packets (fragmented by the existing path if needed). The payload is a TLV list (`1 B type + 2 B big-endian length + value`), the same framing as `REQUEST_SYNC`. Unknown TLVs are skipped.

| TLV | Field | Rule |
|-----|-------|------|
| `0x01` | kind | 1 B: `0x01` post, `0x02` tombstone |
| `0x02` | postID | 16 B random |
| `0x03` | geohash | UTF-8, 0..12 chars of `0123456789bcdefghjkmnpqrstuvwxyz`; we send empty (mesh-local board) |
| `0x04` | content | UTF-8, 1..512 bytes (post) |
| `0x05` | authorSigningKey | 32 B Ed25519 public key |
| `0x06` | authorNickname | UTF-8, 0..64 bytes (post) |
| `0x07` | createdAt | u64 big-endian, ms (post) |
| `0x08` | expiresAt | u64 big-endian, ms; `createdAt < expiresAt <= createdAt + 7 d` (post) |
| `0x09` | flags | 1 B; bit0 = urgent (post). We send 0 |
| `0x0A` | signature | 64 B Ed25519 |
| `0x0B` | deletedAt | u64 big-endian, ms (tombstone) |

Encode order is fixed as in the table (post: 01,02,03,04,05,06,07,08,09,0A; tombstone: 01,02,05,0B,0A). Largest post payload with an empty geohash is 736 bytes.

### What is signed

Ed25519 over canonical bytes. `ctx` = 1 B length + ASCII; `lp(x)` = 2 B big-endian length + bytes; `u64` big-endian.

- Post: `ctx("bitchat-board-v1") || postID || lp(geohash) || lp(content) || authorSigningKey || lp(nickname) || u64(createdAt) || u64(expiresAt) || flags`
- Tombstone: `ctx("bitchat-board-del-v1") || postID || u64(deletedAt)`

### Signing key

The app's existing Ed25519 announce-bound signing key (the key that signs our packets and our announce). A post is attributed to a **sender peer** by the signing key: the peer whose announce carries that key. The engine takes a lookup `signingKey -> (peerID, boundAccountKey?)`; if none is known, the item shows with the peer unknown and no account. The packet's `senderID` is never trusted for attribution (relays keep it, but it is outside the post signature).

## Expiry and clock

- A post lives until `min(expiresAt, createdAt + 7 d)`; we write `createdAt + 7 d`.
- Receive-time checks (one chokepoint for radio, sync and disk reload): drop if `expiresAt <= now`; drop if `createdAt > now + 1 h` or `expiresAt > now + 7 d + 1 h`.
- Stock public messages: expire 7 days after the time we heard them (their timestamps are not trusted beyond `now`).
- A sweep runs at start-up, on every insert and hourly.

## Tombstones

A valid tombstone (signature by the post's `authorSigningKey`, matching `postID`) removes the post and blocks it re-entering. It is kept until the post's original expiry (or `deletedAt + 7 d` for an orphan, capped at `now + 7 d + 1 h`). Orphan tombstones (post never seen): max 5 per author, 100 total. Tombstones sync like posts. Our posting API can delete our own posts.

## Storage

Own SQLite file (`board.db`), nothing in memory only. One `items` table; `source` is `BOARD` or `PUBLIC_MESH`.

- Common: `id`, `source`, `sender_peer` (hex, nullable), `signing_key` (BLOB, nullable), `nickname`, `text`, `created_at_ms`, `heard_at_ms`, `expires_at_ms`, `content_hash` (SHA-256 of the UTF-8 text).
- Board rows also keep `post_id`, `flags`, `signature` and the full encoded `0x23` packet (needed to serve sync with the original signature). Tombstone rows keep their packet.
- Public rows keep the packet id used by `GossipSyncManager`, so a message is not stored twice.
- Never logged: text, keys. Peer IDs only shortened, at debug level.

## Caps

| Cap | Value |
|-----|-------|
| Board posts, total | 200 |
| Board posts, per author signing key | 5 |
| Stock public messages, total | 300 |
| Stock public messages, per sender peer | 20 |
| Orphan tombstones | 100 total, 5 per author |

Board caps equal upstream's. Eviction: oldest first, after the per-author cap, then the total. An evicted-on-arrival post is still valid and still relayed (as upstream). Public messages never evict board posts and the reverse. The list shows both together, newest first.

## Dedup

- Board: by `postID`; a second copy is a duplicate. A tombstoned `postID` is rejected.
- Between sources: one visible item for the same sender peer and `content_hash` within 2 minutes (our own posting sends a board packet and a public message). The board item wins; the public row is not stored or is removed. Different sender peer, or a gap over 2 minutes, stays two items.
- Public messages: also by packet id (relay echoes).

## Sync

Board packets ride `REQUEST_SYNC` (`0x21`) as main bitchat does: the optional `types` TLV (`0x04`) is a little-endian bitfield (1..8 bytes); board = bit 8 (`SyncTypeFlags.board`, bytes `00 01`). The TLV is additive and identical to main bitchat.

- **Encoding.** A request without `types` encodes byte for byte as before (tested against hand-written bytes). With `types` the TLV is appended after TLVs `01`, `02`, `03`. A `0x04` of length 0 or over 8 bytes is ignored (the request counts as having no `types`).
- **Answering.** A request whose `types` has the board bit is answered with the board packets (posts and tombstones) the filter does not contain, `ttl = 0`, directed to the asker, no freshness window, newest first. A request without the board bit never gets board packets. A board-**only** request gets no normal reply; every other request (no `types`, other bits, unknown bits) keeps its normal reply exactly as before.
- **Rate limits.** At most one board reply per peer per 30 s, and at most 200 packets per reply. Our own requests to one neighbour are spaced 30 s apart as well.
- **Who we ask.** Board requests are never broadcast: a peer that ignores `0x04` would answer with its whole normal message set every 60 s. We send one only directly to a connected direct neighbour that has shown it speaks board: a valid `0x23` from it (attributed by signing key, see Packet), or a board-type request from it. No evidence, no request. Evidence is kept in memory only, 64 peers at most. Requests go every 60 s.
- **Decoder.** A request with `0x04` but missing, zero or oversized GCS fields is dropped as today (never an exception, never a board reply); an empty filter with `0x04` is valid and means "send everything".
- The GCS filter is built over `PacketIdUtil` ids of our live board packets (1 % false-positive rate, at most 256 bytes).

Public mesh messages are already synced by the existing mechanism; the board only records them. Stock public messages over 2 KiB are not stored.

## Posting

One call, `post(text)`:

1. Trim; reject empty or over 512 UTF-8 bytes.
2. Build and sign the post (geohash empty, flags 0, `createdAt = now`, `expiresAt = now + 7 d`, random 16 B `postID`), refuse to send if our own verify fails, store it, broadcast the `0x23` packet.
3. Send the same text as a normal public mesh message (`MESSAGE`, broadcast).
4. The local list shows one item (dedup above).


Nothing is posted to Nostr by the engine.

## Receiving

- `0x23` from the mesh: decode, verify, ingest, relay only if valid and not deleted (accepted or duplicate), as upstream. Anything else is dropped and not relayed.
- Public `MESSAGE` broadcast: if it is a nearby public message from another peer (not our own, not a private/addressed message), ingest as `PUBLIC_MESH`.
- Non-empty-geohash posts: verified and relayed like others, but not stored or shown (the board here is mesh-local).

## Fail closed

Dropped, never half-used: payload that does not decode (missing postID, key or signature; wrong TLV lengths; invalid UTF-8; empty content; oversize; bad geohash chars; `expiresAt <= createdAt` or lifetime over 7 d); bad signature; wrong key length; expired; created in the future beyond skew; tombstoned `postID`; duplicate. A bad packet never reaches the store, the sync set or the relay. A store error drops the item and is logged without content.

## Read API

`Flow<List<BoardItem>>`, newest first. `BoardItem`: `id`, `source`, `senderPeer?`, `accountKey?` (when the sender's key is bound to an account), `nickname`, `text`, `timeMs`, `isOwn`.

## Test vectors

Golden vectors live in the unit tests: a fixed key, `postID`, text and timestamps give fixed payload bytes and a fixed signature; the same bytes must decode and verify. A tombstone vector and a vector with an unknown TLV (skipped) are included. Existing packet bytes (announce, message, `REQUEST_SYNC` without `0x04`) are asserted unchanged.
