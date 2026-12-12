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
  companion in (even with the phone's own `deviceUid` `g62n3dhe0f`) revokes the
  original app's session. The phone app here is therefore **deliberately left signed
  out**: the original app is the one in use. The supported coexistence route — a
  second parent — is a **paid feature**. Do not "test" a login on the live account
  without expecting the original app to be logged out.
- **Do not copy or re-sign the original APK.** It ships Firebase App Check and Play
  Integrity, re-signing breaks them, and it is tampering with someone else's app.
- **Location only what the account owns.** The API is unofficial; keep requests to the
  same endpoints the app itself calls.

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
- OSM tiles need an identifying User-Agent (set in `WearApp`).

## Build / test

```bash
./build.sh    # tests + signed phone and watch releases into dist/
```

Versions are pinned by the root `build.gradle.kts` (Kotlin 1.9.23 / Compose compiler
1.5.11 / BOM 2024.06.00) to match the other watch projects — do not bump alone.
