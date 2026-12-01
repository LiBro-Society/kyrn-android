# Signed Kaspa Payment Handoff (v1)

Single-hop directed handoff letting an offline wallet phone pass an already-signed Kaspa transaction to a verified nearby gateway phone for submission to the Kaspa REST API, without ever moving private keys off the payer's phone or storing third-party transactions on the gateway.

## Packet Types & Payload Limits

Both payloads use inner `NoisePayloadType` codes in the reserved `0xB0`–`0xBF` extension range and are carried encrypted inside `MessageType.NOISE_ENCRYPTED` (`0x11`) with single-hop directed delivery (`ttl = 0`, addressed `recipientID`, Ed25519 packet signature) over the established peer Noise session:

| Type | Name | Direction | Max Payload | Routing / Custody |
|------|------|-----------|-------------|-------------------|
| `0xB6` | `KASPA_PAYMENT_HANDOFF` | Offline payer -> Verified nearby gateway | 64 KiB (`32 KiB` JSON body cap) | Direct Noise-encrypted only (`ttl = 0`); never relayed or persisted to relay custody |
| `0xB7` | `KASPA_PAYMENT_RESULT` | Gateway -> Depositor | 8 KiB (`256 B` UTF-8 detail cap) | Direct Noise-encrypted only (`ttl = 0`); never relayed or persisted to relay custody |

Plaintext `0xB6`/`0xB7` packets, broadcast packets, unaddressed packets, or packets without an established verified nearby Noise session are dropped fail-closed.

## Wire Formats

Multi-byte integers are big-endian unsigned. Any trailing bytes, unknown version, out-of-range length, invalid boolean byte, or malformed UTF-8 causes `decode` to return `null` (fail closed).

### `0xB6` — `KASPA_PAYMENT_HANDOFF`

```
+---------------+----------------------+---------------------------+---------------------------+
| version (1 B) | txId (32 B raw hex)  | jsonLen (2 B uint16 BE)   | rawTxJson (jsonLen B)     |
+---------------+----------------------+---------------------------+---------------------------+
```

- `version`: `0x01`
- `txId`: `32`-byte raw transaction ID (`64` lowercase hex chars)
- `jsonLen`: `1 .. 32768` bytes (`MAX_RAW_TX_BYTES = 32 KiB`)
- `rawTxJson`: strict UTF-8 encoded Kaspa REST `RawTransaction` JSON matching `KaspaTransactionId.compute(tx) == txId`

### `0xB7` — `KASPA_PAYMENT_RESULT`

v1 (`version = 0x01`, backward-compatible):

```
+---------------+----------------------+----------------+---------------------------+-------------------------+
| version (1 B) | txId (32 B raw hex)  | accepted (1 B) | detailLen (2 B uint16 BE) | detail (detailLen B)    |
+---------------+----------------------+----------------+---------------------------+-------------------------+
```

v2 (`version = 0x02`, optional witness receipts appended):

```
+---------------+----------------------+----------------+---------------------------+----------------------+-----------------------------+-------------------------------+
| version (1 B) | txId (32 B raw hex)  | accepted (1 B) | detailLen (2 B uint16 BE) | detail (detailLen B) | receiptsLen (2 B uint16 BE) | receiptsJson (receiptsLen B)  |
+---------------+----------------------+----------------+---------------------------+----------------------+-----------------------------+-------------------------------+
```

- `version`: `0x01` or `0x02`
- `txId`: `32`-byte raw transaction ID
- `accepted`: `0x01` (accepted by REST node or already accepted / already in mempool) or `0x00` (rejected / unreachable)
- `detailLen`: `0 .. 256` bytes (`MAX_DETAIL_BYTES = 256`)
- `detail`: optional strict UTF-8 status note (empty omitted / decoded as `null`)
- `receiptsLen` (v2 only): `0 .. 4096` bytes (`MAX_WITNESS_RECEIPTS_BYTES = 4096`); omitted in v1
- `receiptsJson` (v2 only): optional strict UTF-8 JSON array of signed `KaspaWitnessReceipt` objects for up to 2 distinct v0 P2PK mainnet outputs (empty decoded as `null`; gateway falls back cleanly to v1 when witness lookup is unavailable or times out)

## Golden Test Vectors

With `txId = 00112233445566778899aabbccddeeff00112233445566778899aabbccddeeff`:

1. `Handoff(txId, "{\"version\":0}")` (`48` bytes):
   `0100112233445566778899aabbccddeeff00112233445566778899aabbccddeeff000d7b2276657273696f6e223a307d`
2. `Result(txId, accepted = true, detail = "ok")` (`38` bytes):
   `0100112233445566778899aabbccddeeff00112233445566778899aabbccddeeff0100026f6b`
3. `Result(txId, accepted = false, detail = null)` (`36` bytes):
   `0100112233445566778899aabbccddeeff00112233445566778899aabbccddeeff000000`

## Gateway & Ledger Semantics

1. Payers call `KaspaPaymentLedger.markHandedOff(txId)` **before** transmitting `0xB6` to a verified nearby gateway advertising `PeerCapabilities.ACCOUNT_GATEWAY`. `handedOffAtMs` is never cleared; "Make a new payment" stays disabled unless chain polling proves `SPENT_ELSEWHERE`.
2. While `SIGNED_OFFLINE` with `handedOffAtMs != null`, the payment card displays `"Sent offline"`, retains `rawTxJson`, and the payer still submits the identical signed transaction when internet returns (node `"already accepted"` / `"already in the mempool"` rejections are recovered as success).
3. Receiving `0xB7` (`KASPA_PAYMENT_RESULT`) never alters `PaymentStatus`, UTXO holds, or pending change directly. When v2 `receiptsJson` is attached, the offline payer verifies the witness quorum locally via BIP-340 Schnorr against `(txId, toAddress, amountSompi)` and records `relayVerifiedAtMs` so the UI shows `"Confirmed"` / `"Verified on Kaspa via relay"` (and sends an upgraded recipient-only BLE chat notice) until direct Kaspa REST polling when online upgrades to `"Verified on Kaspa"` or refutes the claim.
4. Gateways enforce per-depositor rate limiting (`10/min`), verified-nearby peer authorization, strict `KaspaTransactionId` binding, non-empty inputs (`<= 80`) and outputs with signed inputs, Tor-routed OkHttp submission (`OkHttpKaspaApiClient`), zero persistent storage of third-party transactions, and no raw transaction logging.
