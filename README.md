<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/images/kyrn-lockup-dark.svg">
    <img src="docs/images/kyrn-lockup-light.svg" alt="Kyrn" width="404">
  </picture>
</p>

<p align="center">
  Zero ads, no sign-up, no phone or email, no shadowbans
</p>

<p align="center">
  <a href="https://github.com/LiBro-Society/kyrn-android/releases">Download</a> ·
  <a href="docs/reproducible-builds.md">Reproducible builds</a> ·
  <a href="SECURITY.md">Security</a> ·
  <a href="PRIVACY_POLICY.md">Privacy</a> ·
  <a href="LICENSE.md">MPL-2.0</a>
</p>

Kyrn is a free, open-source social app for Android. Open it and start using your feed, private Circles, direct messages, and 1-tap tipping right away. When cell service or Wi-Fi drops, Kyrn keeps working nearby over Bluetooth.

## What you get

### A feed that stays yours
- Browse your Following feed, a For You feed ranked on your phone (your activity never leaves it), and private Circles for close friends.
- Publish posts, replies, quotes, photos, and videos over the open Nostr network. No company controls your followers or can shadowban your account.
- Photos and videos upload to open media servers (Blossom) with location and camera details stripped automatically.

### Works even with no signal
- Stay connected at concerts, on flights, or during outages using direct Bluetooth with nearby Kyrn phones.
- Message friends, share posts on a nearby feed, and use a 7-day local board without cell service or Wi-Fi.
- Nearby phones that have internet can pass encrypted messages, posts, and payments along automatically. A relaying phone cannot read your messages or change a signed payment.

### Built-in offline and Circle games (Kyrn Play)
- Play four ad-free games right inside Kyrn: **Impostor** (4-10 players), **8-Ball** (1v1), **Wild 8s** (2-6 players), and **Ludo** (2-4 players), plus offline **vs. Bot** practice for 8-Ball, Wild 8s, and Ludo.
- Play in the same room over offline Bluetooth with no internet, or across private DMs and Circles.
- Game lobbies, moves, and scores stay inside Play, Nearby Bluetooth, DMs, and private Circles. Nothing is published to public Nostr feeds.

### 1-tap tips and direct payments
- Tip posts or pay friends straight from your phone in USDC or ETH on Base, or KAS on Kaspa. Kyrn takes no cut and no bank sits in between; only the normal network fee applies.
- Fund your Base address (USDC or ETH) from other coins (such as BTC, SOL, USDC on Solana, ETH on Ethereum, ZEC, or DOGE) directly from the Base Receive screen using deposit quotes from NEAR Intents. You send from another wallet, and Kyrn never holds the funds.
- Your keys stay on your device. One 24-word recovery phrase backs up both wallets (not your Nostr account), and you can export a password-encrypted backup file for your account and wallet anytime.
- Offline Kaspa payments travel over Bluetooth to a nearby online Kyrn phone to be sent to the network. Your spendable balance updates once your own phone reconnects and confirms the payment.

### Private by default
- Direct messages and Circles between Kyrn users use end-to-end hybrid post-quantum encryption, and nearby Bluetooth links are protected by a hybrid post-quantum encrypted tunnel. Messages to people on other Nostr clients use standard NIP-17 (NIP-44 v2) encryption. See [SECURITY.md](SECURITY.md) for cryptographic details.
- Optional built-in Tor mode (off by default) is available in Settings if you want all online traffic routed through Tor, without ever falling back to a regular connection. Local Bluetooth sync always stays local.
- Clear all local app data quickly by triple-tapping the Kyrn mark at the top of the Nearby screen (it asks to confirm first), or remove your account anytime in Settings.
- Kyrn includes no analytics, crash reporting, or ads, and no server holds your account or funds.

## Download and verify

Download the latest APK from [GitHub Releases](https://github.com/LiBro-Society/kyrn-android/releases):

- [`kyrn-android-arm64.apk`](https://github.com/LiBro-Society/kyrn-android/releases/latest/download/kyrn-android-arm64.apk) for most modern Android phones (smaller download).
- [`kyrn-android-universal.apk`](https://github.com/LiBro-Society/kyrn-android/releases/latest/download/kyrn-android-universal.apk) if you are unsure which architecture your phone uses.

Release APKs are built twice from scratch in CI, verified byte-for-byte reproducible, attested by GitHub alongside `KYRN_BUILDINFO.json`, `KYRN_SBOM.cdx.json`, and `KYRN_SHA256SUMS.unsigned`, and signed offline by the maintainer. The published release signing certificate SHA-256 fingerprint is:

```text
6d62416f33ec24d48ab56e61b2d3a45030c83c52c359a1819972cd8dff5a6f6b
```

Verify the published checksums and GitHub attestations for a release:

```bash
tools/reproducible-builds/verify-github-release.sh v1.2.2 --no-rebuild
```

See [docs/reproducible-builds.md](docs/reproducible-builds.md) for full verification steps and local container rebuilds.

## Good to know

- Requires Android 10 (API 29) or newer. The interface is in English.
- Offline Kaspa payments are final only once confirmed on-chain, so keep offline amounts small, like pocket cash.

## Permissions

| Permission | Why Kyrn asks for it |
| --- | --- |
| Nearby devices / Bluetooth | Direct offline messaging and nearby feed sync. |
| Location (Android 10-11 only) | Required by Android 10-11 for Bluetooth LE scanning. Kyrn never reads your GPS or device location; regional starter packs use only your timezone and locale settings. |
| Camera (optional) | Scanning QR codes. |
| Notifications | Message, payment, and active nearby sync notifications. |

Kyrn uses the Android system photo picker (no storage permission needed) and never asks for microphone access. See [PRIVACY_POLICY.md](PRIVACY_POLICY.md) and [SECURITY.md](SECURITY.md) for full details.

## Building from source

Prerequisites:
- JDK 21
- Android SDK (`compileSdk 37`, `targetSdk 37`, `minSdk 29`)

Build the debug APK and run unit tests:

```bash
git clone https://github.com/LiBro-Society/kyrn-android
cd kyrn-android
./gradlew :app:assembleDebug
./gradlew testDebugUnitTest
```

### Rebuilding the embedded Tor library

The optional Tor native libraries (`libkyrn_arti.so`) are built from Rust JNI glue in `tools/kyrn-arti` pinning `arti-client 0.49.0` (Arti 2.9.0):

```bash
tools/kyrn-arti/build-kyrn-arti.sh
tools/kyrn-arti/verify-checksums.sh
```

## License

Kyrn is licensed under the Mozilla Public License 2.0 (MPL-2.0). See [LICENSE.md](LICENSE.md) for the full license text and [NOTICE](NOTICE) for copyright information and third-party attributions.
