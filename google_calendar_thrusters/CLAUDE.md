# CLAUDE.md

This file provides guidance to Claude Code (claude.ai/code) when working with code in this repository.

## Commands

### Spreadsheet-driven workflow (primary)

```bash
# Create/regenerate the master spreadsheet
python3 gcal_thruster.py --create-spreadsheet

# Generate ICS from spreadsheet
python3 gcal_thruster.py --spreadsheet-id <ID>

# Delete old events and import new ones (skip Drive upload)
python3 gcal_thruster.py --spreadsheet-id <ID> --delete thruster_program.ics --import-events --from-date <YYYY-MM-DD> --no-drive

# Full workflow with Drive upload
python3 gcal_thruster.py --spreadsheet-id <ID> --delete thruster_program.ics --import-events --from-date <YYYY-MM-DD>

# Send progression email
python3 gcal_thruster.py --spreadsheet-id <ID> --email [address]
```

### Legacy text-file workflow

```bash
python3 gcal_thruster.py thruster_events.txt
python3 gcal_thruster.py thruster_events.txt --import-events
python3 gcal_thruster.py thruster_events.txt --delete thruster_program.ics --import-events --email
```

Install dependencies:
```bash
pip install --break-system-packages google-api-python-client google-auth-httplib2 google-auth-oauthlib
```

## Architecture

### `gcal_thruster.py` — Main CLI + Google Calendar/Drive operations
- Auth, ICS generation, calendar import/delete, email, HTML generation for Drive
- New flags: `--create-spreadsheet`, `--spreadsheet-id SHEET_ID`

### `spreadsheet_manager.py` — Google Sheets logic
- Exercise definitions, workout type mappings, schedule generation
- `create_program_spreadsheet()` — builds Config + Program sheets with formulas, formatting
- `read_spreadsheet_events()` — reads workout data from spreadsheet into event dicts
- `export_events_file()` — regenerates `thruster_events.txt` from current schedule/config

### Spreadsheet structure
- **Config sheet**: exercise base weights (col B), increment kg (col C), frequency weeks (col D)
- **Program sheet**: each row = workout session. Col A=date (user fills), B=day (auto), C=type (auto: Tue=Core, Thu=Power, Sat=Full), D=status (dropdown: Training/Off/Deload), F-N=exercise weights (formulas)
- Row 4 seeds counter columns — change Config base weight to change first row weight
- Spreadsheet ID: `18V6e-O1fqj93yJMQqfXOlfee0lk8o4ugOiZ8bDja1Oc`
- GCP project: `avis-project-461608`

### Schedule
- Phase 2 rotation: Tue=Core, Thu=Power, Sat=Full
- Week 5 (Jul 14-18): Training (was deload, now regular)
- Aug 14-24: Off (vacation)
- Aug 25 - Sep 3: Deload
- Sep 5 onwards: Regular training resumed
- All weights 1kg/2wk progression from Config base values

## Key details
- Default calendar: `Sports`; default email: `avi.levi99@gmail.com`
- `client_secret.json` and `token.pickle` are gitignored
- Google Sheets API must be enabled in GCP project
- Packages install with `--break-system-packages` on this system
- Plate breakdowns added via `_augment_description_plates()` during import — direct `cal.events().insert()` bypasses this
