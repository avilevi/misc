# fmk_client

Own-account client for Find My Kids (`api.findmykids.org`), matching the app's
wire behaviour: GET + `?method=…`, token as `u=`, JSON envelope
`{error, errorText, result, ts}`.

## Login (email + emailed code)

```bash
python3 fmk.py send-code --email you@example.com   # emails a code
python3 fmk.py login --email you@example.com       # asks for the code
```

Tokens are stored in `~/.local/state/find-my-kids/state.json` (0600), together
with the generated 10-char `deviceUid`. Set `FMK_STATE=/path/to/state.json` to
keep another account's session separately (e.g. the family's second parent).
The legacy token is then exchanged (`POST /auth/v1/session/exchange-legacy`) for
a 1-hour OAuth access token; the CLI re-exchanges automatically when it expires
or a call answers 401.

## Children

`children` / `where` merge the account's own children (`user/getChildren`) with
its family circles (`/v2/user/circles`). A second-parent account has no
`getChildren` rows at all — its children exist only as circle members, and a
child member's `user_id` is the `childId` the geo APIs take.

## Queries

```bash
python3 fmk.py children                 # children on the account
python3 fmk.py where                    # last known position (only child)
python3 fmk.py where --child <name> --all
python3 fmk.py minutes                  # Sound Around minutes balance
python3 fmk.py raw /user/getChildren    # anything else
```

`where --all` prints the day's track from `/geo/getChildCoordsHistory2`
(`--from "YYYY-MM-DD HH:MM:SS"` sets its start, default today 00:00);
without `--all` it is one call to `/user/getChildCoordAndWarnings`: last fix,
accuracy, battery, warnings.

`minutes` currently answers `HTTP 400 Unknown error` on this account — the
server refuses the Sound Around balance endpoint for it. Only data the account
is entitled to moves; the server enforces it.
