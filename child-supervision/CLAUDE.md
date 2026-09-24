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

## Gotchas that have already bitten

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
cd server
npm install
docker compose exec -T postgres psql -U warden -d warden -c '\dt'   # sanity
node src/tools/fake_parent.js --email x@y.z --password hunter2two --register --new-code
node src/tools/fake_child.js --code XXXX-XXXX --mic-ready
```

Always drive the server with the fake clients before building Android code on top of a
protocol change. `fake_child.js` caches its token in `.fake-child.json` (gitignored).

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
