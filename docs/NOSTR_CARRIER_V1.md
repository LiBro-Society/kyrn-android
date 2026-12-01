# Nostr Carrier Packet (`0x28`)

Wire specification for `MessageType.NOSTR_CARRIER` (`0x28`), capped at 64 KiB in
`PacketPayloadLimits`.

Implementation: `app/src/main/java/com/bitchat/android/protocol/NostrCarrierPacket.kt`

## Wire Framing

Payload is a sequence of TLVs with a 1-byte type tag and a 2-byte big-endian unsigned length:

`[type: 1 byte][length: 2 bytes big-endian][value: length bytes]`

Unknown TLV types are skipped by the decoder. Any truncated header, length overrun, malformed
UTF-8, trailing byte remainder, unknown `direction`, or payload violation fails closed (`null`).

## TLV Tags

| Tag | Field | Value Format | Limits |
|---|---|---|---|
| `0x01` | `direction` | 1 byte | Required |
| `0x02` | `geohash` | UTF-8 string | `1..12` bytes (required for `0x01`–`0x04`, forbidden/optional below) |
| `0x03` | `event_json` | UTF-8 JSON bytes | `1..16384` bytes (`16 KiB` cap) |
| `0x04` | `ack_event_id` | Raw 32-byte event ID | Fixed `32` bytes (formatted as 64-hex lowercase) |
| `0x05` | `ack_accepted` | 1 byte boolean (`0x00` / `0x01`) | `1` byte |
| `0x06` | `ack_detail` | Short UTF-8 status/reason | `<= 256` bytes |
| `0x07` | `feed_request` | `[since: uint64 BE (8B)][limit: 1B][count: 1B][pubkeys: count * 32B]` | `limit in 1..50`, `count in 1..50` unique 32-byte pubkeys |

## Direction Values

### Bitchat Compatibility (`0x01`–`0x04`)

Byte-for-byte compatible with upstream bitchat `NostrCarrierPacket` (`0x01`, `0x02`, `0x03` TLVs
only, both `geohash` and `event_json` required):

- `0x01`: `TO_GATEWAY` — directed geohash uplink
- `0x02`: `FROM_GATEWAY` — broadcast geohash downlink
- `0x03`: `TO_BRIDGE` — directed bridge rendezvous uplink
- `0x04`: `FROM_BRIDGE` — broadcast bridge rendezvous downlink

### Account Gateway Extensions (`>= 0x10`)

Values `>= 0x10` cause older/iOS bitchat `Direction(rawValue:)` decoders to return `nil` and drop
these frames quietly without misinterpreting them:

- `0x10`: `ACCOUNT_UPLINK` — directed upload of a signed Nostr event (`event_json` required)
- `0x11`: `ACCOUNT_UPLINK_ACK` — directed gateway acknowledgement (`ack_event_id`, `ack_accepted`, optional `ack_detail`)
- `0x12`: `ACCOUNT_DOWNLINK_DM` — directed delivery of a kind-`1059` gift-wrap DM (`event_json` required)
- `0x13`: `FEED_PULL_REQUEST` — directed feed refresh request (`feed_request` required)
- `0x14`: `FEED_PULL_RESPONSE` — directed feed refresh response event (`event_json` required)
- `0x15`: `DM_DOWNLINK_REQUEST` — directed heartbeat from an offline peer requesting kind-`1059` DM forwarding (direction TLV only, protected by outer packet signature)

## Announce Capability Bit (`TLV 0x05`)

- Bit `32` (`1L shl 32`, `ACCOUNT_GATEWAY`): advertised in `IdentityAnnouncement` TLV `0x05` (and authenticated Noise `0x21` peer state) when account-gateway relay is enabled.
- Bit `2` (`1L shl 2`, main bitchat `GATEWAY`) is kept decodable for interoperability but is **not** advertised by this build and never selects an account gateway, so iOS/stock bitchat geohash gateways and this app's account gateways never misroute each other's traffic.
- Gateway selection additionally requires the peer to be verified nearby and have a verified `0xE2` bound Nostr account key in its announce.
