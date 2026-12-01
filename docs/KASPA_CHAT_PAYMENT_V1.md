# Kaspa Payments in NIP-17 Chats (v1)

Payments sent from a private chat use a standard NIP-17 direct message (`kind 14` rumor sealed in `kind 13` and gift-wrapped in `kind 1059`). The `content` field carries a human-readable summary alongside the structured payment tags.

## Rumor (`kind 14`) Format

- `pubkey`: sender's 64-hex Nostr public key (must match the outer `kind 13` seal pubkey)
- `created_at`: Unix timestamp in seconds
- `kind`: `14` (`NostrKind.DIRECT_MESSAGE`)
- `content`: short human-readable summary, e.g. `"Sent 5 $KAS"`
- `tags`:
  - `["p", "<recipient_pubkey_hex>"]`
  - `["kaspa_txid", "<64_char_lowercase_hex_txid>"]`
  - `["amount_sompi", "<positive_integer_sompi>"]`
  - `["address", "<mainnet_kaspa_address>"]`
  - `["kaspa_sig", "<128_char_lowercase_hex_bip340_schnorr_signature>"]`
  - `["kaspa_receipts", "<json_array_of_signed_witness_receipts>"]` (optional; M-of-N relay witness receipts attached after Kaspa acceptance for offline confirmation)
  - `["offline_pending", "1"]` (optional; set on direct BLE/LAN notices sent before Kaspa acceptance)
  - `["kaspa_tip_notice", "1"]` (optional; set on direct BLE/LAN notices for post tips)

### Payer Proof (`kaspa_sig`)

To prevent third-party credit hijacking (a stranger watching the Kaspa ledger and claiming another person's payment as their own), the sender signs a BIP-340 Schnorr proof with the paying Kaspa wallet key over:

```
SHA-256("kaspa-chat-payment-v1" || sender_pubkey_hex_lower || recipient_pubkey_hex_lower || txid_hex_lower)
```

where all strings are UTF-8 encoded and pubkeys/txid are 64-character lowercase hex.

## Sending Rules

1. The payment is signed and submitted by the in-app Kaspa wallet engine without publishing a public `kind 9736` feed tip receipt.
2. The durable relay/gateway outbox NIP-17 payment DM is **only created and sent after the transaction reaches `ACCEPTED` or `CONFIRMED`** in the local payment ledger (matching the tip-receipt acceptance rule), and includes the `kaspa_sig` payer proof. When paying a verified nearby peer while offline, the sender also sends a staggered, bounded-retry direct BLE/LAN-only `offline_pending=1` notice (or `kaspa_tip_notice=1` for tips) without publishing it to public Nostr relays, and re-sends an upgraded BLE-only notice (`offline_pending` cleared, with strictly recipient-only verified witness receipts) once the gateway returns a verified `0xB7` witness receipt.
3. Before direct Kaspa confirmation, the sender sees the live local ledger state (`Signed · sends when you're online`, `Sent offline`, `Sent · waiting for the network`, `Accepted`, `Confirmed`, or `Didn't go through`), and a verified nearby receiver sees `Received offline` (`Final once confirmed on Kaspa.`). Online receivers receiving a BLE-delivered `ACCOUNT_DOWNLINK_DM` payment notice from a known nearby peer immediately trigger direct Kaspa verification (preserving `kaspa_sig`, own-wallet, and request-gating checks).
4. Once accepted, the gift wrap is sent through the normal durable outbox (relays and nearby gateway when offline). Concurrent ledger updates are deduplicated per `txid` so at most one payment DM is sent.

## Receiving & Verification Rules

1. A received NIP-17 rumor is parsed as a chat payment only when `kaspa_txid` is a valid 64-hex ID, `amount_sompi` is a positive integer within the typed Kaspa cap, and `address` is a valid mainnet `kaspa:` address. An absent or malformed `kaspa_sig` is ignored at parse time and treated as unsigned.
2. The receiver displays the payment card immediately with the claimed amount and **no** verification badge.
3. Unaccepted message requests from unknown senders do **not** trigger Kaspa REST requests on arrival; verification only runs for known/accepted conversations or once the user accepts and opens the chat. All REST checks share the global 20-requests/minute verification rate limiter and a 30-second failed-recheck TTL.
4. Incoming claims are keyed per `(owner_pubkey, kaspa_txid, sender_pubkey)` and bounded per peer (20) and globally (200), evicting oldest unverified incoming entries first and never evicting unsent outgoing entries.
5. The receiver verifies the transaction on the Kaspa network **against the receiver's own wallet address** and checks the payer proof:
   - `address` equals the receiver's own mainnet wallet address;
   - `kaspa_sig` is a valid 128-hex BIP-340 Schnorr signature;
   - `GET /transactions/<kaspa_txid>` returns a response whose `transaction_id` matches `kaspa_txid` and `is_accepted == true`;
   - total outputs paying the receiver's own address are at least `amount_sompi`;
   - `kaspa_sig` verifies against the x-only public key of at least one input's P2PK `previous_outpoint_address` over `SHA-256("kaspa-chat-payment-v1" || sender_pubkey || recipient_pubkey || kaspa_txid)`.
6. Only after all checks pass does the card display `"Checked on the Kaspa network"`, superseding and removing any unverified incoming claim for the same `kaspa_txid` from another peer.

## Offline Relay Witness Receipts (`kaspa_receipts`)

To let an offline receiver confirm a payment immediately when the sender (or a nearby gateway downlinking the gift-wrapped DM) is online, the sender fetches signed non-custodial witness receipts from pinned relay witnesses (`GET /receipt?tx=<txid>&addr=<address>`) right after Kaspa acceptance and attaches them in the `kaspa_receipts` tag.

- **Policy:** Structured as an M-of-N pinned witness quorum (starting at 1-of-1 with Kyrn's primary relay witness; expandable to multi-operator 2-of-3 / 3-of-5).
- **Canonical message:** Each witness signs `SHA-256("kyrn-kaspa-receipt|v1|<tx_id>|<address>|<amount_sompi>|<blue_score>|<witness_pubkey>")` with BIP-340 Schnorr.
- **Offline verification:** The receiver verifies locally (zero network calls) that `!offline_pending`, `kaspa_sig` is present and well-formed, `address` matches the receiver's own P2PK mainnet wallet, and at least `M` distinct pinned witnesses signed valid receipts for `(tx_id, own_address)` with `amount_sompi >= claimed_amount_sompi` and `blue_score > 0`.
- **UI and upgrade:** Known-peer cards show `"Confirmed"` and the payment detail sheet shows `"Verified on Kaspa via relay"` (unaccepted message requests remain fail-closed until accepted). Once the device is online, it still verifies directly against Kaspa mainnet and resolved inputs, upgrading the detail sheet to `"Verified on Kaspa"` (or revoking relay confirmation if direct Kaspa checks definitively refute the claim). If no valid witness quorum is attached, offline cards fall back to `"Received offline"`.

### Offline Sender Gateway Handoff (`0xB7` v2 Witness Receipts)

When an offline sender hands a signed transaction (`0xB6`) to a verified nearby online gateway and the gateway broadcast succeeds (or returns an idempotent duplicate acceptance), the gateway fetches signed witness receipt(s) from the pinned witness policy for up to two distinct v0 P2PK mainnet outputs (covering 1-output sweeps and 2-output payment+change transactions) under a bounded timeout and attaches them to the directed `0xB7` v2 `KaspaHandoffPacket.Result` packet (`<= 4096` UTF-8 bytes, backward-compatible with v1 `0xB7` when receipts are omitted or witness lookup times out).

- **Fail-closed offline verification:** The offline sender never trusts `accepted = true` alone. It verifies attached receipts locally via BIP-340 Schnorr against its own `PaymentRecord`'s `(txId, toAddress, amountSompi)` and pinned witness policy.
- **No UTXO forgery:** On valid quorum, the sender persists only a relay-verified provenance timestamp (`relay_verified_at_ms`), leaving `PaymentStatus`, UTXO holds, pending change, and online polling unchanged. The outgoing chat payment card and wallet activity upgrade from `Sent offline` to `Confirmed` (without `"Checked on the Kaspa network"`), and the detail sheet shows `"Verified on Kaspa via relay"` until direct Kaspa REST confirmation upgrades it to `"Verified on Kaspa"`.
- **Direct online refutation:** If direct Kaspa REST later refutes the transaction (failure, expiry, `NOT_CONFIRMED`, or persistent HTTP 404), relay verification is revoked and `relay_refuted` is latched so replayed receipts cannot re-promote the payment.
- **Upgraded nearby BLE notice:** On valid `0xB7` verification, the offline sender filters out any sender change-output receipt and sends an upgraded BLE-only chat notice (`offline_pending` cleared, carrying strictly recipient-only verified witness receipts) to the verified nearby receiver.
