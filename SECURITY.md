# Security Policy

## Reporting a vulnerability

If you find a security vulnerability in Kyrn, please report it privately so it can be investigated and fixed before public disclosure.

- Email: Society@LiBro.gives
- Security advisories: https://github.com/LiBro-Society/kyrn-android/security/advisories

Do not open public issues for security vulnerabilities. Please include a clear description of the issue, steps to reproduce it, and the affected app version. Do not send real user keys or wallet seeds.

## Supported versions

Security fixes go into the latest release only.

## How the app protects you

- Non-custodial Kaspa wallet: uses a 24-word BIP-39 seed at path `m/44'/111111'/0'/0/0`. Keys stay on the phone.
- Payment verification: an offline payment is final only once it is confirmed on Kaspa. Until then it can still fail. While offline, chat and activity cards may display relay-witnessed acceptance (`Verified on Kaspa via relay`), while a receiver's spendable balance updates only after the receiver's own phone checks the payment directly on `api.kaspa.org`.
- Private messaging: 1-to-1 mesh messages are encrypted with the Noise protocol (XX, X25519, ChaCha20-Poly1305). Online DMs use NIP-17 gift-wrapped DMs over Nostr. Offline 1-to-1 photos are downscaled and have EXIF metadata removed.
- Courier and gateway: phones carrying sealed messages for others cannot read them, and phones forwarding already-signed Kaspa transactions cannot change them.
- Encrypted backups: exported backup files holding the Nostr account key and wallet seed are encrypted with Argon2id and ChaCha20-Poly1305.
- Optional Tor: Arti is built in and off by default. Turning it on in Settings routes Nostr relays, Kaspa witness receipt requests, media downloads and Blossom uploads, and `api.kaspa.org` over Tor. Mesh traffic never goes over Tor.
- Emergency wipe: triple tap the app mark at the top of the Nearby screen to erase local data.

## Code review

Before the first release, the wallet, payment and mesh code went through dozens of rounds of security review. They turned up about 380 issues. Each one was fixed, or written down with the reason it was left as it is.

## Releases

Release APKs are built by CI unsigned and then signed by the maintainer's own key. The APK's SHA-256 checksum is published with each release so you can check the file before installing it.
