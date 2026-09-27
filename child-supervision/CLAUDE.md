# Warden — child supervision app + server

An Android app (parent + child roles in one APK) with a self-hosted Node server. See
`README.md` for what it is and the platform constraints that shape it, and
`docs/PROTOCOL.md` for the WebSocket protocol.

## Reference for conventions

The Android app follows **`~/git/NovaLife/novalife-unified-inbox`**, not
`healthconnect_to_gcal` — that one is explicitly outdated. Specifically:

- Compose + Material3, `AndroidViewModel` + private `MutableStateFlow` exposed as
  `StateFlow`, mutated via `_state.value = _state.value.copy(...)`, with an immutable
  `XxxState` data class declared above the class in the same file.
- **No DI framework.** Dependencies are constructed directly (`private val api = ApiClient(app)`).
- **No Room, no KSP.** DataStore for settings; a small `SQLiteOpenHelper` for the location
  outbox (the one place append-heavy durable storage is genuinely needed).
- OkHttp + Moshi (`KotlinJsonAdapterFactory`, reflective, all DTO fields nullable/defaulted
  so Moshi never throws on schema drift). All DTOs in one `models/Models.kt`.
- `android.util.Log` with a per-class `private const val TAG`. Truncate tokens in logs.
- Comments explain **why**, not what. Box-drawing section separators (`// ── Auth ───`).
- Commit style: `type: lowercase subject`, then a multi-paragraph why body.

**Toolchain:** Gradle 8.11.1, AGP 8.9.1, Kotlin 1.9.23, Compose compiler ext 1.5.11,
Compose BOM 2024.06.00, JDK 17, `minSdk 26` / `targetSdk`+`compileSdk 36`, no version
catalog. **Those three Compose-related versions move together** — Kotlin, the compiler
extension and the BOM are version-locked to each other.

## Server conventions

Node 22 + Express 4 + Prisma 6 + PostgreSQL 16. CommonJS, not ESM. Prisma uses the
`prisma-client-js` generator — the same shape as NovaLife, deliberately.

- Routes are thin; logic lives in `src/services/`. `websocket/protocol.js` is the single
  source of truth for the wire format and both ends conform to it.
- Zod-validate every request body and every inbound socket payload. Never let a malformed
  field reach Prisma and surface as a 500.
- **`asyncHandler` is mandatory on async routes.** Express 4 does not await handlers, so
  an unwrapped async route that throws hangs the request until it times out.
- Errors carry an `http.status`; the middleware in `app.js` renders them.
- The server is **single-process by design** — the connection hub is in-memory. Running
  more than one worker silently breaks routing.

## Milestone state, so the UI isn't mistaken for working software

M1 (server) and M2 (location) are done and in use. **M4 (listen-in) is built but not
confirmed by ear** — the whole path exists and the relay is verified end to end against
the live server with real sockets, but nobody has listened to it yet. Two playback bugs
were found and fixed in v1.11 (the ADTS header was never stripped before the decoder, and
output was routed to the earpiece rather than the speaker); that fix is untested. **Do not
describe listening as working until someone has heard audio.**

**M3 ringer/volume** was skipped and is next, then M5 hardening and M6 web dashboard.

**Multiple parents are not supported.** Every registration creates its own account — one
account is one family — and pairing only ever creates *child* devices. There is no
"join an existing family as a second parent" flow, though the original brief asked for
one. The family-members list shows its limits until that exists.

Listening has a constraint worth restating to anyone testing it: **the child's phone must
have been opened since its last reboot.** Android allows a microphone foreground service
to be started only from a visible Activity, so after a restart the phone holds the
location service but not the microphone type until someone taps the notification or opens
the app. The parent's Listen button is hidden while that is the case, and the server
refuses with the reason rather than starting a session that would never produce audio.

## Gotchas that have already bitten

- **`ApiClient` has exactly one OkHttp client.** An earlier version had two and picked
  per request, branching on whether the request already carried an `Authorization`
  header — which is the header the *interceptor* adds. Nothing ever arrived carrying it,
  so every call took the bare client, **no request ever sent a token**, and the refresh
  path never ran. Every authenticated endpoint returned 401.
  Tests of parsing could not see it, and the app looked healthy because the device list
  comes from the WebSocket handshake rather than `GET /devices`. Adding a device was the
  first thing that exposed it. `ApiClientTest` now asserts on what actually goes over the
  wire, using MockWebServer — keep that property if you touch the client.
- **A parent's access token lasts 30 minutes, and the WebSocket does not go through
  `ApiClient`'s 401 interceptor.** That interceptor only covers REST. A socket that
  reconnects with a stale token is refused by the server before any interceptor sees it.
  `WebSocketManager` therefore takes a `tokenProvider` (which may refresh) plus an
  `onAuthRejected` hook, and both are load-bearing — without them a parent app cannot
  reconnect after being backgrounded for more than half an hour, which is to say,
  essentially ever. See `ReconnectPolicy`, which owns the decision and is unit tested
  because this bug was invisible in the running app.
- **A parent's socket is *expected* to die whenever the app is backgrounded.** There is
  deliberately no foreground service on a parent's phone. So `ParentSession.onResume`
  has to actively rebuild the connection; treating "already started" as "still working"
  is how the app sat on "reconnecting" forever.
- **The WebSocket handshake must send `install_id`.** A parent's device row is keyed on
  `(accountId, installId)`. Login sends the app's real install id; if the handshake omits
  it, the server invents a model-derived one, fails to match, and creates a *second*
  device row for the same phone. This showed up on the admin page as an S23 listed twice.
- **Installing an update kills the process, and on a child's phone the service comes
  back DEGRADED — no microphone.** `UpdateChecker.downloadAndInstall` therefore raises the
  re-arm prompt *before* handing the APK to the installer, so it is already on screen
  when the phone comes back. Without that, updating the app would silently end a parent's
  ability to listen until the child next opened Warden by hand. This is easy to
  "simplify" away; don't.
- **The APK URL carries `?v=<versionCode>` and the server sends `no-store`.** Both are
  required. Cloudflare caches by extension, so a republished `app-release.apk` stays
  invisible at the plain URL until the cache expires — NovaLife lost a release to this for
  hours. Verified live: `cf-cache-status: BYPASS` on the version-scoped URL.
- **Pre-auth WebSocket closes bypass the hub, so they logged nothing.** A reconnecting
  client being refused with 4401, over and over, left no trace — the only evidence was an
  absence of log lines, which is indistinguishable from the client not trying. `safeClose`
  logs now.

- **Tests run against source; the deployment runs an image. A green suite does not mean
  the fix is live.** Run `./scripts/deploy.sh` after any change under `server/src`.
  **This has now bitten twice** — once serving a 500 from an old image, once serving a
  server with no audio code at all, which made listening silently do nothing with no error
  anywhere. Because documenting it was evidently not enough, `./test.sh` now ends by
  checking whether the running container predates the source and saying so loudly. If it
  reports STALE, run `./scripts/deploy.sh` before believing anything you tested.
- **`docker compose up` without the dev override drops the test database port.** Always
  go through `./test.sh`, which passes both compose files. Symptom: "Can't reach database
  server at 127.0.0.1:5433".
- **The container runs as uid 1000 and so should anything bind-mounted.** `prisma/` is
  bind-mounted for authoring migrations; if the container ever runs as root, every
  generated migration lands on the host root-owned and the next run fails with a
  permission error that has nothing to do with the migration. This already happened once.

- **A throwing timer kills the whole process.** `setupWebSocket` runs its periodic work
  through the `every()` helper, which isolates each tick, and `server.js` installs an
  `uncaughtException` handler. Without both, one bad callback drops every connected
  child phone. This happened during M1 — the 20s ping timer referenced an unimported
  `WebSocket` and crashed the server the moment a socket was connected.
- **A migration that isn't baked into the image is not applied.** The production
  container runs `prisma migrate deploy` against the migrations inside the image. After
  authoring one with the dev override, **rebuild** (`docker compose up -d --build api`)
  or a fresh deploy creates no tables. `docker compose down -v && up -d` is the honest
  test of the deploy path.
- **Auth is on the first WebSocket message, never a query param.** Query strings land in
  access logs. NovaLife passes its token in the query string and never verifies it —
  do not copy that.
- **Cloudflare caches the APK by extension.** The updater appends `?v=<versionCode>` and
  the server sends `no-store`; both are required or a freshly published build stays
  invisible for hours.
- **The claude shell is `tcsh`, not bash.** Compose/heredoc snippets need `bash -c`, and
  `set -euo pipefail` style scripts must be invoked explicitly.
- The tuned **ping interval is not cosmetic** — idle sockets through OkHttp/cloudflared
  die at ~15–20s of silence. Don't raise `wsPingIntervalMs` without measuring.
- **osmdroid must have its cache pointed at app-private storage** in `WardenApp.onCreate`.
  Left to auto-detect it writes to shared external storage, which scoped storage blocks
  on API 29+, and the map dies with "Unable to start the sqlite tile writer". This is the
  single most common osmdroid deployment failure.
- **`LocalLifecycleOwner` is at `androidx.compose.ui.platform`, not
  `androidx.lifecycle.compose`.** The latter only exists from lifecycle 2.8; this app
  pins 2.7.0 to stay on the Kotlin 1.9.23 / Compose 1.5.11 pairing.
- **`getBackgroundPermissionOptionLabel()` does not exist on `LocationManager`** in the
  android-36 platform jar. The plan called for using the OS's own wording for the
  background-location prompt; that helper was removed. If you want the localised label
  later, find the correct API first rather than assuming.
- **Compose cannot smart-cast a delegated property.** `state.label` inside a null check
  fails with "smart cast is impossible" — capture it into a local first.

## Testing

```bash
./test.sh                # everything — run this before committing
./test.sh server         # server only
./test.sh server:unit    # fast, no database
./test.sh android        # Android JVM unit tests

./scripts/deploy.sh        # rebuild + restart the API, and verify it took
./scripts/deploy.sh --check # is the running server older than the source?
```

`test.sh` owns the database lifecycle on purpose. Postgres needs the dev compose override
to publish its loopback port, and bringing the stack up **without** it silently drops that
mapping — the tests then fail with "can't reach database server", which reads like a code
problem and is not one. The script always passes both compose files so that cannot happen.

The suite is ~230 tests. `test.sh` is the only entry point worth remembering.

### Layout

```
server/test/
├── helpers/     env (points DATABASE_URL at warden_test), db, server, api, ws
├── unit/        pure logic — tokens, protocol validation
└── integration/ auth, pairing, devices, locations, commands, websocket
android/warden/app/src/test/kotlin/com/warden/
├── service/FgsTypesTest          the foreground-service type union
├── child/LocationFilterTest      the fix filter
├── child/OutboxStoreTest         the durable queue (Robolectric)
├── child/PermissionLadderTest    step order and the optional/required split
└── models/ModelsTest             DTO parsing and null tolerance
```

### Conventions

- **`node:test`, not Jest.** Built into Node 22, zero dependencies, no config — it fits
  this repo's style. Assertions are `node:assert/strict`.
- **Integration tests use a real server on an ephemeral port and a real database.** The
  things most worth testing here — the socket handshake, presence fan-out, the offline
  command queue, location deduplication — only exist once there is a socket and a
  constraint to violate. A mocked version would prove nothing about them.
- **`test/helpers/env.js` must load first.** It is wired in via `--require` in the npm
  script because `src/lib/prisma.js` reads `DATABASE_URL` at construction. Setting it
  later would silently point the tests at the real database.
- **One server per test file.** The connection hub is a module-level singleton, so two
  servers in one process would share a registry and tests would see each other's devices.
- **Reset limiters between tests.** `resetAllLimiters()` in `beforeEach`. Rate limiters
  are per-process, so a test that exhausts a bucket would otherwise 429 every test after
  it in the same file.
- **Assert the failure cases.** Most of these tests assert on 400/401/404/409/429 and on
  cross-family isolation, because that is where the interesting behaviour is.
- **Comments explain why the assertion matters,** not what it does. A test that only
  restates the code is not worth keeping.

### Adding tests as features land

- New server route → an integration file under `test/integration/`, using `api.family()`
  to get a paired family in one call.
- New WebSocket message type → add it to `protocol.js` and cover it in
  `websocket.test.js`; both the accepted shape and the rejected one.
- New command type → `COMMANDS` is whitelisted in the schema, so add it there and the
  `the whitelist covers every documented command` test will pick it up automatically.
- New Android logic → extract the decision into a small pure object (the way
  `LocationFilter` was pulled out of `LocationPipeline`) and unit test that. Anything
  that needs a device to exercise belongs in the M5 soak test, not here.

### Android testing notes

- JVM unit tests only — no instrumentation, so the suite runs without a connected
  device. That matters: the phone that would need plugging in is the child's.
- **Robolectric is pinned to API 34** in `app/src/test/resources/robolectric.properties`.
  It refuses to build an SDK 36 sandbox on Java 17 (it wants Java 21, which this machine
  does not have). Everything currently under test — SQLite, `Location`, permission
  checks — behaves identically at 34 and 36. If a future test genuinely needs newer
  platform behaviour, install JDK 21 and drop the pin rather than working around it.
- `FgsTypesTest` asserts `FgsTypes.FULL == 0x40000088`, which is what
  `aapt2 dump xmltree` reports for the built APK. That deliberately couples the Kotlin
  constant to the manifest: change one without the other and the test fails, which is
  much better than `startForeground` throwing on a child's phone.

### Still driving the server by hand

The fake clients remain useful for exploring behaviour the tests do not cover:

```bash
cd server
node src/tools/fake_parent.js --email x@y.z --password hunter2two --register --new-code
node src/tools/fake_child.js --code XXXX-XXXX --mic-ready
```

`fake_child.js` caches its token in `.fake-child.json` (gitignored).

## Verification before calling a milestone done

- Full cold start: `docker compose down -v && docker compose up -d`, then confirm
  migrations applied and `/readyz` reports the DB up.
- Auth rejections: garbage device token → `4401`; no hello → `4408`; a parent JWT
  claiming `role:"child"` → `4401`; another family's device id → `404`.
- Replayed location batch → second call reports `accepted: 0` (the dedupe constraint is
  what protects the outbox replay).
- Command round trip: REST/WS dispatch → child receives → `command_ack` → parent sees
  `command_result`, and the row ends `acked` with a timestamp in the DB.
- Sockets must survive **past a 20s ping tick** with live connections — that is the
  window the M1 crash lived in.
- **Verify the FGS type union in the built artifact, not just the source.** After a
  release build:
  ```bash
  $ANDROID_HOME/build-tools/36.0.0/aapt2 dump xmltree \
    --file AndroidManifest.xml app/build/outputs/apk/release/app-release.apk \
    | grep foregroundServiceType
  ```
  It must be `0x40000088` — SPECIAL_USE | MICROPHONE | LOCATION. Anything less means the
  service cannot hold the microphone type, and there is no way to add it back at runtime.
  `build-and-publish.sh` prints this automatically.

## Deployment

See `docs/DEPLOY.md`. The cloudflared edit needs root, so the user runs those steps
themselves. The API binds to `127.0.0.1:8090` only; cloudflared is the sole ingress.
