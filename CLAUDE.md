# misc utilities

Personal utility scripts living under `/home/avil/git/misc/`. Each subdirectory is an independent utility.

## Utilities

| Directory | What it does |
|-----------|--------------|
| `wod_to_gcal/` | Populates Google Calendar "WOD" events with workout content from hypr-workouts.pages.dev; uploads HTML to Google Drive and attaches it |
| `google_calendar_thrusters/` | Manages a multi-week Thruster lifting program in Google Calendar: parses an events text file, generates ICS, imports to calendar, uploads per-event HTML to Drive, emails a progression plan |
| `email_cleanup/` | Gmail cleanup: classifies emails with Claude AI and applies labels via the Gmail API (OAuth, `token.json`) |
| `base44_to_elementor/` | Converts base44 page data to Elementor-compatible JSON for WordPress import |
| `keren_hish_calculations/` | Standalone calculation scripts (no external APIs) |
| `photos_to_epub/` | Turns photographs of a printed book into a right-to-left EPUB 3. `ocr_pages.py` (Google Drive OCR, cached per page), `detect_sections.py` (finds the printed section letters from the page images — Google OCR reads ב as ג and drops some, so the images are authoritative; needs **Pillow + numpy**, installed in the user site because system Python is externally managed), `assemble_book.py --sections sections.tsv --overrides overrides.tsv`, `build_epub.py` (three-level nav/NCX: parts → chapters → section letters), `apply_corrections.py`, `check_book.py`. Built for Agnon's תמול שלשום — see the `tmol-shilshom-epub` memory for paths and status. |
| `digital-book-screenshooting/` | **Kotar textbook → high-res PDF** (untracked in git). The Kotar viewer only *displays* 359×462 thumbnails per page, but its image service serves up to **`nStep=9` → 1405×1807**; per-page `gPageTokens` are harvested from the phone's Chrome over CDP (`scripts/harvest_tokens.py` — page k sits at document y = 10+472k, its token lives in `#BV_oPage_<k>`'s background-image), then `scripts/fetch_pages.py` downloads every page and `scripts/build_pdf_hires.py` / `build_light.py` (1200 px q70 + 4 split parts) build the PDFs with img2pdf (lossless JPEG passthrough). Built for "מסע אל העבר" (274 pages, nBookID 94775007). Pitfalls: CDP `Page.captureScreenshot` **clip** captures are broken on Chrome 157 (white/tiled — use full-viewport capture + rect crop); tokenless image requests return a placeholder. See the `kotar-book-pdf` memory. |
| `draft-emails/` | Writes and sends the customer-facing NovaLife HTML emails. `send_email.py` sends `text/plain` + `text/html` over either the Gmail API (`--via gmail`, least-privilege `gmail.send`, token in `token.pickle`) or msmtp (`--via smtp`), embeds `src="cid:..."` images from `assets/` inline so the logo survives blocked remote images, and auto-derives the plain-text part. `course_welcome.html` is the training-programme welcome mail; it must follow NovaLife's brand rules — see the `novalife-brand-rules` memory. **Emails must fit a phone screen without horizontal scrolling**: Gmail's reading view does not scroll the body, and an `@import` inside `<style>` makes Gmail drop the whole stylesheet. `setup_msmtp.py` manages `~/.msmtprc`, which holds **two** app-password accounts: `novalife` (default, sends as `info@novalife.co.il` using the app password of the mailbox `marina@novalife.co.il`, an alias it may send as — **working**) and `avi` (`avi.levi99@gmail.com` — **still needs its own app password**). Use `--via smtp` to send without OAuth's weekly expiry. `--account` picks the identity; the From defaults to that account's own address. See `~/.claude/CLAUDE.md` for the machine-wide version of this. |
| `outlook_to_gcal_sync/` | Outlook → Google Calendar sync (in progress / not yet implemented) |
| `healthconnect_to_gcal/` | Android app: reads Health Connect (sleep + exercise) and writes to Google Calendar via CalendarContract (no OAuth). One **Sync now** action runs website → SQLite workout DB → calendar → journal → watch snapshot, in that order. A 02:00 alarm pulls **all** dates/types from hypr-workouts into the DB (rows survive the site dropping a date); AlarmManager schedules syncs (exact once the user grants Alarms & reminders, otherwise inexact). **Phone UI (2026-11-17)**: home is three destinations — **Journal**, **Workouts**, **Records** — all in Jetpack Compose (Barlow). The journal is now one entry per workout: the AI plan **edited in place** (its sections/sets and the values typed there; the original workout text sits behind *show original*), the watch/strap data merged from Health Connect, and free comments stored in `journal.db`; a section result exists only on scored work (For Time/AMRAP), never on strength/accessory; a workout only earns an entry when an event on any calendar names it or values were logged into its AI workout, and a watch session merges only into the workout whose calendar window it overlaps — at most **one** session per entry, never a session the calendar does not account for, and a calendar event merges only when its title names a stored workout (an unrelated meeting at the same hour never does); watch-only sessions and sleep are their own entries; a night recorded by two sources (Samsung Health + Fitbit) is shown once, by source priority, and a later higher-priority copy replaces the stored night in place rather than adding a duplicate; a month grid marks workouts, watch data, sleep and notes. **Schedule session (2026-11-19)**: under the day heading, a workout from the database can be turned into a journal entry with no calendar event — an `hc_scheduled_sessions` preferences store marks date+type, `JournalFeed` includes it and uses its window as the entry's planned time, and the modal can also insert a Google Calendar event (calendar picker + one-hour time, remembered per install); scheduling alone never merges a watch session, only a calendar event does. Workouts is a week/month/day calendar over the DB (week default; changed in Settings) plus a **History** archive with every pulled workout by year/month and a CSV export; `workouts.db`/`records.db` are in Android backup. Records adds `records.db` with a lifts × 1RM/2RM/3RM table (detail accepts any RM) and benchmark histories; records are set from the workout's **journal entry** (never the workout page), each linked back to that entry, and **strength sets auto-record**: the best set at each 1–10RM is stored when it beats the standing record or is the lift's first — auto rows are revised/removed as the journal values change, and editing one by hand makes it manual (`records.db` v2 has an `origin` column). **AI workout** turns a workout into interactive sections/sets/metrics through a configurable provider — Claude, OpenAI, DeepSeek, Kimi, Gemini or a custom endpoint (Anthropic, OpenAI-compatible or native Gemini protocols; per-provider endpoint/model/key). DeepSeek uses `deepseek-flash` by default or `deepseek-v4-pro` (the old `deepseek-chat`/`deepseek-reasoner` aliases were retired 2026-07-24; V4 thinking is on by default). Plans+values live in `interactive.db`; every key is encrypted in the Android Keystore; only workout date/type/text are sent. Plans support multi-movement **rounds** (one round = several exercises: a 5-round snatch + squats + push-ups triplet is one round with three movements, not three exercises) and **check-only** work (`✓ Done`) for fixed intervals/holds such as a 40s/20s EMOM — no number to record. Prescribed reps/time pre-fill from the set's target (weight always stays open), time results are picked on a minutes/seconds wheel, and older circuits stored as separate exercises are regrouped when all share the same `Round N` labels. A capped for-time session is recorded with a **reached here** circle on every row: the marked row is the last one started (its reps stay editable for a partial set), rows past it grey out and leave the totals, and **with no mark the whole plan counts** once any value is entered — prefilled rows are not a reason to show "11 of 21". **Live workout (2026-11-19)**: from the AI plan's **Start live workout** card, a full-screen session runs the plan one set or movement at a time. It opens on a get-ready countdown (default 10 s, Settings → **Live workout**) and then shows the current set big, with weight/reps steppers (weight carries from the previous set of the same movement), the whole plan one **map** tap away, pause at any moment, and Previous to go back and fix a set. Strength sets run the stated interval ("every 1:30", E2MOM, "Min 1" labels) and a Done early rests out the window so the next set starts on the boundary; metcons run a cap, an AMRAP clock, or — for "4 x 5:00 with 1:00 rest" — a per-round countdown with a rest countdown, where a movement with a time metric (a 400m run) records its split on Done while the round clock continues; check-only work is one Done tap; an AMRAP loops until the cap with a live round count. Only one step is live at a time: swiping/Previous/Next moves the view without completing — past steps show the green completed circle, future ones a preview, none with a timer (the live clock keeps running while previewing, and pauses when viewing a past step); the live step has **Mark as complete** (green ↔ red Not completed, timer keeps running under a COMPLETED banner) and **Skip timer** — running out or skipping completes the step (green circle, white check, buttons grey out). When round work is done early the next line names the rest ("1:00 min rest"), and the rest screen has a **Skip rest** button that starts the next round immediately. The next-session preview shows "N rounds of …" plus the rest. Between sections there is a "next session" preview and Start; ending early keeps every value and writes the **reached here** boundary. It writes the same `interactive.db` results the editor does, so section times/rounds and auto-records land in the journal; sound/vibration and keep-screen-on are settings. **Settings** is a Compose hamburger drawer: Calendar, Sync & reliability, Workouts & watch, AI workout, Live workout, Diagnostics, About. **Journal views, entry actions, carousels & records (2026-11-19, v1.27)**: the journal calendar has an in-page Week/Month/Day switcher like Workouts (week default; the opening view is set in Settings → Workouts & watch next to the Workouts default); swiping left/right on the calendar steps a week (a month in month view) and on the entries area steps a day, and the Workouts calendar and day list swipe the same way; each workout card has a 3-dot/long-press menu with **Schedule journal entry** (same dialog); the Workouts-tab AI plan is now **view only** (can generate/regenerate, cannot edit values or start live — live runs only from a journal entry); records deep-link both ways with a back chip and a scroll-and-flash highlight. Everything uses `ui/SwipeCarousel` as a two-page carousel — the current page moves out while the neighbouring page moves in, both visible with a 12dp gap; the journal preloads the neighbouring day and the neighbouring month/week, and the live workout renders the previous/next step as pages too. Every journal card has a 3-dot menu at its top-right — also on long-press — with Create/Open AI workout, Start live workout (when a plan exists) and Delete entry; the entry screen also has Delete this entry at the bottom. Deletion hides the key in `hc_journal_hidden` and removes the app's own data — its schedule and the calendar event it created, the AI plan/values, a merged watch session, a legacy WOD row and the comment; scheduling the workout again restores it. **Wear OS companion** (`wear/`, same `applicationId` + signing key): workouts by date/type and the workout journal with comments, from a gzipped/chunked Data Layer snapshot cached on the watch. CI builds signed phone + wear APKs to GitHub Releases with self-update support (`app-release.apk`, `wear-release.apk`). **BridgeAthletic source (2026-11-20)**: Settings → Workouts & watch connects the official BridgeAthletic account (Keystore-encrypted login, `Authorization: JWT`), pulls the assigned workouts from its REST API — roster every sync, the 16 MB program template weekly, cached as rendered text — and stores them as type `bridgeathletic`; warm-up blocks are filtered out by request, and AI plans now carry the workout's weight guidance ("70% of 1RM", "16–32 kg") as a hint on the weight box. Journal stores raw data append-only; display filters hide covered WOD entries. See its `README.md`. **Superseded as the Android reference — see `child-supervision/CLAUDE.md`.** |
| `child-supervision/` | **Warden** — parental supervision: Android app (parent + child roles in one APK) on top of a self-hosted Node + Express + Prisma + PostgreSQL server at `child.nvlf.uk`. Live location, remote ringer/volume, listen-in audio. No audio is stored. Follows `~/git/NovaLife/novalife-unified-inbox` conventions, not `healthconnect_to_gcal`. APK is self-hosted from the server's `/downloads/`, not GitHub Releases. **Wear OS watch app** (`android/warden/wear`, shared `core/`): a standalone parent client — children list, live map, listen-in. Paired once from phone Settings → *Wear OS watch*; it must share the phone APK's `applicationId` and signing key or the Wearable Data Layer silently drops every message. Installed and verified on the Galaxy Watch Ultra — link, child list and live map; listening not yet exercised. See its `CLAUDE.md`. |
| `parking-reminder/` | **Its own repository** (`avilevi/parking-reminder`, private) since 2026-09-27, and the directory is ignored from here — commit app changes there, not here. Free replacement for Pango's paid **זזתי**: an Android accessibility service watches Pango's parking screen, and a geofence + `IN_VEHICLE` transition detect the car leaving while a session runs. Kotlin + Compose on the phone, plain Views on the Wear companion. Adb-driven test harness (`probe.sh`, `watch.sh`, `wear.sh`, `adbw.sh`), and `decompiled/` holds apktool/jadx output for Pango `com.unicell.pangoandroid`. **The movement trigger, the car-mismatch card, the watch face chip and the full-screen alert over the lock screen are all verified on the devices** (2026-09-27) — read the memory of record before changing how any of them are triggered. The alert's *End parking in Pango* button on a locked phone is the part still unproven end to end: Pango cannot be brought forward behind the keyguard, so it asks for the unlock first, and proving the rest needs a real paid session. **The parking photo** (2026-10-01): the same Bluetooth disconnect raises a full-screen "take a photo?" prompt, the camera writes into the app, and the photo shows on the home screen and on a second watch page with a chip and a one-time peek — verified on the phone, and on the watch through the phone's adb (everything but the swipe, which is the user's). It needs the **Full screen intents** special access — an appop that a reinstall can silently reset, and that gates the movement alert too. **The watch drives Pango** (2026-10-03, `8985f9f` + `adceca3` + `5b9466a`): the face is two screens plus a settings page, its chip activates/ends parking by waking the phone, typing the PIN on the keyguard through the accessibility service and clicking in Pango, and Pango's *questions* — which area, and the free/future "הפעילו לי חניה מ-08:00" — are detected by shape — only a screen that reads `unknown` can be a question, and on it any clickable that is not a known control — and relayed as buttons. Choosing the future option schedules a parking: an alarm arms it at the time, and both screens count down to it. A `sync` reads Pango's screen and puts both devices where it is — a running session's start comes from the card's own ticking timer, anchored on the instant that counter advances, not from the moment of the sync. Read the memory of record ([[pango-screens]], [[watch-command-flow]], [[scheduled-parking]]) before touching the detection. |
| `scanner-app/` | **Scanner** — a CamScanner replacement. Photograph a page, straighten it, enhance it, collect pages into a PDF. Hand-written scan engine (no OpenCV, no ML Kit, no network permission): multi-hypothesis document detection (threshold-walked regions, edge loops, enclosed areas, straight step profiles), DLT homography, illumination-normalising filters, and a hand-written PDF writer that embeds page JPEGs verbatim. Kotlin 2.4.20 + CameraX 1.6.2, `com.avilevi.scanner`. See its `CLAUDE.md`. |
| `wrist-terminal/` | **Its own repository** (`avilevi/wrist-terminal`, private) since 2026-09-28, and the directory is ignored from here — commit app changes there, not here. Answers Claude Code's decision points from a Wear OS watch, designed as **another terminal on the same tmux session** rather than a gate in front of one: no hooks, no permission-mode changes, nothing blocks waiting for a wrist. `controller/` scrapes the rendered pane for decision menus and for the working/finished lines Claude Code pins under the transcript, answers by `send-keys`, cuts the prompt off the end of `/context` so the watch can read what Claude said, and serves it over HTTP+SSE as a systemd user service; `android/` is the phone (holds the link, restarts it on boot, owns the output line-count setting) and the watch (decision list, detail and output screens — the output behind a **right-to-left swipe** or a chip that reads **Plan** on a plan approval — plus a notification per waiting question and per finished turn, each with its own channel). **Verified on the devices** end to end, including a reply typed on the watch keyboard, the swipe, and both notifications. **Not built**: multi-select questions; tapping the completion notification is untested. **Note**: the build machine cannot reach the watch at all — installs go machine → phone → watch, by SSH to the phone's Termux and adb from there. See the repo README. |
| `familylink-watch/` | **Its own repository** (private) since 2026-11-09, and the directory is ignored from here — commit app changes there, not here. A Wear OS remote for Google Family Link: view the child's device, **lock**, **unlock**, and add **bonus time**. Not part of Warden. `bridge/` is a FastAPI service at `familylink.nvlf.uk` -> `127.0.0.1:8092`; it drives Google's **unofficial** `kidsmanagement` endpoints through `familylink-bonustime`. The Google session is normally captured by the **FamilyLink Auth phone app** (`android/phone`), which opens Google sign-in in its own WebView and uploads the cookies; `ghcr.io/noiwid/familylink-auth:standalone` (Playwright + noVNC, loopback only) is the fallback (`COOKIE_SOURCE=service`). The phone app checks every 6 h and notifies when the session expires; the watch's *Login on phone* button raises the same notification over the Wearable Data Layer. **Both APKs share `applicationId` `com.avilevi.familylinkauth` and signing key** — the Data Layer silently drops messages otherwise. Pairing is a one-time six-digit code; control and auth tokens are separate scopes. The phone stores a **recovery key** (fetched while paired, shown under *Show recovery key*) that can re-pair it with no terminal and no watch; a paired watch can also display a code for the phone. **Unofficial API/ToS risk.** Family Link caps parents at two, so a third dedicated parent is impossible; this deployment uses the family's managing account by choice. `bridge-data/google_cookies.json` is a full Google session. See its `README.md` and `docs/SECURITY.md`. |
| `whatsapp-assistant/` | **Its own repository** (private) since 2026-11-17, and the directory is ignored from here — commit app changes there, not here. **WhatsApp Assistant** — schedule a WhatsApp message in an Android app and have a small self-hosted Node service send it at that time through one WhatsApp linked device (Baileys `7.0.0-rc13`). Server: Express + Prisma + **SQLite** in `server/`, loopback `127.0.0.1:8093`, public `assistant.nvlf.uk`; a five-second tick claims due rows and retries with backoff, holding messages while the socket is down. **Baileys is unofficial — Meta bans numbers for automated sending; use a dedicated number, never a personal one.** Pairing is a one-time code (QR fallback) shown in the app; **the QR path is the one verified end to end (2026-11-13: linked a dedicated number, two real sends, app v1.4 shows them Sent)**. The Android app (Compose, `com.avilevi.whatsappassistant`) has upcoming/history lists, compose with contact picker, cancel/send-now, pairing and self-update. Text only; inbound messages are ignored. `./test.sh` runs 41 server tests + Android JVM tests; `scripts/setup-tunnel.sh` needs sudo. |
| `Agents/watch-manager/` | **The Wear OS watch manager** — the agent and CLI that own every watch install for the five watch projects above (parking-reminder, wrist-terminal, Warden, FamilyLink Watch, HC Sync). `watchctl status` inventories what is on the watch; `watchctl pending` lists builds waiting for the watch to be reachable; `watchctl install --all-pending --yes` installs after confirmation. It resolves the adb routes (direct, or ssh to the phone's Termux and adb from there), records the installed version/commit per app, and explains what changed. See `Agents/watch-manager/README.md`. **Every other session delegates watch installation to this agent instead of running adb.** **Verified on the Galaxy Watch Ultra 2026-11-18: pairing, baseline scan, and an HC Sync 1.75 install with read-back; the screen-timeout leftover was restored to 60 s.** |
| `personal-assistant/` | **Its own repository** (`avilevi/personal-assistant`, private) since 2026-11-20, and the directory is ignored from here — commit changes there, not here. **Restaurant tables across Ontopo and Tabit**: `booker/` is the HTTP engine and `agent/` is the booking agent built on it, so the engine keeps the payloads and the agent keeps the judgement. Both providers are driven entirely over HTTP for search, booking *and* cancellation, verified against real reservations that were then cancelled; `booker/browser.py` is a fallback nothing depends on. **`RESERVATIONS.md` is the reference — read it before touching either provider.** Most failures answer HTTP 200: an Ontopo date with dashes returns a stub with no areas, a Tabit save without `send_notification` stores nothing, Tabit `validate` is true for a reservation that will never exist, Tabit `state` never changes on cancellation (`archived` is the flag), and an Ontopo cancel reports failure as 200 with `statusCode:400` in the body. Tabit has no read-only availability call — each search creates a ~5-minute hold. `agent/bookingctl` resolves a venue, books, reads back and cancels, keeps a ledger so a booking survives without the SMS, and refuses `book`/`cancel` without `--yes`. The agent is still registered with Claude Code by symlink from `~/.claude/agents/booking-agent.md`. 31 offline tests across the two layers. |

## Wear OS watches — installs go through the watch-manager agent

Every wearable app built in this repo is installed by the **watch-manager**
agent (`Agents/watch-manager/`, registered in `~/.claude/agents/`), never by
adb from a project session. It owns the routes to the watch, the pending queue
for installs that had to wait for the watch, and the record of what is actually
installed. Start with `Agents/watch-manager/watchctl status`; delegate installs
by invoking the agent. Do not use `wear.sh install`, a project `install.sh`, or
raw `adb install` for a watch APK — those bypass the queue and leave the state
wrong. `wear.sh` remains useful for `open`, `shot` and `log` after the agent has
established the route.

## Google Calendar / Drive API — how it works

All Google Calendar (and Drive) utilities in this repo use the same OAuth 2.0 pattern. Use this as the template when building new ones.

### Packages

```
google-api-python-client>=2.0
google-auth>=2.0
google-auth-oauthlib>=1.0
```

### Credentials file

`client_secret.json` — OAuth 2.0 Desktop app credential downloaded from Google Cloud Console.

- Project: console.cloud.google.com
- APIs to enable: Google Calendar API, Google Drive API (if needed)
- Credential type: **OAuth client ID → Desktop app**
- Download JSON → save as `client_secret.json` in the script directory

The authoritative `client_secret.json` lives in `google_calendar_thrusters/`. Other utilities that share the same GCP project copy it from there.

### Token caching

`token.pickle` — cached OAuth token, auto-created after first interactive auth. Excluded from git.

### Auth pattern (copy-paste this)

```python
import pickle
from pathlib import Path
from google.auth.transport.requests import Request
from google_auth_oauthlib.flow import InstalledAppFlow
from googleapiclient.discovery import build

SCOPES = ['https://www.googleapis.com/auth/calendar']
SCRIPT_DIR = Path(__file__).parent
DEFAULT_CREDENTIALS = SCRIPT_DIR / 'client_secret.json'
DEFAULT_TOKEN = SCRIPT_DIR / 'token.pickle'

def get_credentials(credentials_path=DEFAULT_CREDENTIALS, token_path=DEFAULT_TOKEN):
    creds = None
    if Path(token_path).exists():
        with open(token_path, 'rb') as f:
            creds = pickle.load(f)
    if not creds or not creds.valid:
        if creds and creds.expired and creds.refresh_token:
            try:
                creds.refresh(Request())
            except Exception:
                Path(token_path).unlink(missing_ok=True)
                creds = None
        if not creds or not creds.valid:
            flow = InstalledAppFlow.from_client_secrets_file(
                str(credentials_path), SCOPES,
                redirect_uri='urn:ietf:wg:oauth:2.0:oob',  # copy-paste flow, no browser redirect
            )
            auth_url, _ = flow.authorization_url(prompt='consent')
            print('Open this URL:\n', auth_url)
            code = input('Paste the authorization code: ').strip()
            flow.fetch_token(code=code)
            creds = flow.credentials
        with open(token_path, 'wb') as f:
            pickle.dump(creds, f)
    return creds

# Build service clients
creds = get_credentials()
cal_service   = build('calendar', 'v3', credentials=creds)
drive_service = build('drive',    'v3', credentials=creds)
```

### Common scopes

| Scope | Use |
|-------|-----|
| `https://www.googleapis.com/auth/calendar` | Full read/write on all calendars |
| `https://www.googleapis.com/auth/calendar.readonly` | Read-only |
| `https://www.googleapis.com/auth/drive.file` | Create/update files this app created |
| `https://www.googleapis.com/auth/drive` | Full Drive access |

### Key API calls

```python
# List calendars, find by name
calendars = cal_service.calendarList().list().execute()['items']
cal_id = next(c['id'] for c in calendars if c['summary'].lower() == 'sports')

# Query events
events = cal_service.events().list(
    calendarId=cal_id,
    timeMin=..., timeMax=...,
    q='search term',
    singleEvents=True, orderBy='startTime',
).execute()['items']

# Create event
cal_service.events().insert(calendarId=cal_id, body={...}, supportsAttachments=True).execute()

# Update event
cal_service.events().update(calendarId=cal_id, eventId=event['id'], body=event, supportsAttachments=True).execute()

# Upload file to Drive (in-memory)
from googleapiclient.http import MediaInMemoryUpload
media = MediaInMemoryUpload(content.encode('utf-8'), mimetype='text/html')
file = drive_service.files().create(
    body={'name': 'file.html', 'parents': [folder_id], 'mimeType': 'text/html'},
    media_body=media, fields='id,webViewLink',
).execute()

# Attach Drive file to calendar event
event['attachments'] = [{'fileUrl': file['webViewLink'], 'mimeType': 'text/html', 'title': 'file.html'}]
```

### First-run auth flow

The `redirect_uri='urn:ietf:wg:oauth:2.0:oob'` means no local HTTP server is needed. The script prints a URL → user opens it in a browser → Google shows a code → user pastes it back. On a headless server this is the right approach.
