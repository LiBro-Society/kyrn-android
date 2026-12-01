# Kyrn Privacy Policy

## Summary

Kyrn does not collect, sell, or share your data. There is no account registration, no analytics, no crash reporting, no ads, and no custodial backend. Your keys, wallet seed, messages, and settings stay on your device unless you send them over the local mesh or online networks.

## What is stored on your device

- Nostr account key, profile, follow list, Circles, feeds, 7-day local board posts, and messages.
- Non-custodial Kaspa wallet: 24-word BIP-39 seed (path `m/44'/111111'/0'/0/0`), Kaspa addresses, balances, UTXOs, and payment history. Your keys and seed stay on the phone.
- Sent or received photos, your own queued offline Kaspa transactions, and queued courier or gateway items (sealed messages for other users and signed Nostr events; forwarded Kaspa transactions for others are held in memory only).
- Optional backup file, if you export one, holding your Nostr account key and wallet seed encrypted with Argon2id and ChaCha20-Poly1305.

## Who your phone talks to

Depending on what you use, your phone talks directly to these networks and services:

### Local mesh (Bluetooth LE, local Wi-Fi or LAN)
- Nearby phones running Kyrn can see your mesh identity, display name, public mesh posts (such as the nearby feed and 7-day local board), and signal strength.
- 1-to-1 private messages over the mesh are encrypted with the Noise protocol (XX, X25519, ChaCha20-Poly1305). Offline 1-to-1 photos are downscaled and have EXIF metadata removed before sending.
- If your phone acts as a courier or gateway, or uses another phone as one, carrying phones cannot read sealed messages and cannot change an already-signed Kaspa transaction.

### Nostr relays
- Default relays: `kyrn-relay-756959197711.us-east1.run.app` (operated by Kyrn for regional starter packs and bridged public feeds), `relay.primal.net`, `nos.lol`, `relay.snort.social`, `relay.nostr.net`, `nostr.mom`, and `purplepag.es` (used for profile lookups). The app also connects to relays listed in your own and followed accounts' Nostr relay lists (NIP-65).
- Relays can see your IP address (unless Tor is on), your public posts, your profile and follows, and your encrypted NIP-17 gift-wrapped DMs (they cannot see DM content).

### Media servers
- Uploads use your Nostr Blossom server list (kind 10063) if set, otherwise `blossom.nostr.build` and `24242.io`.
- When loading post, profile, or chat media (on by default in Settings), your phone fetches HTTPS images and videos directly from the servers hosting them. Those servers see your IP address (unless Tor is on) and the requested URL.

### Kaspa network
- The wallet connects to `api.kaspa.org` for balances, UTXOs, confirmations, and transaction broadcast. It sees your Kaspa addresses, broadcast transactions, and your IP address (unless Tor is on).
- To help offline peers confirm incoming or handed-off payments immediately, an online sender or nearby gateway may request a signed witness receipt from `kyrn-relay-756959197711.us-east1.run.app` for the accepted transaction ID and recipient address. It sees that query and your IP address (unless Tor is on), and never receives your private keys or seed.
- Links to `explorer.kaspa.org` open in your browser only when you tap them.

## Tor (Arti)

Kyrn includes Arti, a built-in Tor client. Tor is off by default. You can switch it on in Settings. When Tor is on, it routes Nostr relays, Kaspa witness receipt requests, media downloads and Blossom uploads, and `api.kaspa.org` traffic over Tor. Mesh traffic never goes over Tor.

## Permissions

- Nearby devices / Bluetooth: used for mesh discovery and messaging.
- Location: requested only on Android 11 and older, because Android requires it for Bluetooth scanning there. The app never reads or sends your location.
- Camera: used for scanning QR codes.
- Photos: used for attaching pictures (via the system photo picker).
- Battery usage (optional): lets the mesh stay connected in the background.
- Notifications: used for message and payment alerts.
- The app does not ask for the microphone and does not record audio.

## Deleting your data

- Direct messages and Circles: you can delete individual messages, whole conversations, Circle posts or replies, or leave and delete a Circle from your phone. Other participants keep their own copies.
- Your own Nostr posts: deleting a post removes it from your phone (including any local board copy) and sends a NIP-09 deletion request (`kind 5`) to Nostr relays.
- Remove account: clears local account, wallet, and message data from your device.
- Emergency wipe: triple tap the app mark at the top of the Nearby screen to erase local data.
- Uninstall: uninstalling the app removes all local app data from your device.

Relays and other Nostr clients are not required to honor NIP-09 deletion requests, so copies of published Nostr posts may remain on other servers. Kaspa transactions cannot be erased, and photos uploaded to Blossom servers remain on those servers.

## Contact

- Source code: https://github.com/LiBro-Society/kyrn-android
- Issues: https://github.com/LiBro-Society/kyrn-android/issues
- Email: Society@LiBro.gives
