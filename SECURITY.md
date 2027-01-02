# Security Policy

## Reporting a vulnerability

If you find a security issue in Kyrn, please report it privately so it can be fixed before public disclosure:

- Security advisories: https://github.com/LiBro-Society/kyrn-android/security/advisories
- Nostr: `krypto.anarch@kyrn.app`

Do not open public issues for security vulnerabilities. Include a clear description, reproduction steps, and the affected version. Never share real private keys or recovery phrases.

## Supported versions

Security fixes are released on the latest version only.

## Security architecture

- Self-custody wallet: a single 24-word BIP-39 recovery phrase derives both your Kaspa wallet (`m/44'/111111'/0'/0/0`) and your Base wallet (`m/44'/60'/0'/0/0` for USDC and ETH). Keys remain on-device, encrypted at rest using Android Keystore AES-256-GCM and Tink XChaCha20-Poly1305.
- Offline payment verification: an offline Kaspa payment is final only once confirmed on-chain. While offline, chat and activity cards may show relay-witnessed acceptance (`Verified on Kaspa via relay`), while your spendable balance updates only after your own phone verifies the transaction directly on-chain.
- End-to-end private messaging: direct messages, Circles, payment notices, and DM/Circle game moves between Kyrn users use hybrid post-quantum `pq1:` (`ML-KEM-768` + NIP-44 v2) over NIP-17 with fail-closed key pinning (`pq_pins.db`), preventing silent classical downgrade for pinned contacts. Contacts without a published PQ prekey (for example, other Nostr clients) receive standard NIP-17/NIP-44 v2.
- Offline Bluetooth LE transport: nearby devices connect over BLE L2CAP CoC using rotating anonymous beacons, an ephemeral hybrid `X25519 + ML-KEM-768` handshake (keys zeroed on disconnect), and a transcript-bound BIP-340 signed `HELLO` inside the tunnel to resist harvest-now-decrypt-later capture and peer impersonation. Same-room Nearby Bluetooth game rooms use bounded in-memory ephemeral frames (no re-gossip, short TTL) over the same encrypted tunnel and never publish to public feeds.
- Relay isolation: phones carrying sealed envelopes for nearby offline peers cannot decrypt sealed messages and cannot modify already-signed Kaspa transactions.
- Encrypted backups: exported `.kyrnbackup` files holding your Nostr account key and wallet seed are encrypted with Argon2id and ChaCha20-Poly1305.
- Optional fail-closed Tor mode: built-in Arti Tor is off by default. When enabled in Settings, all online traffic (Nostr relays, media downloads and Blossom uploads, Base and Kaspa endpoints, witness receipts, price lookups, and funding swap requests) routes over Tor with zero clearnet fallback. Local Bluetooth sync stays local.
- Quick local data clear: triple-tapping the Kyrn mark at the top of the Nearby screen triggers a confirmed wipe of all local keys, wallet state, messages, game sessions and stats, caches, and feed signals.

## Reproducible releases

Release APKs and AABs are built twice from scratch in CI, verified byte-for-byte reproducible, and attested by GitHub alongside `KYRN_BUILDINFO.json`, `KYRN_SBOM.cdx.json`, and `KYRN_SHA256SUMS.unsigned`. Release APKs are signed offline with the maintainer's release key; the Google Play upload AAB is signed with a separate upload key.
