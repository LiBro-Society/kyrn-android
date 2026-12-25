# Base Payments Over Nostr (v1)

This specification defines the Nostr wire format and fail-closed verification rules for Base mainnet (`chain_id = 8453`) USDC and ETH payments:

1. Profile payment address publication (`kind 0` `base_address`)
2. Public tip receipts (`kind 9737`, `BASE_TIP_RECEIPT`)
3. Private in-chat payment notices over NIP-17 (`kind 14` rumor)

Kaspa `kind 9736` tip receipts and `kaspa_*` NIP-17 chat payment tags are unchanged and remain separate from this protocol. Base payments are online-only in v1.1.

## Constants (Base Mainnet)

- **Chain ID:** `8453` (`0x2105`)
- **Supported assets (`asset` tag):**
  - `usdc_base` — Base USDC (`6` decimals, contract `0x833589fCD6eDb6E08f4c7C32D4f71b54bdA02913`)
  - `eth_base` — native ETH on Base (`18` decimals, amounts in wei)
- **ERC-20 `Transfer(address,address,uint256)` topic:**
  `0xddf252ad1be2c89b69c2b068fc378daa952ba7f163c4a11628f55a4df523b3ef`

---

## 1. Profile Metadata (`kind 0` `base_address`)

A user's signed Nostr `kind 0` JSON object may include `"base_address"` alongside `"kaspa_address"`:

```json
{
  "name": "example",
  "kaspa_address": "kaspa:...",
  "base_address": "0x1dD9058722aBEE7Eb7c24B7270c5F88D342E2e90"
}
```

### Publishing and Parsing Rules

1. **Single switch:** `"kaspa_address"` and `"base_address"` are controlled together by the single `"Show payment addresses on profile"` switch. Turning the switch on publishes both addresses; turning it off removes both fields while preserving all other `kind 0` fields.
2. **Encoding on publish:** `base_address` is always serialized as a `0x`-prefixed, EIP-55 checksummed 40-hex EVM address derived at `m/44'/60'/0'/0/0` from the account's shared BIP-39 wallet seed.
3. **Strict parsing:** Readers parse `base_address` with EIP-55 validation (accepting all-lowercase, all-uppercase, or a valid EIP-55 mixed-case checksum, and rejecting the zero address, wrong length, missing `0x`, non-hex characters, non-string JSON values, or bad mixed-case checksums). Any invalid value is treated as absent (`null`).

---

## 2. Public Tip Receipts (`kind 9737`)

Public Base tips publish a signed Nostr `kind 9737` (`BASE_TIP_RECEIPT`) event after the on-chain Base transaction is mined.

### Event Format

- `pubkey`: sender's 64-char lowercase hex Nostr public key
- `created_at`: positive Unix timestamp in seconds
- `kind`: `9737`
- `content`: optional tip note (empty string allowed)
- `tags`:
  - `["p", "<recipient_pubkey_64_lower_hex>"]` (required)
  - `["e", "<post_event_id_64_lower_hex>"]` (optional; present for post tips)
  - `["asset", "usdc_base" | "eth_base"]` (required)
  - `["chain_id", "8453"]` (required)
  - `["txid", "0x<64_lower_hex>"]` (required)
  - `["base_addr", "<eip55_recipient_address>"]` (required)
  - `["amount_units", "<positive_base10_integer>"]` (required; 6-decimal USDC base units or wei, in `1..2^256 - 1`, no leading zeros)
  - `["evm_from", "<eip55_sender_address>"]` (required)
  - `["evm_sig", "0x<130_lower_hex>"]` (required)

Duplicate structured tags and any `kaspa_*` tags are rejected.

### Payer Proof (`evm_from` + `evm_sig`)

Both `evm_from` and `evm_sig` are mandatory on `kind 9737` (which is new in v1.1 with no legacy unsigned senders). Requiring the Nostr author to prove control of the paying Base address prevents credit hijacking and griefing: without mandatory payer proof, anyone watching public Base transfers to a recipient's `kind 0` `base_address` could claim unrelated transfers (such as exchange deposits or another user's payment) as their own public tip, or front-run a real tipper with an unsigned receipt (even pointing `e` to another post or claiming `amount_units = "1"`) to lock `txid` in single-credit deduplication and permanently block the real tipper's signed receipt. Signing over `<asset>` and `<amount_units>` also prevents cross-asset unit confusion.

The sender signs an EIP-191 `personal_sign` signature (65 bytes `r || s || v` with low-S and `v` in `{27, 28}`, encoded as lowercase `0x`-prefixed 130-hex) over the exact UTF-8 string:

```text
kyrn-tip-v1:<asset>:<txid>:<senderNostrPubkey>:<recipientPubkey>:<amount_units>
```

where `<asset>` is `usdc_base` or `eth_base`, `<txid>` is lowercase `0x`-prefixed 64-hex, `<senderNostrPubkey>` and `<recipientPubkey>` are lowercase 64-hex, and `<amount_units>` is the canonical decimal integer.

### Verification Rules

A client must never trust an unverified `kind 9737` event. Verification fails closed in order:

1. **Nostr event validity:** `kind == 9737`, `created_at > 0`, valid lowercase 64-hex `pubkey`, valid recomputed NIP-01 `id`, and valid BIP-340 Schnorr signature.
2. **Tag validation:** Exact `chain_id == "8453"`, supported `asset` (`usdc_base` or `eth_base`), strict `txid`, non-zero valid `base_addr`, positive uint256 `amount_units`, mandatory non-zero valid `evm_from`, mandatory 65-byte hex `evm_sig`, no duplicate structured tags, and no `kaspa_*` tags. Receipts missing `evm_from` or `evm_sig`, or carrying malformed values, are rejected immediately with zero RPC calls and no database write.
3. **Local EIP-191 payer proof (mandatory, before any RPC call or database write):** Recover the signer address from `evm_sig` over the canonical `kyrn-tip-v1:...` message (rejecting high-S and `v` outside `{27, 28}`) and verify that the recovered 20 bytes equal `evm_from`. Any failure returns `Rejected` with zero RPC calls and no database write.
4. **Single-credit deduplication:** Each `txid` may be credited at most once across all event IDs. If another `kind 9737` event ID has already been verified for the same `txid`, the receipt is `Rejected`.
5. **Recipient `kind 0` binding (strict):** The recipient's `base_address` must come **only** from a valid, BIP-340-verified `kind 0` event authored by `recipientPubkey`. No other source (such as local wallet state, replies, or unverified strings) is accepted. If the recipient's `kind 0` event is not yet loaded, verification returns `Deferred`. If a valid `kind 0` event has no valid `base_address` or its parsed 20 bytes differ from `base_addr`, verification returns `Rejected`.
6. **Rate limit and cache:** Verification is bounded by a sliding-window rate limit of at most 20 RPC checks per minute (returning `Deferred` when exceeded). Verified and failed decisions are cached in SQLite (`base_wallet.db`), with a 30-second recheck TTL on cached failures and a partial unique index enforcing at most one verified row per `tx_id`.
7. **On-chain Base RPC verification:**
   - Fetch `eth_getTransactionReceipt(txid)` via Base JSON-RPC (verified `eth_chainId == 0x2105`). RPC errors or missing receipts return `Deferred`.
   - Require a mined receipt (valid `blockNumber` and `blockHash`), matching `transactionHash`, and `status == 0x1` (`status == 0x0` is `Rejected`).
   - **USDC (`usdc_base`):** Require at least one non-removed log in `receipt.logs` with `address == 0x833589fCD6eDb6E08f4c7C32D4f71b54bdA02913`, exactly 3 topics, `topics[0] == Transfer`, `topics[1]` (`Transfer.from`, strict 32-byte zero-padded address) equal to `evm_from`, `topics[2]` (`Transfer.to`, strict 32-byte zero-padded address) equal to the recipient's `kind 0` `base_address`, and 32-byte ABI `uint256` `data >= amount_units`.
   - **ETH (`eth_base`):** Fetch `eth_getTransactionByHash(txid)` and require matching `hash`, mined block metadata matching the receipt, `chainId == 8453` (if present), `from == receipt.from` and `from == evm_from`, direct top-level `to == recipient` (contract creation and ETH moved inside a contract call are rejected), and `value >= amount_units`.

Verification returns `Verified(asset, amountUnits, ...)` (always with `evmFrom` set and `senderVerified == true`), `Rejected(reason)`, or `Deferred(reason)`.

---

## 3. Private Chat Payments (NIP-17 `kind 14` Rumor)

In-chat Base payments use a standard NIP-17 direct message (`kind 14` rumor sealed in `kind 13` and gift-wrapped in `kind 1059`). Payment-request messages (asking to be paid) are unchanged and do not carry these tags.

### Rumor (`kind 14`) Format

- `pubkey`: sender's 64-char lowercase hex Nostr public key (must match the outer `kind 13` seal pubkey)
- `created_at`: Unix timestamp in seconds
- `kind`: `14`
- `content`: plain human-readable fallback text using exact decimal amounts with no rounding up and no scientific notation, e.g.:
  - `"Sent 1.50 USDC"` (`usdc_base`, minimum 2 fraction digits, exact up to 6)
  - `"Sent 0.00033 ETH"` (`eth_base`, exact up to 18 fraction digits)
- `tags`:
  - `["p", "<recipient_pubkey_64_lower_hex>"]` (required)
  - `["base_txid", "0x<64_lower_hex>"]` (required)
  - `["asset", "usdc_base" | "eth_base"]` (required)
  - `["amount_units", "<positive_base10_integer>"]` (required)
  - `["base_addr", "<eip55_recipient_address>"]` (required)
  - `["chain_id", "8453"]` (required)
  - `["evm_from", "<eip55_sender_address>"]` (required)
  - `["evm_sig", "0x<130_lower_hex>"]` (required)
  - `["base_tip_notice", "1"]` (optional)

### Payer Proof (`evm_from` + `evm_sig`)

To prove the DM sender controls the paying Base address and to prevent third-party credit hijacking or cross-protocol replay from public `kind 9737` tip receipts, the sender signs an EIP-191 `personal_sign` signature (65 bytes `r || s || v` with low-S and `v` in `{27, 28}`, encoded as lowercase `0x`-prefixed 130-hex) over the exact UTF-8 string:

```text
kyrn-chat-pay-v1:<asset>:<txid>:<senderNostrPubkey>:<recipientPubkey>:<amount_units>
```

where `<asset>` is `usdc_base` or `eth_base`, `<txid>` is lowercase `0x`-prefixed 64-hex, `<senderNostrPubkey>` and `<recipientPubkey>` are lowercase 64-hex, and `<amount_units>` is the canonical decimal integer.

### Tag Separation

Base chat payment rumors **must never** emit any `kaspa_*` tag name (`kaspa_txid`, `kaspa_sig`, `kaspa_tip_notice`, `kaspa_receipts`). Clients that do not recognize Base payment tags ignore them and render the plain-text `content` summary cleanly.

### Receiving and Verification Rules

1. **Eligibility:** Only account-scope `kind 14` rumors (`geohash == ""`) addressed to the active account with a matching `p` tag are eligible.
2. **Strict parsing:** Require exact `chain_id == "8453"`, valid `base_txid`, `asset` in `{usdc_base, eth_base}`, positive uint256 `amount_units`, non-zero valid `base_addr`, mandatory non-zero valid `evm_from`, mandatory 65-byte hex `evm_sig`, no duplicate structured tags, no `kaspa_*` tags, and optional `base_tip_notice` strictly `"1"` if present. Payment messages missing `evm_from` or `evm_sig`, or carrying malformed values, are rejected at parse time.
3. **Local EIP-191 payer proof (before any RPC call):** Recover the signer address from `evm_sig` over the canonical `kyrn-chat-pay-v1:...` text built from the DM's authenticated sender pubkey (`rumor.pubkey`) and the receiver's own pubkey (rejecting high-S and `v` outside `{27, 28}`), and require that the recovered 20 bytes equal `evm_from`. Any failure returns `Refuted` with zero network calls.
4. **Own-address binding:** Compare `base_addr` against the receiver's own Base address (20-byte compare) locally before issuing any RPC call. A mismatch returns `Refuted` with zero network calls; an unavailable own address returns `Unresolved`.
5. **Single-credit deduplication:** Each `txid` may be credited at most once across chat payment messages, enforced atomically by the `verified_base_chat_payments` table in `base_wallet.db` (unique on `tx_id`, storing `asset`, `amount_units`, `sender_pubkey`, `message_id`, and `checked_at_ms`, and wiped with the database). `Verified` is returned only when this message wins the atomic claim or the same `message_id` (with matching sender, asset, and amount) already holds it. Any different message citing an already-claimed `txid` returns `Refuted("Transaction already credited")`.
6. **On-chain verification:** Verify `base_txid` via Base JSON-RPC using the same USDC `Transfer`-log and direct ETH `to`/`value` rules as `kind 9737`, with `recipient = own Base address` and `expectedEvmFrom = evm_from` (requiring `topics[1] == evm_from` for USDC and `tx.from == receipt.from == evm_from` for ETH). Only after on-chain verification succeeds and the atomic `tx_id` claim succeeds does verification return `Verified`:
   - `Verified(asset, verifiedAmountUnits)` — receipt `status == 0x1`, on-chain transfer matches `evm_from` and own Base address and covers `amount_units`, and the `tx_id` claim is held by this message.
   - `Refuted(reason)` — missing/invalid payer proof (`evm_from`/`evm_sig`), `tx_id` already credited by another message (`"Transaction already credited"`), reverted (`status == 0x0`), on-chain transfer from a different sender, wrong recipient/contract, short amount, contract-internal ETH, or mismatched `base_addr`.
   - `NotFound` — neither `eth_getTransactionReceipt` nor `eth_getTransactionByHash` knows the transaction.
   - `Unresolved(reason)` — transaction pending (known by hash but no receipt yet), RPC unreachable/error, rate-limited, or own Base address unavailable.

A Base chat payment counts as confirmed only after receiver-side verification returns `Verified`.
