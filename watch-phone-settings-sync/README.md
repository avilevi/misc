# Settings Sync

Two companion apps — a phone app and a Wear OS app — that keep two settings in step
over the Wearable Data Layer. No server, no account.

| Setting | What it actually is |
|---|---|
| **Do Not Disturb** | The real system DND on both devices. |
| **Sleep** | The watch's real **Bedtime Mode**. The phone app mirrors it and its Sleep switch turns it on/off on the watch. |

Samsung's own Sleep mode is closed to third-party apps — it can be neither read nor
set — so on the phone side "Sleep" is the watch's Bedtime Mode, shown in our app.

Sleep and DND are coupled on purpose:

- turning **Sleep on** turns DND on on both devices;
- turning **Sleep off** restores the DND state from before sleep — unless DND was
  changed deliberately while asleep, in which case that choice stands.

While the phone is in Sleep (i.e. while the watch is in Bedtime Mode), the phone also
switches to **grayscale** through the system color correction (monochromacy), and
restores the previous color-correction state on wake. This needs `WRITE_SECURE_SETTINGS`
on the phone, granted once over adb.

## How it works

- `shared/` — the wire format and the `SyncController` state machine. One DataItem per
  setting (`/settings_sync/dnd`, `/settings_sync/sleep`), each carrying its value,
  wall-clock timestamp, origin and cause.
- Last writer wins **per field**. The state is stored before the system is touched, so
  the device's own change callback cannot echo our write back as user intent.
- DataItems are durable: a change made while the other device is away is delivered when
  it reconnects, and a newly installed app reads the items that already exist.
- `app/` — the phone (`com.avilevi.settingssync`), Compose.
- `wear/` — the watch (same applicationId — the Data Layer routes only between APKs
  sharing an applicationId *and* signing key), Wear Compose.
- `wear/libs/wear-sdk.jar` — compile-only stub for `com.google.wear.*`. At runtime the
  watch supplies those classes through `<uses-library android:name="wear-sdk">`.

On Wear OS 6 the focus-mode permissions are split: `READ_FOCUS_MODES` is a normal
install-time permission (Bedtime Mode is *readable*), while `WRITE_FOCUS_MODES` is
**signature|privileged**, so a normally-signed app **cannot set Bedtime Mode**. The old
`Settings.Global` bedtime keys no longer exist on Wear OS 6 either. DND is therefore
written through `NotificationManager` (`ACCESS_NOTIFICATION_POLICY`) and read from that
same active filter. The watch publishes a `sleep_writable` capability; the phone disables
its Sleep switch when it is false. The watch still mirrors Bedtime Mode transitions to
the phone, and Sleep's DND coupling still runs. Samsung's Sleep mode (Modes and
Routines) has no public API and is not integrated.

## Build

```bash
./build.sh          # bumps .build-number, runs tests, builds both signed release APKs
./build-watch.sh    # watch only; this is what watch-manager's `watchctl build` runs
```

Outputs:

```
app/build/outputs/apk/release/app-release.apk
wear/build/outputs/apk/release/wear-release.apk
```

The release keystore lives outside the repo at `~/.android-keys/settings-sync-release.jks`
(with `settings-sync-keystore.properties` beside it); `env.sh` exports it. Both APKs must
be signed with the same key or the Data Layer silently delivers nothing.

## One-time permissions

Phone — DND access, the notification-observer keep-alive, and grayscale on Sleep:

```bash
adb shell cmd notification allow_dnd com.avilevi.settingssync
adb shell cmd notification allow_listener com.avilevi.settingssync/com.avilevi.settingssync.app.DndListenerService
adb shell pm grant com.avilevi.settingssync android.permission.WRITE_SECURE_SETTINGS
```

(DND access is also grantable in Settings → Notifications → Special app access →
Do Not Disturb access. The app shows a button when it is missing.)

Watch — the observer keep-alive and the fallbacks:

```bash
adb shell cmd notification allow_listener com.avilevi.settingssync/com.avilevi.settingssync.wear.DndListenerService
adb shell cmd notification allow_dnd com.avilevi.settingssync
adb shell pm grant com.avilevi.settingssync android.permission.WRITE_SECURE_SETTINGS
# READ_FOCUS_MODES is normal and already granted at install.
# WRITE_FOCUS_MODES is signature|privileged on Wear OS 6 — pm grant refuses it, and
# Bedtime Mode therefore cannot be written by this app.
```

Watch installs go through the **watch-manager** agent (`Agents/watch-manager`), never adb
from a project session.

The notification listener is invisible and never reads a notification; it keeps a
process alive so changes made in the watch/phone system UI are noticed while the app is
closed, and it receives DND-change callbacks. Without the grant, changes are still
noticed whenever the app is open.

## Limits worth knowing

- **DND turned on from the phone's own UI is sticky.** Android will not let a
  normally-signed app clear a *manual* DND rule; both `setInterruptionFilter(ALL)` and a
  notification listener's `requestInterruptionFilter(ALL)` were tried and refused
  (verified on One UI 9 / Android 17). When that happens the app re-reads the device and
  puts the synced state back to the truth. **Toggling DND only from the watch works in
  both directions** (user-verified 2026-12-02) because the phone's DND is then the app's
  own rule, which it can clear.
- Samsung's Sleep mode (Modes and Routines, One UI 9) has no public API. The hidden
  content providers used by Tasker were blocked from One UI 8 onward, and modes are not
  exposed as app shortcuts. It is not read or triggered here; its DND side effect, if
  the mode enables DND, is seen as an ordinary DND change and synced.
- Sleep is the watch's Bedtime Mode and is **read-only** from the app (see above). The
  phone's Sleep row is disabled and shows the watch's state; Sleep's DND coupling and
  the phone grayscale still run when Bedtime Mode is toggled on the watch.
- The grayscale restore is unconditional: a color-correction change made while asleep is
  overwritten when Sleep ends. DND's restore can differ per device if their pre-sleep
  DND states differed; the last write wins, so one side's pre-sleep value is what both
  end with.
