# Blossom photo upload

Photos in posts, profile pictures and banners are uploaded to a Blossom media server
(NIP-B7 / BUD-02, BUD-11 authorization with a kind 24242 event). The upload happens only
while the phone is online; offline, the post waits whole and shows "Waiting to upload photo".

## Which servers

1. The user's own server list, if their account has one (kind 10063, `server` tags, in order).
2. Otherwise the built-in defaults below, tried in order. A failure on one moves to the next.

For private chat photos, each upload signs its kind 24242 authorization with a fresh throwaway key and appends the built-in defaults after the user's list so it falls back to the defaults if a personal server refuses the throwaway key (such as 401 or 403).

## Built-in defaults

**Order:** `blossom.nostr.build` first. `24242.io` is only a fallback, tried when the first upload fails. The app never uploads to both by default, because `24242.io` deletes files nobody has accessed for 60 days, so a second copy there would just disappear. The user's own kind 10063 list still comes before both.

| Server | Why |
| --- | --- |
| `https://blossom.nostr.build` | Free uploads without an account fee, 20 MiB per file, no file-count limit; the operator states free uploads stay available. Answers `HEAD /upload` with `401` (authorization required), which is the BUD-11 behaviour. |
| `https://24242.io` | Public and free ("for now", no warranty), 100 MiB per file; files with no access for 60 days are removed. Answers `HEAD /upload` with `401`. |

These are public services we do not run. Their terms can change; the user's own server list always wins (except that chat photos use a throwaway key per upload and fall back to the built-in defaults if the user's server refuses it).

## What the app does

- Removes EXIF (all of it, including GPS location) from JPEG pictures before upload. The picture
  is re-encoded from its pixels with the orientation applied; nothing else is kept.
- Sends the SHA-256 of the file, so the server and our check agree on the address.
- Never logs file names, URLs of uploaded pictures, or keys.
- Animated GIFs become still pictures: every upload is re-encoded to JPEG (or PNG) from its pixels, so only the first frame is kept.
- Only https pictures and videos are ever loaded; a plain http link stays an ordinary link in the text.
