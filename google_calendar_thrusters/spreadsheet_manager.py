#!/usr/bin/env python3
"""
spreadsheet_manager.py - Google Sheets integration for the Thruster program.

Provides functions to:
  - Create and populate the master spreadsheet (Config + Program sheets)
  - Read workout data from the spreadsheet into event dicts
  - Generate the schedule with training/off/deload status

Uses the googleapiclient Sheets API v4.
"""

from datetime import date, timedelta
from collections import OrderedDict

# ── Constants ─────────────────────────────────────────────────────────────────

SHEET_TITLE = "Thruster Program Master"
PROGRAM_SHEET = "Program"
CONFIG_SHEET = "Config"

# Column indices (0-based) in the Program sheet
COL_DATE = 0          # A
COL_DAY = 1           # B
COL_TYPE = 2          # C
COL_STATUS = 3        # D
COL_DELOAD_REC = 4    # E
# Exercise weight columns 5-13 (F-N)
# Exercise counter columns 14-22 (O-W) — hidden

# Exercise definitions in display order
EXERCISES = OrderedDict([
    ("Thruster", {
        "weight_col": 5, "counter_col": 14, "config_row": 2,
        "types": ["Core", "Full"],
        "base_kg": 51, "increment": 1, "freq_weeks": 2, "sess_per_wk": 2,
        "sets_reps": "5x4",
    }),
    ("Bench Press", {
        "weight_col": 6, "counter_col": 15, "config_row": 3,
        "types": ["Core", "Full"],
        "base_kg": 62, "increment": 1, "freq_weeks": 2, "sess_per_wk": 2,
        "sets_reps": "3x8",
    }),
    ("Hang Power Clean", {
        "weight_col": 7, "counter_col": 16, "config_row": 4,
        "types": ["Power"],
        "base_kg": 54.5, "increment": 1, "freq_weeks": 2, "sess_per_wk": 1,
        "sets_reps": "5x3",
    }),
    ("Front Squat", {
        "weight_col": 8, "counter_col": 17, "config_row": 5,
        "types": ["Power"],
        "base_kg": 76, "increment": 1, "freq_weeks": 2, "sess_per_wk": 1,
        "sets_reps": "4x4",
    }),
    ("Romanian Deadlift", {
        "weight_col": 9, "counter_col": 18, "config_row": 6,
        "types": ["Power"],
        "base_kg": 77, "increment": 1, "freq_weeks": 2, "sess_per_wk": 1,
        "sets_reps": "3x8",
    }),
    ("Overhead Press", {
        "weight_col": 10, "counter_col": 19, "config_row": 7,
        "types": ["Power"],
        "base_kg": 47, "increment": 1, "freq_weeks": 2, "sess_per_wk": 1,
        "sets_reps": "3x6",
    }),
    ("Overhead Squat", {
        "weight_col": 11, "counter_col": 20, "config_row": 8,
        "types": ["Full"],
        "base_kg": 44, "increment": 1, "freq_weeks": 2, "sess_per_wk": 1,
        "sets_reps": "4x5",
    }),
    ("Barbell Row", {
        "weight_col": 12, "counter_col": 21, "config_row": 9,
        "types": ["Full"],
        "base_kg": 56, "increment": 1, "freq_weeks": 2, "sess_per_wk": 1,
        "sets_reps": "4x6",
    }),
    ("Barbell Curl", {
        "weight_col": 13, "counter_col": 22, "config_row": 10,
        "types": ["Full"],
        "base_kg": 29.5, "increment": 1, "freq_weeks": 2, "sess_per_wk": 1,
        "sets_reps": "3x10",
    }),
])

WORKOUT_EXERCISES = {
    "Core":  ["Thruster", "Bench Press"],
    "Power": ["Hang Power Clean", "Front Squat", "Romanian Deadlift", "Overhead Press"],
    "Full":  ["Thruster", "Overhead Squat", "Bench Press", "Barbell Row", "Barbell Curl"],
}

DELOAD_PCT = 0.75
DELOAD_REC_WEEKS = 5
DATA_START_ROW = 5          # 1-indexed row where data begins
COUNTER_INIT_ROW = 4        # 1-indexed hidden row with zero counters
HEADER_ROW = 1              # 1-indexed header row
INCREMENT_ROW = 2           # 1-indexed increment row
FREQUENCY_ROW = 3           # 1-indexed frequency row
CONFIG_DELOAD_ROW = 12      # 1-indexed row in Config sheet for deload %

# Phase 2 schedule
PHASE2_START = date(2026, 6, 18)   # Thursday, Week 1 Power
SPREADSHEET_START = date(2026, 7, 18)  # today
VACATION_START = date(2026, 8, 14)
VACATION_END = date(2026, 8, 24)    # last day of vacation
DELOAD_START = date(2026, 8, 25)    # first deload after vacation
DELOAD_END = date(2026, 9, 3)       # last deload session (Thu)
RESUME_DATE = date(2026, 9, 5)      # first regular session back (Sat)
PROGRAM_END = date(2027, 12, 31)

# Rotation: Tue=Core, Thu=Power, Sat=Full
# Phase 2 starts Thu Jun 18 with Power (no Core in Week 1)
WORKOUT_DAYS = {1: "Core", 3: "Power", 5: "Full"}  # weekday→type


# ── Column helpers ───────────────────────────────────────────────────────────

def _col_letter(idx):
    """Convert 0-based column index to letter(s): 0→A, 25→Z, 26→AA, etc."""
    result = ""
    n = idx
    while n >= 0:
        result = chr(ord('A') + (n % 26)) + result
        n = n // 26 - 1
    return result


def _col_range(start, end):
    """Return A1 notation for a range: _col_range(5,13)→'F:N'"""
    return f"{_col_letter(start)}:{_col_letter(end)}"


def _a1(row, col):
    """Return A1 notation for a cell: (5,0)→'A5'"""
    return f"{_col_letter(col)}{row}"


# ── Schedule generation ──────────────────────────────────────────────────────

def _determine_status(d):
    """Determine the Status for a given workout date."""
    if d < date(2026, 7, 14):
        return "Training"  # past Phase 2 weeks
    if VACATION_START <= d <= VACATION_END:
        return "Off"
    if DELOAD_START <= d <= DELOAD_END:
        return "Deload"
    if d < date(2026, 7, 14):
        return "Training"
    return "Training"


# Warm-up templates per workout type
WARMUP_CORE = [
    "Hip circles + leg swings",
    "Ankle mobility (knee-to-wall)",
    "PVC/band shoulder dislocates",
    "Air squats x10",
    "Empty bar thruster x5",
    "Empty bar bench press x5",
]

WARMUP_POWER = [
    "Hip circles + leg swings",
    "Ankle mobility (knee-to-wall)",
    "PVC/band shoulder dislocates",
    "Wrist circles + wrist stretches x10",
    "Air squats x10",
    "Empty bar hang power clean x5",
    "Empty bar overhead press x5",
]

WARMUP_FULL = [
    "Hip circles + leg swings",
    "Ankle mobility (knee-to-wall)",
    "PVC/band shoulder dislocates",
    "Wrist circles + wrist stretches x10",
    "Air squats x10",
    "Empty bar thruster x5",
    "Empty bar overhead squat x5",
]

WARMUPS = {"Core": WARMUP_CORE, "Power": WARMUP_POWER, "Full": WARMUP_FULL}


def generate_schedule(from_date=None, through_date=None):
    """
    Generate list of (date_str, weekday, type, status) for all workout sessions
    from from_date through through_date.
    """
    start = from_date or SPREADSHEET_START
    end = through_date or PROGRAM_END

    entries = []
    d = start
    while d <= end:
        wd = d.weekday()  # 0=Mon, 1=Tue, ..., 6=Sun
        if wd in WORKOUT_DAYS:
            workout_type = WORKOUT_DAYS[wd]
            status = _determine_status(d)
            entries.append((d.isoformat(), d.strftime("%a"), workout_type, status))
        d += timedelta(days=1)
    return entries


# ── Formula builders ──────────────────────────────────────────────────────────

def _make_counter_formula(col_letter, row, exercise):
    """
    Build a counter formula for a given exercise at a given row.
    Counter increments if Status="Training" AND this row's Type includes this exercise.
    """
    ex_types = exercise["types"]
    type_checks = ", ".join(f'C{row}="{t}"' for t in ex_types)
    type_condition = f"OR({type_checks})" if len(ex_types) > 1 else f'C{row}="{ex_types[0]}"'
    return f'=IF(AND(D{row}="Training"; {type_condition}); {col_letter}{row-1}+1; {col_letter}{row-1})'


def _make_weight_formula(col_letter, counter_col_letter, row, exercise):
    """
    Build a weight formula for a given exercise at a given row.
    References Config sheet for base/increment/frequency and the counter column.
    """
    config_row = exercise["config_row"]
    freq_sessions = exercise["freq_weeks"] * exercise["sess_per_wk"]

    # References to Config sheet
    base_ref = f"Config!B{config_row}"
    inc_ref = f"Config!C{config_row}"
    deload_ref = f"Config!B{CONFIG_DELOAD_ROW}"

    # The counter value from the PREVIOUS row (not current row)
    prev_counter = f"{counter_col_letter}{row-1}"

    # Working weight: base + inc * FLOOR(prev_counter / freq_sessions)
    working = f"{base_ref}+{inc_ref}*FLOOR({prev_counter}/{freq_sessions}; 1)"
    deload_weight = f"MROUND(({working})*{deload_ref}; 0.5)"
    normal_weight = f"MROUND({working}; 0.5)"

    # Type guard
    ex_types = exercise["types"]
    if len(ex_types) > 1:
        type_checks = "; ".join(f'C{row}<>"{t}"' for t in ex_types)
        type_blank = f"AND({type_checks})"
    else:
        type_blank = f'C{row}<>"{ex_types[0]}"'

    return (
        f'=IF(OR(D{row}="Off"; {type_blank}); ""; '
        f'IF(D{row}="Deload"; {deload_weight}; {normal_weight}))'
    )


def _make_deload_rec_formula(row):
    """Build deload recommendation formula for a given row."""
    # Count Training rows (non-Off) up to this point. Every 15th training row
    # (5 weeks × 3 sessions) suggests a deload.
    return (
        f'=IF(D{row}="Off"; ""; '
        f'IF(MOD(COUNTIF(D$5:D{row}; "Training"); 15)=0; '
        f'"⚠ DELOAD"; ""))'
    )


# ── Spreadsheet creation ─────────────────────────────────────────────────────

def _build_config_data():
    """Return the Config sheet data as a 2D list."""
    rows = [
        ["Exercise", "Base (kg)", "Increment (kg)", "Freq (wks)",
         "Sess/wk", "Sets×Reps"],
    ]
    for name, ex in EXERCISES.items():
        rows.append([
            name, ex["base_kg"], ex["increment"], ex["freq_weeks"],
            ex["sess_per_wk"], ex["sets_reps"],
        ])
    # Empty row, then deload settings
    rows.append([])
    rows.append(["Deload %", DELOAD_PCT, "", "", "", ""])
    rows.append(["Deload Rec (wks)", DELOAD_REC_WEEKS, "", "", "", ""])
    return rows


def _build_program_data(schedule_entries):
    """
    Build the Program sheet data as a 2D list with formulas.
    Returns (all_rows, num_data_rows) where all_rows includes headers,
    increment row, frequency row, counter init row, and all data rows.
    """
    total_rows = len(schedule_entries)

    # Row 1: Headers
    headers = ["Date", "Day", "Type", "Status", "Deload Rec?"]
    for name in EXERCISES:
        headers.append(name)
    for name in EXERCISES:
        headers.append(f"{name} Ct")

    # Row 2: Increments (editable by user)
    inc_row = ["", "", "", "", ""]
    for name, ex in EXERCISES.items():
        inc_row.append(ex["increment"])
    for _ in EXERCISES:
        inc_row.append("")  # counter columns blank

    # Row 3: Frequencies (editable by user)
    freq_row = ["", "", "", "", ""]
    for name, ex in EXERCISES.items():
        freq_row.append(ex["freq_weeks"])
    for _ in EXERCISES:
        freq_row.append("")

    # Row 4: Counter initialization — all zeros so the first data row uses
    # the Config base weights directly. Progression starts from row 1.
    counter_init = [""] * 5                     # A-E (Date, Day, Type, Status, DeloadRec)
    for _ in EXERCISES:
        counter_init.append("")                 # F-N (exercise weight columns, blank in init)
    for _ in EXERCISES:
        counter_init.append(0)                  # O-W (exercise counter columns, seeded to 0)

    all_rows = [headers, inc_row, freq_row, counter_init]

    # Data rows (starting at row 5)
    for i, (date_str, day_str, wtype, status) in enumerate(schedule_entries):
        row_num = DATA_START_ROW + i
        row = [f"'{date_str}", "", "", status, ""]  # Day and Type are formulas below

        for name, ex in EXERCISES.items():
            counter_col = _col_letter(ex["counter_col"])
            weight_formula = _make_weight_formula(
                _col_letter(ex["weight_col"]), counter_col, row_num, ex
            )
            row.append(weight_formula)

        for name, ex in EXERCISES.items():
            counter_col = _col_letter(ex["counter_col"])
            counter_formula = _make_counter_formula(counter_col, row_num, ex)
            row.append(counter_formula)

        # Insert Day, Type, and DeloadRec as formulas (overwrite above)
        row[COL_DAY] = f'=TEXT(A{row_num}; "ddd")'
        row[COL_TYPE] = f'=IF(B{row_num}="Tue";"Core";IF(B{row_num}="Thu";"Power";IF(B{row_num}="Sat";"Full";"")))'
        row[COL_DELOAD_REC] = _make_deload_rec_formula(row_num)

        all_rows.append(row)

    return all_rows


def create_program_spreadsheet(sheets_service):
    """
    Create and fully populate the Thruster Program Master spreadsheet.

    Returns the spreadsheet ID.
    """
    from googleapiclient.errors import HttpError

    # 1. Create the spreadsheet
    spreadsheet = sheets_service.spreadsheets().create(
        body={"properties": {"title": SHEET_TITLE}}
    ).execute()
    spreadsheet_id = spreadsheet["spreadsheetId"]
    sheet_id_program = spreadsheet["sheets"][0]["properties"]["sheetId"]

    # 2. Rename default sheet to "Program"
    sheets_service.spreadsheets().batchUpdate(
        spreadsheetId=spreadsheet_id,
        body={"requests": [{
            "updateSheetProperties": {
                "properties": {"sheetId": sheet_id_program, "title": PROGRAM_SHEET},
                "fields": "title",
            }
        }]}
    ).execute()

    # 3. Create Config sheet
    result = sheets_service.spreadsheets().batchUpdate(
        spreadsheetId=spreadsheet_id,
        body={"requests": [{
            "addSheet": {"properties": {"title": CONFIG_SHEET}}
        }]}
    ).execute()
    sheet_id_config = result["replies"][0]["addSheet"]["properties"]["sheetId"]

    # 4. Populate Config sheet
    config_data = _build_config_data()
    sheets_service.spreadsheets().values().update(
        spreadsheetId=spreadsheet_id,
        range=f"{CONFIG_SHEET}!A1",
        valueInputOption="USER_ENTERED",
        body={"values": config_data},
    ).execute()

    # 5. Generate schedule and build Program sheet data
    schedule = generate_schedule()
    program_data = _build_program_data(schedule)

    # 6. Populate Program sheet
    sheets_service.spreadsheets().values().update(
        spreadsheetId=spreadsheet_id,
        range=f"{PROGRAM_SHEET}!A1",
        valueInputOption="USER_ENTERED",
        body={"values": program_data},
    ).execute()

    # 7. Apply formatting
    _apply_formatting(sheets_service, spreadsheet_id, sheet_id_program,
                      sheet_id_config, len(schedule))

    print(f"Spreadsheet created: https://docs.google.com/spreadsheets/d/{spreadsheet_id}")
    print(f"  {len(schedule)} workout sessions ({schedule[0][0]} to {schedule[-1][0]})")
    return spreadsheet_id


# ── Formatting ────────────────────────────────────────────────────────────────

_EXERCISE_COLORS = {
    "Thruster":           {"bg": (0.91, 0.94, 0.99), "text": (0.10, 0.34, 0.86)},
    "Bench Press":        {"bg": (1.00, 0.95, 0.91), "text": (1.00, 0.35, 0.12)},
    "Hang Power Clean":   {"bg": (0.88, 0.95, 0.99), "text": (0.01, 0.41, 0.63)},
    "Front Squat":        {"bg": (0.90, 0.98, 0.96), "text": (0.05, 0.62, 0.43)},
    "Romanian Deadlift":  {"bg": (0.95, 0.93, 1.00), "text": (0.49, 0.23, 0.95)},
    "Overhead Press":     {"bg": (0.99, 0.91, 0.91), "text": (0.88, 0.14, 0.14)},
    "Overhead Squat":     {"bg": (0.94, 0.94, 1.00), "text": (0.39, 0.40, 0.95)},
    "Barbell Row":        {"bg": (0.93, 0.99, 0.96), "text": (0.02, 0.48, 0.33)},
    "Barbell Curl":       {"bg": (0.93, 0.93, 0.99), "text": (0.49, 0.23, 0.95)},
}


def _apply_formatting(sheets_service, spreadsheet_id, sid_program, sid_config,
                      num_data_rows):
    """Apply colors, frozen rows, data validation, hidden columns, etc."""
    last_data_row = DATA_START_ROW + num_data_rows - 1
    total_cols = 5 + len(EXERCISES) * 2  # 5 meta + 9 weight + 9 counter = 23

    requests = []

    # ── Config sheet formatting ──
    requests.append({
        "repeatCell": {
            "range": {
                "sheetId": sid_config,
                "startRowIndex": 0, "endRowIndex": 1,
                "startColumnIndex": 0, "endColumnIndex": 6,
            },
            "cell": {
                "userEnteredFormat": {
                    "backgroundColorStyle": {"rgbColor": {"red": 0.10, "green": 0.34, "blue": 0.86}},
                    "textFormat": {"bold": True, "foregroundColorStyle": {"rgbColor": {"red": 1, "green": 1, "blue": 1}}, "fontSize": 11},
                }
            },
            "fields": "userEnteredFormat(backgroundColor,textFormat)",
        }
    })
    # Auto-resize Config columns
    requests.append({
        "autoResizeDimensions": {
            "dimensions": {
                "sheetId": sid_config,
                "dimension": "COLUMNS",
                "startIndex": 0, "endIndex": 6,
            }
        }
    })

    # ── Program sheet: Header row ──
    requests.append({
        "repeatCell": {
            "range": {
                "sheetId": sid_program,
                "startRowIndex": 0, "endRowIndex": 1,
                "startColumnIndex": 0, "endColumnIndex": total_cols,
            },
            "cell": {
                "userEnteredFormat": {
                    "backgroundColorStyle": {"rgbColor": {"red": 0.10, "green": 0.34, "blue": 0.86}},
                    "textFormat": {"bold": True, "foregroundColorStyle": {"rgbColor": {"red": 1, "green": 1, "blue": 1}}, "fontSize": 11},
                    "horizontalAlignment": "CENTER",
                    "wrapStrategy": "WRAP",
                }
            },
            "fields": "userEnteredFormat(backgroundColor,textFormat,horizontalAlignment,wrapStrategy)",
        }
    })
    # Increase header row height
    requests.append({
        "updateDimensionProperties": {
            "range": {
                "sheetId": sid_program,
                "dimension": "ROWS",
                "startIndex": 0, "endIndex": 1,
            },
            "properties": {"pixelSize": 40},
            "fields": "pixelSize",
        }
    })

    # ── Program sheet: Config rows (2-3) styling ──
    requests.append({
        "repeatCell": {
            "range": {
                "sheetId": sid_program,
                "startRowIndex": 1, "endRowIndex": 3,  # rows 2-3 (0-indexed)
                "startColumnIndex": 0, "endColumnIndex": total_cols,
            },
            "cell": {
                "userEnteredFormat": {
                    "backgroundColorStyle": {"rgbColor": {"red": 0.95, "green": 0.95, "blue": 0.97}},
                    "textFormat": {"fontSize": 10, "foregroundColorStyle": {"rgbColor": {"red": 0.3, "green": 0.3, "blue": 0.3}}},
                }
            },
            "fields": "userEnteredFormat(backgroundColor,textFormat)",
        }
    })

    # Bold the increment/frequency values in the exercise columns
    requests.append({
        "repeatCell": {
            "range": {
                "sheetId": sid_program,
                "startRowIndex": 1, "endRowIndex": 3,
                "startColumnIndex": 5, "endColumnIndex": 5 + len(EXERCISES),
            },
            "cell": {
                "userEnteredFormat": {
                    "textFormat": {"bold": True, "fontSize": 10},
                    "horizontalAlignment": "CENTER",
                }
            },
            "fields": "userEnteredFormat(textFormat,horizontalAlignment)",
        }
    })

    # ── Exercise weight columns: per-exercise background tint ──
    for name, ex in EXERCISES.items():
        color = _EXERCISE_COLORS.get(name, {"bg": (0.97, 0.97, 0.97), "text": (0, 0, 0)})
        bg = color["bg"]
        requests.append({
            "repeatCell": {
                "range": {
                    "sheetId": sid_program,
                    "startRowIndex": DATA_START_ROW - 1,  # convert to 0-indexed
                    "endRowIndex": last_data_row,
                    "startColumnIndex": ex["weight_col"],
                    "endColumnIndex": ex["weight_col"] + 1,
                },
                "cell": {
                    "userEnteredFormat": {
                        "backgroundColorStyle": {"rgbColor": {"red": bg[0], "green": bg[1], "blue": bg[2]}},
                    }
                },
                "fields": "userEnteredFormat(backgroundColor)",
            }
        })

    # ── Status column: conditional formatting ──
    status_range = {
        "sheetId": sid_program,
        "startRowIndex": DATA_START_ROW - 1,
        "endRowIndex": last_data_row,
        "startColumnIndex": COL_STATUS,
        "endColumnIndex": COL_STATUS + 1,
    }
    # Training → green bg
    requests.append({
        "addConditionalFormatRule": {
            "rule": {
                "ranges": [status_range],
                "booleanRule": {
                    "condition": {"type": "TEXT_EQ", "values": [{"userEnteredValue": "Training"}]},
                    "format": {"backgroundColorStyle": {"rgbColor": {"red": 0.90, "green": 0.98, "blue": 0.90}}},
                },
            },
            "index": 0,
        }
    })
    # Off → gray bg
    requests.append({
        "addConditionalFormatRule": {
            "rule": {
                "ranges": [status_range],
                "booleanRule": {
                    "condition": {"type": "TEXT_EQ", "values": [{"userEnteredValue": "Off"}]},
                    "format": {"backgroundColorStyle": {"rgbColor": {"red": 0.90, "green": 0.90, "blue": 0.90}}},
                },
            },
            "index": 1,
        }
    })
    # Deload → amber bg
    requests.append({
        "addConditionalFormatRule": {
            "rule": {
                "ranges": [status_range],
                "booleanRule": {
                    "condition": {"type": "TEXT_EQ", "values": [{"userEnteredValue": "Deload"}]},
                    "format": {"backgroundColorStyle": {"rgbColor": {"red": 1.00, "green": 0.97, "blue": 0.88}}},
                },
            },
            "index": 2,
        }
    })

    # ── DeloadRec column: yellow highlight when flag is set ──
    deload_rec_range = {
        "sheetId": sid_program,
        "startRowIndex": DATA_START_ROW - 1,
        "endRowIndex": last_data_row,
        "startColumnIndex": COL_DELOAD_REC,
        "endColumnIndex": COL_DELOAD_REC + 1,
    }
    requests.append({
        "addConditionalFormatRule": {
            "rule": {
                "ranges": [deload_rec_range],
                "booleanRule": {
                    "condition": {"type": "TEXT_CONTAINS", "values": [{"userEnteredValue": "DELOAD"}]},
                    "format": {
                        "backgroundColorStyle": {"rgbColor": {"red": 1.00, "green": 0.95, "blue": 0.70}},
                        "textFormat": {"bold": True, "foregroundColorStyle": {"rgbColor": {"red": 0.80, "green": 0.40, "blue": 0.00}}},
                    },
                },
            },
            "index": 3,
        }
    })

    # ── Freeze header + config rows ──
    requests.append({
        "updateSheetProperties": {
            "properties": {
                "sheetId": sid_program,
                "gridProperties": {"frozenRowCount": 3},
            },
            "fields": "gridProperties.frozenRowCount",
        }
    })

    # ── Hide counter columns ──
    for ex in EXERCISES.values():
        requests.append({
            "updateDimensionProperties": {
                "range": {
                    "sheetId": sid_program,
                    "dimension": "COLUMNS",
                    "startIndex": ex["counter_col"],
                    "endIndex": ex["counter_col"] + 1,
                },
                "properties": {"hiddenByUser": True},
                "fields": "hiddenByUser",
            }
        })

    # ── Counter init row (row 4) — keep visible for transparency ──

    # ── Data validation: Status dropdown ──
    requests.append({
        "setDataValidation": {
            "range": {
                "sheetId": sid_program,
                "startRowIndex": DATA_START_ROW - 1,
                "endRowIndex": last_data_row,
                "startColumnIndex": COL_STATUS,
                "endColumnIndex": COL_STATUS + 1,
            },
            "rule": {
                "condition": {
                    "type": "ONE_OF_LIST",
                    "values": [
                        {"userEnteredValue": "Training"},
                        {"userEnteredValue": "Off"},
                        {"userEnteredValue": "Deload"},
                    ],
                },
                "strict": True,
                "showCustomUi": True,
            },
        }
    })

    # ── Column widths ──
    width_requests = [
        (COL_DATE, 90),        # Date
        (COL_DAY, 45),         # Day
        (COL_TYPE, 65),        # Type
        (COL_STATUS, 85),      # Status
        (COL_DELOAD_REC, 100), # Deload Rec
    ]
    for col_idx, width in width_requests:
        requests.append({
            "updateDimensionProperties": {
                "range": {
                    "sheetId": sid_program,
                    "dimension": "COLUMNS",
                    "startIndex": col_idx,
                    "endIndex": col_idx + 1,
                },
                "properties": {"pixelSize": width},
                "fields": "pixelSize",
            }
        })
    # Exercise columns: wider width for readability
    for i in range(5, 5 + len(EXERCISES)):
        requests.append({
            "updateDimensionProperties": {
                "range": {
                    "sheetId": sid_program,
                    "dimension": "COLUMNS",
                    "startIndex": i, "endIndex": i + 1,
                },
                "properties": {"pixelSize": 105},
                "fields": "pixelSize",
            }
        })

    # Wrap text on header row
    requests.append({
        "repeatCell": {
            "range": {
                "sheetId": sid_program,
                "startRowIndex": 0, "endRowIndex": 1,
                "startColumnIndex": 0, "endColumnIndex": 5 + len(EXERCISES),
            },
            "cell": {"userEnteredFormat": {"wrapStrategy": "WRAP"}},
            "fields": "userEnteredFormat.wrapStrategy",
        }
    })

    # ── Alternating row shading (conditional formatting on all data rows) ──
    data_range = {
        "sheetId": sid_program,
        "startRowIndex": DATA_START_ROW - 1,
        "endRowIndex": last_data_row,
        "startColumnIndex": 0,
        "endColumnIndex": 5 + len(EXERCISES),  # visible columns only
    }
    requests.append({
        "addConditionalFormatRule": {
            "rule": {
                "ranges": [data_range],
                "booleanRule": {
                    "condition": {
                        "type": "CUSTOM_FORMULA",
                        "values": [{"userEnteredValue": "=ISEVEN(ROW())"}],
                    },
                    "format": {
                        "backgroundColorStyle": {"rgbColor": {"red": 0.97, "green": 0.97, "blue": 0.98}},
                    },
                },
            },
            "index": 4,
        }
    })

    # Execute all formatting in one batch
    sheets_service.spreadsheets().batchUpdate(
        spreadsheetId=spreadsheet_id,
        body={"requests": requests},
    ).execute()

    # ── Protected range: past weeks (Jun 18 - Jul 11) ──
    # Find the row index of Jul 14 to protect everything before it
    past_end_row = None
    schedule = generate_schedule()
    for i, (date_str, _, _, _) in enumerate(schedule):
        if date_str >= "2026-07-14":
            past_end_row = DATA_START_ROW + i - 1  # last past row
            break
    if past_end_row and past_end_row >= DATA_START_ROW:
        sheets_service.spreadsheets().batchUpdate(
            spreadsheetId=spreadsheet_id,
            body={"requests": [{
                "addProtectedRange": {
                    "protectedRange": {
                        "range": {
                            "sheetId": sid_program,
                            "startRowIndex": DATA_START_ROW - 1,
                            "endRowIndex": past_end_row,
                            "startColumnIndex": 0,
                            "endColumnIndex": total_cols,
                        },
                        "description": "Past weeks — read only",
                        "warningOnly": True,  # show warning but don't block edits
                    }
                }
            }]}
        ).execute()


# ── Spreadsheet reading ───────────────────────────────────────────────────────

def read_spreadsheet_events(sheets_service, spreadsheet_id, from_date=None):
    """
    Read workout data from the spreadsheet and return event dicts
    in the same format as parse_events_file().

    Each event dict has: date, summary, description
    """
    # Read the Program sheet (visible columns A-N only, plus we need computed values)
    last_col_letter = _col_letter(5 + len(EXERCISES) - 1)  # last exercise weight col
    read_range = f"{PROGRAM_SHEET}!A:{last_col_letter}"

    result = sheets_service.spreadsheets().values().get(
        spreadsheetId=spreadsheet_id,
        range=read_range,
        valueRenderOption="FORMATTED_VALUE",
    ).execute()
    rows = result.get("values", [])

    # Read Config sheet for deload %
    config_result = sheets_service.spreadsheets().values().get(
        spreadsheetId=spreadsheet_id,
        range=f"{CONFIG_SHEET}!A:F",
        valueRenderOption="UNFORMATTED_VALUE",
    ).execute()
    config_rows = config_result.get("values", [])
    deload_pct = DELOAD_PCT
    if len(config_rows) > CONFIG_DELOAD_ROW - 1:
        row = config_rows[CONFIG_DELOAD_ROW - 1]
        if len(row) > 1 and row[1]:
            try:
                deload_pct = float(row[1])
            except (ValueError, TypeError):
                pass

    events = []
    # Determine week numbering: increment for each new calendar week
    # that has any non-Off session
    program_week = 0
    last_week_start = None

    for i, row in enumerate(rows):
        row_num = i + 1  # 1-indexed
        if row_num < DATA_START_ROW:
            continue

        # Extract columns
        if len(row) <= COL_DATE:
            continue

        date_str = str(row[COL_DATE]).strip() if len(row) > COL_DATE else ""
        if not date_str:
            continue

        wtype = str(row[COL_TYPE]).strip() if len(row) > COL_TYPE else ""
        status = str(row[COL_STATUS]).strip() if len(row) > COL_STATUS else ""

        if status in ("Off", ""):
            continue

        if from_date and date_str < from_date:
            continue

        is_deload = (status == "Deload")

        # Compute program week number (increment each unique calendar week
        # that has at least one non-Off row)
        try:
            d = date.fromisoformat(date_str)
            week_start = d - timedelta(days=d.weekday())
            if week_start != last_week_start:
                program_week += 1
                last_week_start = week_start
        except (ValueError, TypeError):
            program_week = (i + 1) // 3  # fallback

        # Build description
        is_deload_week = is_deload
        desc_parts = [f"Week {program_week}"]
        if is_deload_week:
            desc_parts[0] += " — DELOAD WEEK"
        desc_parts.append("")
        desc_parts.append("  --------------------")
        desc_parts.append("  Warm-up (5 min):")
        warmup = WARMUPS.get(wtype, WARMUP_FULL)
        for wu_item in warmup:
            desc_parts.append(f"    {wu_item}")
        desc_parts.append("  --------------------")
        desc_parts.append("")

        # Exercises for this type
        exercise_names = WORKOUT_EXERCISES.get(wtype, [])
        for ex_name in exercise_names:
            ex = EXERCISES.get(ex_name)
            if not ex:
                continue
            col = ex["weight_col"]
            if len(row) > col and row[col] and str(row[col]).strip():
                weight_str = str(row[col]).strip()
                sets_reps = ex["sets_reps"]
                deload_tag = " [DELOAD]" if is_deload else ""
                desc_parts.append(f"  {ex_name}: {sets_reps} @ {weight_str}kg{deload_tag}")

        summary = f"Week {program_week} — {wtype}"
        if is_deload:
            summary += " [DELOAD]"

        events.append({
            "date": date_str,
            "summary": summary,
            "description": "\n".join(desc_parts),
        })

    return events


# ── Events file export ────────────────────────────────────────────────────────

def _compute_weights_for_schedule(schedule_entries):
    """
    Compute exercise weights for all schedule entries using the same
    progression logic as the spreadsheet formulas. Weights are consistent
    within a calendar week (counters increment only at week boundaries).
    Returns a parallel list of {exercise_name: weight_kg} dicts.
    """
    import math

    # Initialize per-exercise counters
    counters = {name: 0 for name in EXERCISES}
    weights_list = []

    # Track week boundaries for consistent weights within a week
    current_week_start = None
    pending_counter_incs = {name: 0 for name in EXERCISES}

    for idx, (date_str, day_str, wtype, status) in enumerate(schedule_entries):
        d = date.fromisoformat(date_str)
        week_start = d - timedelta(days=d.weekday())

        # At week boundary, apply pending counter increments
        if current_week_start is not None and week_start != current_week_start:
            for name in EXERCISES:
                counters[name] += pending_counter_incs[name]
                pending_counter_incs[name] = 0
        current_week_start = week_start

        weights = {}
        if status == "Off":
            weights_list.append(weights)
            continue

        is_deload = (status == "Deload")

        for name, ex in EXERCISES.items():
            if wtype not in ex["types"]:
                continue  # exercise not in this workout type

            freq_sessions = ex["freq_weeks"] * ex["sess_per_wk"]
            # Use current counters (which reflect training up to end of previous week)
            increments = counters[name] // freq_sessions
            working = ex["base_kg"] + ex["increment"] * increments

            if is_deload:
                weight = math.floor(working * DELOAD_PCT / 0.5) * 0.5
                weight = round(weight * 2) / 2  # ensure proper rounding
            else:
                weight = working

            weights[name] = weight

        # Accumulate counter increments for end-of-week application
        if status == "Training":
            for name, ex in EXERCISES.items():
                if wtype in ex["types"]:
                    pending_counter_incs[name] += 1

        weights_list.append(weights)

    return weights_list


def generate_events_text(schedule_entries, weights_list):
    """
    Generate the thruster_events.txt content from schedule and weights.

    Returns the full text file content as a string.
    """
    blocks = []

    # Compute week numbers: increment for each new calendar week
    # that has any non-Off session (Training or Deload)
    program_week = 0
    last_week_start = None

    for idx, ((date_str, day_str, wtype, status), weights) in enumerate(
        zip(schedule_entries, weights_list)
    ):
        if status == "Off":
            continue

        is_deload = (status == "Deload")

        # Compute program week (counts all non-Off weeks)
        try:
            d = date.fromisoformat(date_str)
            week_start = d - timedelta(days=d.weekday())
            if week_start != last_week_start:
                program_week += 1
                last_week_start = week_start
        except (ValueError, TypeError):
            program_week += 1

        # Build description
        desc_parts = [f"Week {program_week}"]
        if is_deload:
            desc_parts[0] += " — DELOAD WEEK"
        desc_parts.append("")
        desc_parts.append("  --------------------")
        desc_parts.append("  Warm-up (5 min):")
        warmup = WARMUPS.get(wtype, WARMUP_FULL)
        for wu_item in warmup:
            desc_parts.append(f"    {wu_item}")
        desc_parts.append("  --------------------")
        desc_parts.append("")

        for ex_name in WORKOUT_EXERCISES.get(wtype, []):
            if ex_name in weights:
                ex = EXERCISES[ex_name]
                w = weights[ex_name]
                w_str = f"{w:g}"
                tag = " [DELOAD]" if is_deload else ""
                desc_parts.append(f"  {ex_name}: {ex['sets_reps']} @ {w_str}kg{tag}")

        summary = f"Week {program_week} — {wtype}"
        if is_deload:
            summary += " [DELOAD]"

        block = f"date: {date_str}\nsummary: {summary}\ndescription:\n"
        block += "\n".join(desc_parts)
        blocks.append(block)

    return "\n---\n".join(blocks) + "\n"


def export_events_file(output_path):
    """
    Regenerate the events text file from the current schedule and
    progression rules. Writes directly to output_path.
    """
    schedule = generate_schedule()
    weights = _compute_weights_for_schedule(schedule)
    content = generate_events_text(schedule, weights)
    with open(output_path, "w") as f:
        f.write(content)
    # Count non-Off entries
    active = sum(1 for (_, _, _, status) in schedule if status != "Off")
    print(f"Events file written → {output_path}  ({active} events)")
    return output_path
