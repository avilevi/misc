# Warden

A parental supervision system: an Android app on the parent's phone and the child's
phone, a Wear OS watch app for the parent, and a self-hosted server, giving the parent
live location, remote ringer and volume control, and the ability to listen in on the
child's surroundings.

Built for supervising the user's own minor child on a phone the user controls. The
closest commercial equivalent is findmykids.

## Layout

```
child-supervision/
├── server/          Node + Express + Prisma + PostgreSQL; HTTP API, WebSocket hub,
│                    and the APK distribution endpoint
├── android/warden/
│   ├── app/         the phone APK (parent + child roles)
│   ├── core/        shared REST client, socket, audio, DTOs and preferences
│   └── wear/        the Wear OS watch APK (parent client)
└── docs/
    ├── PROTOCOL.md  normative WebSocket protocol
    └── DEPLOY.md    how to run and deploy the server
```

## No audio is ever stored

This is the most important property of the design, and it is not incidental. Audio is
relayed live from the child's phone to the parent's and then discarded. The only thing
the server keeps is an `AudioSession` row recording *who* listened, to *which* device,
and for *how long*. There is no recording feature and no retention of audio anywhere.

## What the platform allows, and what it doesn't

Four hard Android constraints shape the whole design. They are not workarounds for
laziness — they are the platform, and the app is built honestly around them:

1. **A microphone foreground service cannot be started from the background.** On
   targetSdk 34+, `startForeground()` with the `microphone` type while the app has no
   visible Activity throws `SecurityException`. Even a high-priority FCM push is not an
   exemption. So the monitoring service is started **once**, from the "Enable
   monitoring" button while the phone is in the parent's hands, and left running.

2. **The service's type set is fixed at start and cannot be widened later.** It starts
   holding the union of every type it will ever need (`location | microphone |
   specialUse`) and is never stopped. Adding `microphone` to an already-running
   background service does not work. This is also why `android:stopWithTask="false"` is
   load-bearing: swiping the app from Recents must not kill it.

3. **The green microphone indicator and the foreground-service notification cannot be
   hidden.** No device-policy API, no provisioning flag, no manifest attribute — there
   is no configuration in which this app silently streams a microphone. The app does not
   attempt to evade either. The indicator appears only while the mic is actually open;
   the notification is permanent.

4. **A call owns the microphone.** Android never lets two ordinary apps capture at once,
   and during a cellular or WhatsApp call the call always receives the audio; the other
   app gets silence. Call downlink audio is behind `CAPTURE_AUDIO_OUTPUT`, a system
   permission, and playback capture excludes voice calls. The one sanctioned exception
   is an **accessibility service** using `VOICE_RECOGNITION`: with Warden's monitoring
   foreground service running, it can capture the **microphone** during a call — the
   child's side and the room, never the other party. That feature is opt-in (Settings →
   Accessibility on the child's phone), and if the platform still silences the capture
   the parent is told (`call_blocked`) rather than left with a silent session. The same
   applies when the system microphone toggle is off (`mic_muted`).

A consequence worth stating plainly: **listen-in stops working after a reboot** until
someone opens Warden on the child's phone once, because boot receivers are barred from
launching microphone-typed services. Location, presence, ringer and volume all survive
reboots. The permanent notification carries a "Restore listening" action so restoring it
is one tap, and the parent UI shows the unavailable state rather than pretending
otherwise. The alternative — provisioning as device owner — would restore it unattended
but requires factory-resetting the child's phone.

## Running it

See [docs/DEPLOY.md](docs/DEPLOY.md). In short:

```bash
cd server
cp .env.example .env      # fill in POSTGRES_PASSWORD and JWT_SECRET
docker compose up -d --build
curl -s http://127.0.0.1:8090/readyz
```

## Admin page

`https://child.nvlf.uk/admin` — every family, every device, who is connected, whether
each child can actually be listened to right now, recent audio sessions and recent
activity. Plus `/admin/api/stats` for the same thing as JSON.

HTTP Basic auth, credentials in `server/.env`. **Leave `ADMIN_USER`/`ADMIN_PASSWORD`
unset and the page is disabled entirely** — it is the most sensitive view in the system,
so a missing password means nobody can see it rather than everybody can.

## Tests

```bash
./test.sh
```

Around 300 tests: the server's auth, pairing, device, location, command and WebSocket
behaviour against a real PostgreSQL; and JVM unit tests for the phone, shared core and
watch logic that can be tested without a device. `./test.sh server:unit` runs the fast
subset with no database.

See `CLAUDE.md` for the layout and the conventions for adding to it.

## Building the app

```bash
cd android/warden
./build-and-publish.sh
```

That builds a release APK, verifies its signature and manifest, and publishes it to
`server/downloads/`, where the server serves it. There is no CI and no GitHub Release:
the phone updates from whichever server it is pointed at, checking
`<serverUrl>/downloads/version.json` against its own `versionCode`.

Signing credentials live in `~/.android-keys/` — deliberately **not** in this repo. A
leaked key here is not like a leaked key for a chat app: it would let someone sign an
update that the child's phone accepts as genuine, inheriting a persistent
microphone-capable service and the trust of the existing "Warden is active"
notification. Back up `~/.android-keys/warden-release.jks` somewhere else; losing it
means the app can no longer be updated in place, only uninstalled and re-paired.

## Wear OS watch app

A second parent client for a Wear OS watch: the family's children, a live map, and
listen-in. It is **standalone after one hand-off** — it talks to the server over the
watch's own Wi-Fi or LTE, and the phone is not needed.

1. Install `server/downloads/warden-watch.apk` on the watch.
2. Open Warden on the watch once.
3. On the phone: Settings → *Wear OS watch* → *Send settings to the watch*.

The phone sends a short-lived access token over the Wearable Data Layer; the watch
exchanges it at `POST /auth/watch-session` for a refresh token of its own. Sharing the
phone's refresh token would make the two clients invalidate each other on every
rotation. The two APKs must share the phone's `applicationId` **and** signing key, or
the Data Layer silently drops every message — `build-watch.sh` checks the watch's
certificate against the published phone APK. A debug watch pairs only with a debug
phone.

Listening uses a `mediaPlayback` foreground service so it survives the watch screen
turning off. Audio is relayed and discarded exactly as on the phone.

```bash
cd android/warden
./build-watch.sh
```

The build machine usually cannot reach the watch. Push the APK to the phone and install
it from the phone's Termux over wireless debugging; the watch's port rotates and
re-pairing is needed after a reset.

**Status (2026-11-09):** installed and verified on the Galaxy Watch Ultra. The server is
deployed, the phone is on v1.16 and the watch on v1.7. The Settings hand-off links the
watch, and the children list and live map (marker + trail) work. The listen path starts
and the watch opens the AAC stream, but recent sessions end `mic_muted` because the
child's phone is **Family Link-locked**, which silences the mic at the OS level; v1.7 now
displays that reason on the watch instead of silently reverting. Family Link's app lists
generally do not cover sideloaded apps, so Warden cannot be exempted there — unlock the
device for a listening session. Audio by ear is not confirmed by me.

## Testing without a phone

Two CLI harnesses speak the real protocol, so the server can be exercised end to end
before any Android code exists:

```bash
cd server
npm install

# Parent: registers, prints a pairing code, watches its devices
node src/tools/fake_parent.js --email you@example.com --password hunter2two --register --new-code

# Child: redeems that code, then streams synthetic GPS and acks commands
node src/tools/fake_child.js --code XXXX-XXXX --mic-ready
```

`fake_child.js` caches its device token in `server/.fake-child.json` (gitignored), so
later runs reconnect without re-pairing.

## Status

The app updates itself: it checks `<serverUrl>/downloads/version.json` against its own
`versionCode` on launch and offers a newer build, downloading and installing it in place.
There is no store in the loop. Settings also has a manual *Check for updates*, and a
*Share the download link* button for getting the app onto another phone — the add-a-device
screen sends the link and the pairing code together.

| Milestone | State |
|---|---|
| **M1** server, Docker, auth, pairing, WebSocket hub | **done** |
| **M2** child location → parent live map | **done** |
| **M3** remote ringer and volume | skipped |
| **M4** listen-in audio, call-aware | built; not confirmed by ear |
| **M5** hardening (OEM battery, watchdog, self-update) | in progress |
| **M6** web parent dashboard | not started |
| **Wear OS watch app** | built and unit-tested; not yet on the watch |

M2 shipped: the Android app in both roles, device pairing, the permission ladder,
`MonitorService` with its FULL/DEGRADED type state machine, the location outbox, and the
parent's device list and osmdroid map. M4 is built end to end — the relay is verified
against the live server with real sockets — but no one has confirmed the audio by ear.
M5's self-update path is in use; the remaining hardening and the M6 dashboard are still
open.

**The phone app is in use; the watch app is not yet on hardware.** The child and parent
phones are running published builds. The watch APK's manifest and signing certificate
are verified at the artifact level (`com.warden`, minSdk 34, `android.hardware.type.watch`,
`foregroundServiceType=mediaPlayback`), but nothing in `wear/` has run on the watch yet.
It needs `POST /auth/watch-session` deployed and the phone APK with the *Send settings*
section published first.

The plan of record is the approved plan document; `docs/PROTOCOL.md` is the normative
protocol reference and `server/src/websocket/protocol.js` is its source of truth.
