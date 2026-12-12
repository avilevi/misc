# Find My Kids — watch companion

Children's location on the wrist, from the owner's own Find My Kids account
(`org.findmykids.app`, API `api.findmykids.org`).

## What it is

Two APKs that share `applicationId com.avilevi.findmykids` and one signing key — the
Wearable Data Layer routes only between apps that share both, and fails silently
otherwise.

- **Phone** (`app/`): signs in with the account email + emailed code, exchanges the
  legacy token for a 1-hour OAuth token (`/auth/v1/session/exchange-legacy`), pulls
  `user/getChildren` plus the family circle (`/v2/user/circles`) — a second-parent
  account has no `getChildren` rows, its children are circle members — and
  `user/getChildCoordAndWarnings` per child, then publishes one snapshot DataItem
  (`/fmk/snapshot`). Tokens are sealed with an Android Keystore key.
- **Watch** (`wear/`): children list with battery, accuracy and last-seen; a Google
  **Static Maps** image per child — Warden's night style in dark mode, Google's light
  cartography otherwise — with the child's avatar pin and a reverse-geocoded street
  label; the map zooms (11–20, default 16) with the rotating crown or an on-screen
  +/− pill; **Refresh** writes `/fmk/refresh`, which the phone answers even when its
  app is closed.

## Boundary

The client uses the account's own credentials and nothing else. Sound Around
(listen-in) is deliberately not implemented: the account holds no entitlement, the
server refuses its minute economy (`getLiveMinutes` → 400), and the client does not
defeat that gate. The protocol notes for the rest of that feature are in
`notes/API-NOTES.md` for if the account is ever entitled.

## Build

```bash
./build.sh          # bumps .build-number, runs tests, writes dist/
```

Toolchain matches Settings Sync: JDK 17, AGP 8.9.1, Kotlin 1.9.23, Compose BOM
2024.06.00, compileSdk 36. The release key lives at
`~/.android-keys/find-my-kids-release.jks` (outside the repo); both APKs must sign
with it.

## Install

- Phone: `adb install -r dist/find-my-kids.apk`, then sign in in the app.
- Watch: through the watch-manager agent (registry id `findmykids`), never raw adb.

## Layout

```
fmk_client/     own-account API client (Python, used to prove the protocol)
app/            phone app
shared/         snapshot protocol + Data Layer paths
wear/           watch app
notes/          API notes
apk/, decompiled/   pulled APK and jadx output (untracked)
```
