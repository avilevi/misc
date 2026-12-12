# Warden — child supervision app + server

An Android app (parent + child roles in one APK), a Wear OS watch app, and a
self-hosted Node server. See `README.md` for what it is and the platform constraints
that shape it, and `docs/PROTOCOL.md` for the WebSocket protocol.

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

**Listening during a call is a separate, opt-in path.** `mic_ready` is the FGS type;
`mic_state` (`free` / `in_call` / `in_use`) is live, from `AudioManager.getMode()` plus
the anonymised active-recording list. Two ordinary apps never share the mic, so the child
refuses with `in_call` / `mic_busy` instead of streaming silence. The only sanctioned
exception is an accessibility service: AOSP's `UidPolicy::isA11yOnTop()` accepts any
process state from `PROCESS_STATE_TOP` through `PROCESS_STATE_BOUND_FOREGROUND_SERVICE`
(the always-running monitoring FGS qualifies), and the source must be
`VOICE_RECOGNITION`. The 1x1 `TYPE_ACCESSIBILITY_OVERLAY` is only a fallback for OEMs
that demand a visible window — do not pre-arm it. The path yields the **microphone** (the
child's side and the room), never the far end; call downlink needs
`CAPTURE_AUDIO_OUTPUT`. `call_capture` is a capability, not a promise: if the platform
still silences the capture, the session ends `call_blocked` and the parent is told. The
system microphone toggle / sensor privacy is a third silent path: a normal session ends
`mic_muted` when `isClientSilenced` becomes true, rather than streaming zeros.
**Deploy the server before the APK** — the `audio_stop` reason enum is strict, so an old
server rejects `in_call`/`mic_busy`/`call_blocked`/`mic_muted`. The child's own `AudioRecord` must be
excluded from the `IN_USE` probe or every normal session stops after a second. Verify on
the actual child phone (cellular and WhatsApp, screen off/at ear); unit tests cannot prove
the OEM's audio policy.

**Live state (2026-10-22).** The call-aware protocol and migration are deployed, and APK
**v1.15** is served at `https://child.nvlf.uk/downloads/`. The child phone (`יולי`,
Samsung **SM-A556E**, Android 14) was still on **1.11**; the parent S23 was on 1.14. An old
child reports no `mic_state`/`call_capture`, so the parent UI cannot tell a call from
silence — **check the child's app version before diagnosing a silent session**. Call
capture is still unproven on the device; update the child, tap Restore listening, enable
the accessibility service, then test.

## Wear OS watch app (built 2026-11-09, installed on the Pixel Watch 5, v1.10)

A second parent client: the family's children → one child → live map or listen-in, and
nothing else. After a one-time hand-off it talks to the server directly over the watch's
own Wi-Fi/LTE. The phone is not needed afterwards and is not proxied through.

- **`:core` is a library module now.** `ApiClient`, `WebSocketManager`,
  `AudioPlayer`/`AudioFrame`, the DTOs, `Prefs` and the new `WearProtocol` live there and
  both apps use them. The refresh-token rules and the WebSocket handshake discipline are
  contracts; two copies agree only until someone edits one. The moved tests moved with
  them.
- **The watch APK shares the phone's `applicationId` (`com.warden`) and signing key.**
  The Wearable Data Layer routes only between apps sharing both, and it fails silently
  otherwise — no error, no log, messages simply never arrive. The namespace stays
  separate (`com.warden.wear`) so R/BuildConfig do not collide. A debug watch pairs only
  with a debug phone (both `.debug` and the debug key); `build-watch.sh` refuses to
  publish a release whose certificate differs from the published phone APK.
- **The hand-off carries a short-lived access token, never a refresh token.** Phone
  Settings → *Send settings to the watch* sends
  `{server_url, access_token, email, display_name, language}` over `MessageClient`; the
  watch trades that access token at `POST /auth/watch-session` for a refresh token of its
  own. Sharing the phone's refresh token would make the two clients invalidate each other
  on every rotation: rotation is single-use, and no mutex spans devices. `sendMessage`
  success means only that the Data Layer accepted the message; the watch answers on
  `/warden/config_ack`, and that acknowledgement is what makes the phone say "linked".
  The config captures the server address and the phone's language at that moment;
  changing either means sending the settings again.
- **There is no per-watch unlink yet.** The watch holds a 30-day refresh token whose
  rotation keeps renewing it, and the family screen has no remove action for parent
  devices. A lost watch stays an authorised parent — location and listen-in included —
  until its refresh-token rows are revoked server-side. Revoking a watch is the obvious
  next security task for this surface.
- The watch gets its **own parent Device row**, keyed on its install id. Multiple
  parents are still unsupported in the "join an existing family" sense; the watch is a
  second client for the same single parent account.
- **Listening uses a `mediaPlayback` foreground service.** The phone deliberately has
  none; a watch screen times out in seconds and the session must outlive it. The service
  owns the process and notification, `WatchSession` owns the socket and player (so
  navigating away does not end a session), and a partial wake lock covers the
  receive/decode path.
- **The Listen screen has its own volume control** (2026-11-10, not yet on the watch):
  a Wear `InlineSlider`, ten steps, 0–100%, under the clock while a session is live. It
  scales `AudioTrack.setVolume` — the app's own track — **not** the watch's media stream:
  a Wear device may declare media volume fixed (then `setStreamVolume` silently does
  nothing), and moving the stream would move every sound on the watch, alarms included.
  It therefore cannot make a session louder than the system stream allows, only quieter.
  The value lives in `Prefs` (`listen_volume`), survives sessions and process restarts,
  and every new `AudioPlayer` is started at it. `ListenVolume` in `:core` owns the
  percentage ↔ slider-step mapping, because the slider's Int overload looks its value up
  in a progression and an off-grid value has no position to draw. If the watch's media
  stream is at zero, the screen says so — a slider at 100% over a muted OS is the same
  "broken app" shape as undecodable audio.
- **Build:** `cd android/warden && ./build-watch.sh` — release, verifies the certificate
  against `server/downloads/app-release.apk`, publishes `server/downloads/warden-watch.apk`
  and `watch-version.json`. **Install:** delegate to the watch-manager agent
  (`~/git/misc/Agents/watch-manager/watchctl install warden --yes`). It resolves the
  phone-Termux-to-watch route, records the installed version and queues the install when
  the watch is away. The watch's wireless-debugging port rotates and re-pairing is needed
  after a reset; the agent handles the address discovery. Never install the watch APK by
  hand.
- **Claim the pending config before the exchange.** The exchange saves the session and
  the language to the same DataStore. While the pending payload was still present, those
  writes re-emitted it and the whole link ran again — **five times for one send** on the
  first device test, minting five sessions. `WatchLinker` now removes the payload before
  calling `link`, with `distinctUntilChanged()` as the belt to that braces. A re-send
  logs exactly one `watch linked`.
- **Status (2026-11-09): installed and verified on the Galaxy Watch Ultra (SM-L705F).**
  Server deployed, phone APK v1.16 published and installed, watch APK v1.7 installed and
  linked. Verified on the wrist: the Settings hand-off links the watch (and the phone
  shows *Watch linked ✓* from the ack), the children list shows the child and their
  online/last-fix state, and the map loads OSM tiles with the live marker and trail.
  The listen path has also been exercised: the session starts, the watch's `AudioPlayer`
  opens the AAC stream, and recent sessions end `mic_muted` because the child's phone is
  **Family Link-locked**, which silences the mic at the OS level (the child row itself is
  healthy: `micReady=true`, `micState=free`, app 1.15). Earlier sessions relayed 150+
  frames. Watch v1.7 shows the end reason on screen; audio by ear is still not confirmed
  by me.
- **A server-ended session returns to Idle with a message, not Failed.** The watch's
  Listen screen originally rendered the message only for `Failed`, so `mic_muted`,
  `in_call`, `timeout` and `disconnect` all looked like "the red Stop flashed and the
  button came back" — indistinguishable from a broken app. It now shows `state.message`
  in Idle too. Do not collapse those two phases in the UI.
- Wear Compose is pinned to **1.3.1** (Compose 1.6.0, kotlin-stdlib 1.8.22); later
  releases ship Kotlin 2.x metadata this 1.9.23 compiler refuses. The Wear
  `compose-navigation` library is deliberately not used — its swipe-to-dismiss gesture
  competes with the map's pan. Plain `NavHost` plus explicit Back chips is the trade.

**iOS scope.** A parent iPhone client is feasible; a child iPhone app cannot do remote
background mic or call listening. iOS blocks starting a recording from the background,
gives the mic to a call, and exposes no third-party call-recording API. See the
`warden-ios-feasibility` memory; do not promise iOS call capture.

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
- **Refresh tokens are single-use, and there must be exactly one `ApiClient` per
  process.** `ApiClient.get()` hands out the shared instance and the `refreshMutex` only
  serialises rotations *within* an instance — a client per screen is a mutex per screen
  and no serialisation at all. A burst of refreshes (resume fires three, from the
  socket, the device list and the resume handler) rotated the same token concurrently;
  the losers presented a token revoked milliseconds earlier and the server answered 401.
  On the wire that looks like two `/auth/refresh 200`s a few milliseconds apart followed
  by 401s. The server's rotation is now claimed conditionally (`updateMany` where
  `revokedAt: null`), so a race has one winner instead of two.
- **"The server refused the token" and "we never got an answer" are different answers,
  and conflating them is how a live session gets declared dead.** `RefreshOutcome` keeps
  them apart; only `Rejected` may end the session, and `Unavailable` falls through to the
  ordinary backoff. Likewise `LinkState.Fatal` is not permanent: `ParentSession.start()`
  and `onResume()` call `start()` (not `ensureRunning()`, which honours the verdict) so a
  reopened screen retries once, and sign-out calls `ParentSession.stop()` +
  `Prefs.clearSession()`. The "Sign in again" button used to only navigate, so two fresh
  sign-ins landed on the same dead socket and the app went on saying "session expired"
  with valid tokens in storage — the only way out was force-quitting.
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
- **The Wearable Data Layer is silent about every prerequisite it failed.** Same
  `applicationId`, same signing certificate, both apps installed — miss any of them and
  `sendMessage` succeeds while nothing ever arrives. `build-watch.sh` compares the watch
  certificate to the published phone APK for exactly this reason, and a debug phone
  cannot pair with a release watch.
- **Family Link and a sideloaded Warden cannot be made to cooperate through Family
  Link.** Family Link's app list is built around Play-installed apps and often omits
  sideloaded ones, so Warden cannot be added to Bedtime/School-time allowed apps or have
  its app permissions managed there. A Family Link device lock still silences the child's
  capture at the OS level (`AudioRecord.isClientSilenced` → `mic_muted`), and an
  unprivileged app cannot override the system microphone privacy toggle. The parent must
  unlock the device from Family Link for the session (the screen can then be off; the
  foreground service keeps listening), or change the management layer. Do not try to
  bypass this from Warden; the honest report is `mic_muted`, which the clients now show.
  **There is no official Family Link API.** Unofficial clients such as
  `familylink-bonustime` and `HAFamilyLink` drive Google's internal `kidsmanagement`
  endpoints with browser-session cookies; they expire, break without notice, and carry
  Google ToS/account risk. Do not bake one into the Warden server. At most, a separate
  parent-side bridge could unlock before a session and re-lock afterwards.
- **Cloudflare caches the APK by extension.** The updater appends `?v=<versionCode>` and
  the server sends `no-store`; both are required or a freshly published build stays
  invisible for hours.
- **The claude shell is `tcsh`, not bash.** Compose/heredoc snippets need `bash -c`, and
  `set -euo pipefail` style scripts must be invoked explicitly.
- The tuned **ping interval is not cosmetic** — idle sockets through OkHttp/cloudflared
  die at ~15–20s of silence. Don't raise `wsPingIntervalMs` without measuring.
- **Maps need the Google key, and the key has two APIs behind it.** Both modules read
  `MAPS_API_KEY` from the gitignored `local.properties` (phone: manifest placeholder;
  wear: `buildConfigField` in namespace `com.warden.wear`). The **Maps SDK for Android**
  draws the two phone maps; there is **no Maps SDK for Wear OS**, so the watch requests
  a **Static Maps** image (640 px, Night style rules re-expressed as `style=` params,
  trail as `path=`, avatar pin drawn by Compose on top, Nominatim street label). Static
  Maps is billed per request and its API must be enabled separately — an enabled Maps
  SDK alone still answers `403 "This API is not activated"` (plain text, which the watch
  maps to a friendly bubble). The REST call sends `X-Android-Package`/`X-Android-Cert`
  (runtime signing SHA-1) so an Android-app key restriction matches it.
- **Both apps follow the system dark mode, like the reference app.** Colours are a
  `WardenPalette` in a `staticCompositionLocalOf`; token names are `@Composable get()`
  properties (do not use them inside `LaunchedEffect`/`remember` bodies — capture the
  colour first). Phone maps load `res/raw/map_night.json` or the empty `map_light.json`.
  XML: `values/themes.xml` light, `values-night/themes.xml` dark.
- **osmdroid is gone from both modules** (its keyless dark tiles disappeared — CARTO
  began serving API-key watermarks, and Esri's dark raster is grey and capped at zoom
  16). Do not reintroduce it without solving both.
- **`LocalLifecycleOwner` is at `androidx.compose.ui.platform`, not
  `androidx.lifecycle.compose`.** The latter only exists from lifecycle 2.8; this app
  pins 2.7.0 to stay on the Kotlin 1.9.23 / Compose 1.5.11 pairing.
- **`getBackgroundPermissionOptionLabel()` does not exist on `LocationManager`** in the
  android-36 platform jar. The plan called for using the OS's own wording for the
  background-location prompt; that helper was removed. If you want the localised label
  later, find the correct API first rather than assuming.
- **Compose cannot smart-cast a delegated property.** `state.label` inside a null check
  fails with "smart cast is impossible" — capture it into a local first.

- **A parent's socket dying with 1006 a few seconds into a listen is usually the screen
  timing out, not the child.** The parent app has no foreground service by design, so
  backgrounding it ends the session; the server records `disconnect`. `ListenScreen` now
  sets `keepScreenOn` while Connecting/Listening. A healthy session can still be silent:
  an old child (pre-1.14) streams silence during a call, and the system mic toggle is
  reported as `mic_muted` only in v1.15+. Read the child's `appVersion` and the session's
  `endReason` before blaming the relay.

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
android/warden/core/src/main/kotlin/com/warden/   shared REST/socket/audio/DTOs/Prefs
android/warden/core/src/test/kotlin/com/warden/   the moved client/model/audio tests
android/warden/wear/src/main/kotlin/com/warden/wear/  Wear app: screens, session, link
android/warden/wear/src/test/kotlin/com/warden/wear/  ListenActionTest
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
