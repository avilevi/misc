# Warden

A parental supervision system: an Android app on the parent's phone and the child's
phone, backed by a self-hosted server, giving the parent live location, remote ringer
and volume control, and the ability to listen in on the child's surroundings.

Built for supervising the user's own minor child on a phone the user controls. The
closest commercial equivalent is findmykids.

## Layout

```
child-supervision/
├── server/          Node + Express + Prisma + PostgreSQL; HTTP API, WebSocket hub,
│                    and the APK distribution endpoint
├── android/warden/  the Gradle project (M2 onwards)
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

Three hard Android constraints shape the whole design. They are not workarounds for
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

Around 230 tests: the server's auth, pairing, device, location, command and WebSocket
behaviour against a real PostgreSQL; and JVM unit tests for the Android logic that can be
tested without a phone. `./test.sh server:unit` runs the fast subset with no database.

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
| **M3** remote ringer and volume | not started |
| **M4** listen-in audio | not started |
| **M5** hardening (OEM battery, watchdog, self-update) | not started |
| **M6** web parent dashboard | not started |

M2 shipped: the Android app in both roles, device pairing, the permission ladder,
`MonitorService` with its FULL/DEGRADED type state machine, the location outbox, and the
parent's device list and osmdroid map. Command dispatch is wired end to end on the server
and returns `not implemented yet` from the device — that is M3's work, and a parent
seeing an honest failure is better than one seeing a false success.

**Not yet exercised on a real device.** The APK builds, signs and installs, and its
manifest has been verified at the artifact level (`foregroundServiceType=0x40000088`,
`stopWithTask=false`), but nothing here has run on a phone. In particular the assumption
M4 rests on — that holding the microphone FGS type without an active `AudioRecord` does
not light the privacy indicator — is still unverified. It is the first task of M4 for
exactly that reason.

The plan of record is the approved plan document; `docs/PROTOCOL.md` is the normative
protocol reference and `server/src/websocket/protocol.js` is its source of truth.
