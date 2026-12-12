# find-my-kids — working notes for Claude

Watch companion for the owner's own Find My Kids account. Read `notes/API-NOTES.md`
before touching the API client; it records the confirmed protocol and the open
Sound Around questions.

## Hard rules

- **Both APKs share `applicationId com.avilevi.findmykids` and the
  `~/.android-keys/find-my-kids-release.jks` key.** A different appId or key makes the
  Wearable Data Layer drop everything silently. Use `env.sh`; never commit the keystore.
- **Watch installs go through the watch-manager agent** (registry id `findmykids`).
  Never adb-install the watch APK by hand.
- **No gate-defeating code.** Sound Around is paywalled on the server; the client only
  uses what the account holds. `getLiveMinutes` currently answers 400 for this account
  (licence expired 2023) — that is the server's answer, not a client bug to work around.
- **One session per account, account-wide — verified 2026-12-12.** Signing the
  companion in with the *same* account as the original app revokes the original app's
  session. The companion now runs on a **second account instead**:
  `avi.levi99@gmail.com` ("Bella", `Admin` adult in the family circle, added
  2026-12-12) — signing in with it does not touch the original app's account
  (`avil@protonmail.com`). Never "test" the original account in the companion.
- **A second parent has no `getChildren` rows.** Its children are the `Child`
  members of `/v2/user/circles` (the child member's `user_id` is the `childId` the
  geo APIs take; the `users` array names them). `FmkApi.children()` and the Python
  client's `fetch_children` merge both sources — keep it that way.
- **Do not copy or re-sign the original APK.** It ships Firebase App Check and Play
  Integrity, re-signing breaks them, and it is tampering with someone else's app.
- **Location only what the account owns.** The API is unofficial; keep requests to the
  same endpoints the app itself calls.
- **The watch map is Google Static Maps, matching Warden's watch.** There is no Maps
  SDK for Wear OS: `wear/.../MapScreen.kt` fetches a 320×320@2× roadmap image around
  the fix — Warden's Night `style=` rules in dark mode, Google's own light cartography
  otherwise — and overlays the avatar pin; the street label is a Nominatim reverse
  lookup with an identifying User-Agent and ~1 request/s. Zoom is 11–20 (default 16),
  driven by the rotating crown (`onRotaryScrollEvent`, one step per event — the pixel
  magnitude is the axis scaled by a device-specific scroll factor, so only its
  direction is trusted) or the +/− pill at the screen edge; the image fetch is
  debounced 250 ms so a spin lands on one zoom instead of firing every step. The key is `MAPS_API_KEY` in the gitignored root
  `local.properties` (**the same key Warden's watch uses**); a build without it shows
  a message on the map rather than blank tiles. The crown cannot be driven over adb
  (SELinux refuses `sendevent`, no root), so verify it with the user turning it while
  reading `adb logcat -d -s FmkMap` — the map logs `focus=` and `rotary <px> at
  zoom <n>`. The watch reports Night mode `no` today, so the light map is the
  expected default; the Night styles are checked by fetching the same URL off-device.

## Protocol traps

- `getChildren` maps **relation id → child**; the geo endpoints want `childId` from
  inside the DTO, which differs (Gal 140735763 vs 142755137). Passing the relation id
  answers "not registered in any circle".
- The emailed login code is **single-use**; a replay answers "Auth query not found".
- Exchange the legacy token (`/auth/v1/session/exchange-legacy`, JSON
  `{legacy_token, platform, device_id, app_version}`) for the OAuth access token; it is
  used as `u=` exactly like the legacy token and lasts an hour.
- API is GET with `?method=<namespace>.<method>`; responses are the
  `{error, errorText, result, ts}` envelope; `User-Agent: okhttp/4.12.0`.

## Build / test

```bash
./build.sh    # tests + signed phone and watch releases into dist/
```

Versions are pinned by the root `build.gradle.kts` (Kotlin 1.9.23 / Compose compiler
1.5.11 / BOM 2024.06.00) to match the other watch projects — do not bump alone.
