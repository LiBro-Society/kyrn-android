# Kyrn Privacy Policy

## Summary

Kyrn does not collect, sell, or share your personal data. There is no account sign-up, no phone number or email required, no analytics, no crash reporting, no ads, and no custodial backend. Your keys, wallet seed, messages, on-device feed preferences, and settings stay on your phone unless you choose to publish or send them over Bluetooth or online networks.

## What is stored on your device

- Your Nostr account key, profile, follow list, Circles, feeds, 7-day local board posts, and direct messages.
- Local For You ranking signals and topic preferences, which never leave your phone and are erased when you remove your account, switch accounts, or clear app data.
- Local Kyrn Play game sessions and encrypted win/loss stats (`kyrn_play_sessions.db`), scoped to your account and erased when you reset stats, remove your account, switch accounts, or clear app data.
- Self-custody wallet state: a single 24-word BIP-39 recovery phrase deriving your Kaspa wallet (`m/44'/111111'/0'/0/0`) and your Base wallet for USDC and ETH (`m/44'/60'/0'/0/0`), along with addresses, balances, payment history, and encrypted records of any funding swaps you start. Your seed and private keys never leave your device.
- Queued offline Bluetooth envelopes (sealed `kind 1059` messages, signed `kind 30078` post-quantum prekeys, signed `kind 1` nearby posts, and signed Kaspa transactions or witness receipts), plus short-lived in-memory Nearby Bluetooth game room frames that expire within 15 minutes and are never written to disk or public feeds.
- An optional `.kyrnbackup` file, if you choose to export one, storing your Nostr account key and wallet seed encrypted with Argon2id and ChaCha20-Poly1305.

## Networks your phone talks to

Depending on what you use, your phone connects directly to the networks below.

### Offline Bluetooth LE sync

Nearby phones running Kyrn discover each other using rotating anonymous BLE beacons and establish an ephemeral hybrid `X25519 + ML-KEM-768` encrypted L2CAP CoC tunnel before exchanging signed `HELLO` identities or envelope inventories. Direct messages, Circles, and DM/Circle game moves are end-to-end encrypted, using hybrid post-quantum `pq1:` (`ML-KEM-768` + NIP-44 v2) between Kyrn users and standard NIP-44 v2 for other Nostr clients over NIP-17. Same-room Nearby Bluetooth game frames stay in memory only, are never re-gossiped to other peers, and never touch public Nostr feeds. When a nearby phone relays sealed envelopes for an offline user, it cannot read sealed messages and cannot alter an already-signed Kaspa transaction.

### Nostr relays

Default relays include `relay.kyrn.app` (run by Kyrn for starter packs, category packs, and public feeds), `relay.primal.net`, `nos.lol`, `relay.nostr.net`, `nostr.mom`, `relay.snort.social`, and `purplepag.es` (profile lookups). Starter-pack and curated-stream requests to `relay.kyrn.app` include only region labels derived from your device timezone and locale (never sent to third-party relays, and country labels are omitted in Tor mode). The app also connects to relays listed in your own and followed accounts' Nostr relay lists (NIP-65), and fetches `https://<domain>/.well-known/nostr.json` when verifying a profile's NIP-05 identifier. Relays see your IP address (unless Tor mode is on), your public posts, your profile and follow list, and your encrypted NIP-17 gift-wrapped DMs, though relays cannot read DM contents.

### Media servers

Photo and video uploads use your Nostr Blossom server list (`kind 10063`) if set, otherwise `blossom.nostr.build` and `24242.io`. Photo EXIF and video location/camera metadata are stripped before upload, and private DM and Circle uploads are signed with a single-use upload key so the media server cannot link them to your account identity. When loading post, profile, or chat media (on by default in Settings), your phone fetches HTTPS images and videos directly from the hosting servers, which see your IP address (unless Tor mode is on) and the requested URL. In normal internet mode, YouTube video cards load preview thumbnails from `i.ytimg.com` without cookies or WebView; tapping Play opens YouTube's privacy-enhanced embedded player (`youtube-nocookie.com` and YouTube/Google media hosts). Tor mode turns off YouTube thumbnails and in-app playback.

### Base and Kaspa payment networks

For Base (USDC and ETH), the app connects to `mainnet.base.org` (fallback `base-rpc.publicnode.com`) for balances, gas estimates, and transaction broadcast, and `base-history.kyrn.app` for payment history. Links to `basescan.org` open in your browser only when you tap them.

For Kaspa (KAS), the app connects to `api.kaspa.org` (fallback `kaspa-api.kyrn.app`) for balances, UTXOs, confirmations, and transaction broadcast. For offline payments, an online sender or nearby relaying phone may request a signed witness receipt from Kyrn's witness service (`witness.kyrn.app`) for the transaction ID and recipient address (never private keys or seed). Links to `explorer.kaspa.org` open in your browser only when you tap them.

To display USD values, the app fetches public reference prices from `api.coingecko.com`, `api.kaspa.org`, and `api.coinbase.com`. Each endpoint sees the relevant query and your IP address (unless Tor mode is on).

If you choose "Fund with another coin" on the Base Receive screen, the app requests deposit-only swap quotes and status updates directly from `1click.chaindefuser.com` (NEAR Intents). Kyrn never signs outgoing swap transactions for this flow; you send funds from an external wallet to the quoted deposit address. Local encrypted swap records are scoped to your account and erased when you remove your account, switch accounts, or wipe app data.

## Optional Tor mode (Arti)

Kyrn includes Arti, a built-in Tor client that is off by default. If you turn Tor mode on in Settings, all online traffic above (Nostr relays, media downloads and uploads, Base and Kaspa endpoints, witness receipts, price lookups, and funding swap requests) routes fail-closed over Tor with zero clearnet fallback. Local Bluetooth sync stays local and never goes over Tor.

## Permissions

- Nearby devices / Bluetooth: offline discovery and direct Bluetooth sync.
- Location (Android 10-11 only): required by Android 10-11 to scan for Bluetooth LE devices. Kyrn never reads or sends your GPS or device location.
- Camera (optional): scanning QR codes.
- Notifications: message, payment, and active nearby sync notifications.

Kyrn uses the Android system photo picker (no storage permission required) and never requests microphone access.

## Deleting your data

You can delete individual direct messages, conversations, Circle posts or replies, or leave a Circle on your phone; other participants keep their own copies. Deleting your own Nostr post removes it from your phone (including any local board copy) and sends a NIP-09 deletion request (`kind 5`) to Nostr relays.

To remove an account from your phone, use Remove account in Settings. To wipe all local accounts, keys, messages, and app data at once, triple-tap the Kyrn mark at the top of the Nearby screen (and confirm) or uninstall the app. Public Nostr relays are not required to honor NIP-09 deletion requests, blockchain transactions on Base and Kaspa are permanent, and photos and videos uploaded to Blossom servers remain on those servers.

## Contact

- Source code: https://github.com/LiBro-Society/kyrn-android
- Issues: https://github.com/LiBro-Society/kyrn-android/issues
- Nostr: `krypto.anarch@kyrn.app`
