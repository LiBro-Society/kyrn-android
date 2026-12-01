<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/images/kyrn-lockup-dark.svg">
    <img src="docs/images/kyrn-lockup-light.svg" alt="Kyrn" width="420">
  </picture>
</p>

<p align="center">
  Offline social, private messaging, and Kaspa payments for Android.
</p>

<p align="center">
  <a href="https://github.com/LiBro-Society/kyrn-android/releases">Download</a> ·
  <a href="docs/reproducible-builds.md">Reproducible builds</a> ·
  <a href="SECURITY.md">Security</a> ·
  <a href="PRIVACY_POLICY.md">Privacy policy</a> ·
  <a href="LICENSE.md">GPL-3.0</a>
</p>

Kyrn works offline over a local mesh and online over Nostr and the Kaspa network. There is no account sign-up, no central server holding your messages or funds, and no tracking or ads.

## Download and verify

Download the latest APK from [GitHub Releases](https://github.com/LiBro-Society/kyrn-android/releases):

- [`kyrn-android-arm64.apk`](https://github.com/LiBro-Society/kyrn-android/releases/latest/download/kyrn-android-arm64.apk) for most modern Android phones (smaller download).
- [`kyrn-android-universal.apk`](https://github.com/LiBro-Society/kyrn-android/releases/latest/download/kyrn-android-universal.apk) if you are unsure which architecture your phone uses.

Release APKs are built twice from scratch in CI, checked for byte-for-byte reproducibility, attested by GitHub, and signed offline by the maintainer. The published release signing certificate SHA-256 fingerprint is:

```text
6d62416f33ec24d48ab56e61b2d3a45030c83c52c359a1819972cd8dff5a6f6b
```

To verify the published checksums and GitHub attestations for a release:

```bash
tools/reproducible-builds/verify-github-release.sh v1.0.0 --no-rebuild
```

See [docs/reproducible-builds.md](docs/reproducible-builds.md) for full verification steps and local container rebuilds.

## Features

### Messaging and local mesh
- Connect offline over Bluetooth LE and local Wi-Fi or LAN, including a phone's own hotspot. Messages can hop across up to 7 nearby devices.
- End-to-end encrypted 1-to-1 private chats over the local mesh (Noise protocol) and over the internet (Nostr NIP-17).
- Send photos 1-to-1 offline over the mesh, automatically downscaled with EXIF metadata removed, or online via open Blossom media servers.
- Nearby phones with internet access can help pass along sealed messages, signed Nostr posts, and already-signed Kaspa payments for nearby offline users. A relaying phone cannot read sealed messages, alter a signed payment, or touch your funds.

### Social
- Home feed, profiles, follows, replies, quotes, and deletion for your own posts over Nostr.
- Circles for private encrypted groups.
- A 7-day local board and a nearby feed shared directly over the mesh.

### Kaspa wallet and payments
- Self-custody Kaspa wallet backed up by a 24-word BIP-39 recovery phrase (derivation path `m/44'/111111'/0'/0/0`). Your keys stay on your phone.
- Send, receive, pay inside chat, tip posts, and scan QR codes to pay.
- Offline payments travel over the mesh to a nearby online Kyrn phone, which broadcasts the already-signed transaction to the Kaspa network (`api.kaspa.org`). While offline, chat and activity cards may show `Verified on Kaspa via relay`. Your spendable balance updates once your own phone reconnects and checks the payment directly on Kaspa.
- Password-protected backup file for your Nostr account key and wallet seed (encrypted with Argon2id and ChaCha20-Poly1305).

### Privacy and safety
- Built-in Tor client (Arti), off by default. Turn it on in Settings to route Nostr relays, Kaspa witness receipt requests, media downloads and Blossom uploads, and `api.kaspa.org` through Tor. Local mesh traffic stays local.
- Triple-tap the Kyrn mark at the top of the Nearby screen to quickly clear all local app data on your phone.
- No analytics, crash reporting, ads, or custodial backend.

## Good to know

- Direct messages currently work between Kyrn users.
- Offline payments are only final once confirmed on Kaspa, so treat them like pocket cash and keep offline amounts small.
- Kyrn runs on its own mesh network (separate from bitchat), so both phones need Kyrn installed to see each other offline. Both apps can stay installed side by side on the same phone.
- Requires Android 8.0 (API 26) or newer. The interface is in English only.

## Permissions

| Permission | Why Kyrn asks for it |
| --- | --- |
| Nearby devices / Bluetooth | Mesh discovery and offline messaging. |
| Location (Android 11 and older only) | Required by older Android versions for Bluetooth scanning. Kyrn never reads or sends your location. |
| Camera | Scanning QR codes. |
| Photos | Attaching pictures through the Android system photo picker. |
| Battery usage (optional) | Keeps the local mesh connected in the background. |
| Notifications | Message and payment alerts. |

Kyrn never asks for microphone access and does not record audio. See [PRIVACY_POLICY.md](PRIVACY_POLICY.md) and [SECURITY.md](SECURITY.md) for details.

## Building from source

Prerequisites:
- JDK 21
- Android SDK (`compileSdk 37`, `targetSdk 37`, `minSdk 26`)

Build the debug APK and run unit tests:

```bash
git clone https://github.com/LiBro-Society/kyrn-android
cd kyrn-android
./gradlew :app:assembleDebug
./gradlew testDebugUnitTest
```

### Rebuilding the Tor native library

The embedded Arti Tor native libraries (`libarti_android.so`) can be rebuilt from source using the scripts in `tools/arti-build`:

```bash
tools/arti-build/rebuild-in-container.sh
tools/arti-build/verify-checksums.sh
```

See [tools/arti-build/README.md](tools/arti-build/README.md) for details.

## License

Kyrn is licensed under the GNU General Public License v3.0 (GPL-3.0). See [LICENSE.md](LICENSE.md) for the full license text and [NOTICE](NOTICE) for copyright information, source code offers, and third-party licenses.

## Built on

- [bitchat-android](https://github.com/permissionlesstech/bitchat-android) by permissionlesstech (GPL-3.0) is the base Android app.
- Some courier, gateway, and Nostr carrier code was ported from bitchat for iOS (Unlicense).
- The Kaspa address, signing, Schnorr, fee, mass, and UTXO code comes from KaPay-Android by KaspaSilver (MIT).
