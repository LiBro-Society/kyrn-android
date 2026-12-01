<p align="center">
  <picture>
    <source media="(prefers-color-scheme: dark)" srcset="docs/images/kyrn-lockup-dark.svg">
    <img src="docs/images/kyrn-lockup-light.svg" alt="Kyrn" width="420">
  </picture>
</p>

# Kyrn

Kyrn is an Android messaging, social, and Kaspa wallet app built on bitchat-android. It works offline over a local mesh and online over Nostr and the Kaspa network, with no custodial backend, no accounts to register, and no analytics.

Repository: https://github.com/LiBro-Society/kyrn-android
Releases: https://github.com/LiBro-Society/kyrn-android/releases
Licence: GNU General Public License v3.0 (GPL-3.0)

## Features

### Mesh and private messages
- Offline mesh over Bluetooth LE and local Wi-Fi or LAN, including over a phone's own hotspot. Messages relay up to 7 hops.
- 1-to-1 private messages over the mesh, encrypted with the Noise protocol (XX, X25519, ChaCha20-Poly1305).
- 1-to-1 private messages online over Nostr using NIP-17 gift-wrapped DMs.
- Offline 1-to-1 photos over the mesh, downscaled with EXIF metadata removed.
- Online photos using Blossom media servers (blossom.nostr.build and 24242.io).
- Courier and gateway: a phone may carry sealed messages for others and forward other people's signed Nostr events or already-signed Kaspa transactions when online. It cannot read sealed messages and cannot change a signed transaction.

### Nostr social
- Home feed, profiles, follows, replies, quotes, and NIP-09 deletion for your own posts.
- Circles for private encrypted groups.
- A 7-day local board shared over the mesh.
- A nearby feed shared over the mesh.

### Kaspa wallet and payments
- Non-custodial Kaspa wallet using a 24-word BIP-39 seed at path `m/44'/111111'/0'/0/0`. Keys stay on your phone.
- Send, receive, pay in chat, tip posts, and scan a QR code to pay.
- Offline payments: a payment signed offline can travel over the mesh to a nearby online phone running this app, which sends it to the Kaspa network (`api.kaspa.org`). While offline, chat and activity cards may show relay-witnessed acceptance (`Verified on Kaspa via relay`); the receiver's spendable balance updates only after the receiver's own phone checks the payment directly on Kaspa.
- Encrypted backup file holding your Nostr account key and wallet seed, encrypted with Argon2id and ChaCha20-Poly1305.

### Privacy and safety
- Built-in Tor client (Arti), off by default. Turn it on in Settings to route Nostr relays, Kaspa witness receipt requests, media downloads and Blossom uploads, and `api.kaspa.org` over Tor. Mesh traffic never goes over Tor.
- Emergency wipe: triple tap the app mark at the top of the Nearby screen.
- No analytics, crash reporting, ads, or custodial backend.

## Before you use it

- Direct messages work between users of Kyrn only for now.
- Offline payments are final only once confirmed on Kaspa. Until then, a payment can still fail. Keep offline amounts small.
- This app is not compatible with the bitchat mesh network. It uses its own Bluetooth service IDs. Both phones must run Kyrn to see each other over the mesh. You can install Kyrn and bitchat side by side on the same phone.
- Requires Android 8.0 (API 26) or newer. The interface is in English only.

## Permissions

- Nearby devices / Bluetooth: used for mesh discovery and messaging.
- Location: requested only on Android 11 and older, because Android requires it for Bluetooth scanning there. The app never reads or sends your location.
- Camera: used for scanning QR codes.
- Photos: used for attaching pictures (via the system photo picker).
- Battery usage (optional): lets the mesh stay connected in the background.
- Notifications: used for message and payment alerts.
- The app does not ask for the microphone and does not record audio.

## Building from source

Prerequisites:
- JDK 21
- Android SDK (compileSdk 37, targetSdk 37, minSdk 26)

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

See `tools/arti-build/README.md` for details.

## Licence

Kyrn is licensed under the GNU General Public License v3.0 (GPL-3.0). See `NOTICE` for copyright information, how to obtain the complete corresponding source code, and third-party licences.

## Built on

- [bitchat-android](https://github.com/permissionlesstech/bitchat-android) by permissionlesstech (GPL-3.0) is the base Android app.
- Some courier, gateway and Nostr carrier code was ported from bitchat for iOS (Unlicense).
- The Kaspa address, signing, Schnorr, fee, mass and UTXO code comes from KaPay-Android by KaspaSilver (MIT; the original repository is no longer online).
