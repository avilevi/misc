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
| `draft-emails/` | Writes and sends the customer-facing NovaLife HTML emails. `send_email.py` sends `text/plain` + `text/html` over either the Gmail API (`--via gmail`, least-privilege `gmail.send`, token in `token.pickle`) or msmtp (`--via smtp`), embeds `src="cid:..."` images from `assets/` inline so the logo survives blocked remote images, and auto-derives the plain-text part. `course_welcome.html` is the training-programme welcome mail; it must follow NovaLife's brand rules — see the `novalife-brand-rules` memory. **Emails must fit a phone screen without horizontal scrolling**: Gmail's reading view does not scroll the body, and an `@import` inside `<style>` makes Gmail drop the whole stylesheet. `setup_msmtp.py` manages `~/.msmtprc`, which holds **two** app-password accounts: `novalife` (default, sends as `info@novalife.co.il` using the app password of the mailbox `marina@novalife.co.il`, an alias it may send as — **working**) and `avi` (`avi.levi99@gmail.com` — **still needs its own app password**). Use `--via smtp` to send without OAuth's weekly expiry. `--account` picks the identity; the From defaults to that account's own address. See `~/.claude/CLAUDE.md` for the machine-wide version of this. |
| `outlook_to_gcal_sync/` | Outlook → Google Calendar sync (in progress / not yet implemented) |
| `healthconnect_to_gcal/` | Android app: reads Health Connect (sleep + exercise) and writes to Google Calendar via CalendarContract (no OAuth). CI builds signed APK, publishes to GitHub Releases with self-update support. Journal stores raw data append-only; merges query Calendar Provider directly; display filters hide covered WOD entries. **Superseded as the Android reference — see `child-supervision/CLAUDE.md`.** |
| `child-supervision/` | **Warden** — parental supervision: Android app (parent + child roles in one APK) on top of a self-hosted Node + Express + Prisma + PostgreSQL server at `child.nvlf.uk`. Live location, remote ringer/volume, listen-in audio. No audio is stored. Follows `~/git/NovaLife/novalife-unified-inbox` conventions, not `healthconnect_to_gcal`. APK is self-hosted from the server's `/downloads/`, not GitHub Releases. **Wear OS watch app** (`android/warden/wear`, shared `core/`): a standalone parent client — children list, live map, listen-in. Paired once from phone Settings → *Wear OS watch*; it must share the phone APK's `applicationId` and signing key or the Wearable Data Layer silently drops every message. Installed and verified on the Galaxy Watch Ultra — link, child list and live map; listening not yet exercised. See its `CLAUDE.md`. |
| `parking-reminder/` | **Its own repository** (`avilevi/parking-reminder`, private) since 2026-09-27, and the directory is ignored from here — commit app changes there, not here. Free replacement for Pango's paid **זזתי**: an Android accessibility service watches Pango's parking screen, and a geofence + `IN_VEHICLE` transition detect the car leaving while a session runs. Kotlin + Compose on the phone, plain Views on the Wear companion. Adb-driven test harness (`probe.sh`, `watch.sh`, `wear.sh`, `adbw.sh`), and `decompiled/` holds apktool/jadx output for Pango `com.unicell.pangoandroid`. **The movement trigger, the car-mismatch card, the watch face chip and the full-screen alert over the lock screen are all verified on the devices** (2026-09-27) — read the memory of record before changing how any of them are triggered. The alert's *End parking in Pango* button on a locked phone is the part still unproven end to end: Pango cannot be brought forward behind the keyguard, so it asks for the unlock first, and proving the rest needs a real paid session. **The parking photo** (2026-10-01): the same Bluetooth disconnect raises a full-screen "take a photo?" prompt, the camera writes into the app, and the photo shows on the home screen and on a second watch page with a chip and a one-time peek — verified on the phone, and on the watch through the phone's adb (everything but the swipe, which is the user's). It needs the **Full screen intents** special access — an appop that a reinstall can silently reset, and that gates the movement alert too. **The watch drives Pango** (2026-10-03, `8985f9f` + `adceca3` + `5b9466a`): the face is two screens plus a settings page, its chip activates/ends parking by waking the phone, typing the PIN on the keyguard through the accessibility service and clicking in Pango, and Pango's *questions* — which area, and the free/future "הפעילו לי חניה מ-08:00" — are detected by shape — only a screen that reads `unknown` can be a question, and on it any clickable that is not a known control — and relayed as buttons. Choosing the future option schedules a parking: an alarm arms it at the time, and both screens count down to it. A `sync` reads Pango's screen and puts both devices where it is — a running session's start comes from the card's own ticking timer, anchored on the instant that counter advances, not from the moment of the sync. Read the memory of record ([[pango-screens]], [[watch-command-flow]], [[scheduled-parking]]) before touching the detection. |
| `scanner-app/` | **Scanner** — a CamScanner replacement. Photograph a page, straighten it, enhance it, collect pages into a PDF. Hand-written scan engine (no OpenCV, no ML Kit, no network permission): multi-hypothesis document detection (threshold-walked regions, edge loops, enclosed areas, straight step profiles), DLT homography, illumination-normalising filters, and a hand-written PDF writer that embeds page JPEGs verbatim. Kotlin 2.4.20 + CameraX 1.6.2, `com.avilevi.scanner`. See its `CLAUDE.md`. |
| `wrist-terminal/` | **Its own repository** (`avilevi/wrist-terminal`, private) since 2026-09-28, and the directory is ignored from here — commit app changes there, not here. Answers Claude Code's decision points from a Wear OS watch, designed as **another terminal on the same tmux session** rather than a gate in front of one: no hooks, no permission-mode changes, nothing blocks waiting for a wrist. `controller/` scrapes the rendered pane for decision menus and for the working/finished lines Claude Code pins under the transcript, answers by `send-keys`, cuts the prompt off the end of `/context` so the watch can read what Claude said, and serves it over HTTP+SSE as a systemd user service; `android/` is the phone (holds the link, restarts it on boot, owns the output line-count setting) and the watch (decision list, detail and output screens — the output behind a **right-to-left swipe** or a chip that reads **Plan** on a plan approval — plus a notification per waiting question and per finished turn, each with its own channel). **Verified on the devices** end to end, including a reply typed on the watch keyboard, the swipe, and both notifications. **Not built**: multi-select questions; tapping the completion notification is untested. **Note**: the build machine cannot reach the watch at all — installs go machine → phone → watch, by SSH to the phone's Termux and adb from there. See the repo README. |
| `familylink-watch/` | **Its own repository** (private) since 2026-11-09, and the directory is ignored from here — commit app changes there, not here. A Wear OS remote for Google Family Link: view the child's device, **lock**, **unlock**, and add **bonus time**. Not part of Warden. `bridge/` is a FastAPI service at `familylink.nvlf.uk` -> `127.0.0.1:8092`; it drives Google's **unofficial** `kidsmanagement` endpoints through `familylink-bonustime`. The Google session is normally captured by the **FamilyLink Auth phone app** (`android/phone`), which opens Google sign-in in its own WebView and uploads the cookies; `ghcr.io/noiwid/familylink-auth:standalone` (Playwright + noVNC, loopback only) is the fallback (`COOKIE_SOURCE=service`). The phone app checks every 6 h and notifies when the session expires; the watch's *Login on phone* button raises the same notification over the Wearable Data Layer. **Both APKs share `applicationId` `com.avilevi.familylinkauth` and signing key** — the Data Layer silently drops messages otherwise. Pairing is a one-time six-digit code; control and auth tokens are separate scopes. The phone stores a **recovery key** (fetched while paired, shown under *Show recovery key*) that can re-pair it with no terminal and no watch; a paired watch can also display a code for the phone. **Unofficial API/ToS risk.** Family Link caps parents at two, so a third dedicated parent is impossible; this deployment uses the family's managing account by choice. `bridge-data/google_cookies.json` is a full Google session. See its `README.md` and `docs/SECURITY.md`. |
| `whatsapp-assistant/` | **Its own repository** (private) since 2026-11-17, and the directory is ignored from here — commit app changes there, not here. **WhatsApp Assistant** — schedule a WhatsApp message in an Android app and have a small self-hosted Node service send it at that time through one WhatsApp linked device (Baileys `7.0.0-rc13`). Server: Express + Prisma + **SQLite** in `server/`, loopback `127.0.0.1:8093`, public `assistant.nvlf.uk`; a five-second tick claims due rows and retries with backoff, holding messages while the socket is down. **Baileys is unofficial — Meta bans numbers for automated sending; use a dedicated number, never a personal one.** Pairing is a one-time code (QR fallback) shown in the app; **the QR path is the one verified end to end (2026-11-13: linked a dedicated number, two real sends, app v1.4 shows them Sent)**. The Android app (Compose, `com.avilevi.whatsappassistant`) has upcoming/history lists, compose with contact picker, cancel/send-now, pairing and self-update. Text only; inbound messages are ignored. `./test.sh` runs 41 server tests + Android JVM tests; `scripts/setup-tunnel.sh` needs sudo. |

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
