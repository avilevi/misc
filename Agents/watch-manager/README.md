# Watch Manager

An agent and a CLI that manage the Wear OS watches and the watch apps built in
`~/git/misc`. It knows what each project is, what is installed on the watch at
what version, and what is waiting to be installed when the watch was away. It
owns the adb routes, including the phone-Termux-to-watch route that is the only
one that usually works.

**The Galaxy Watch Ultra was retired on 2026-12-10.** The **Pixel Watch 5** is
the only watch this manager works with; the Ultra's registry entry and pending
queue were removed. To retire a watch: remove it from `watches.json` **and**
drop its record and `pending` bucket from state — `pending` is read from state,
so the registry alone does not forget it.

The agent is registered at `~/.claude/agents/watch-manager.md` (a symlink to
`.claude/agents/watch-manager.md` in this directory). Every other session is
expected to delegate watch installation to it rather than run `adb` itself.

## Quick start

```bash
./watchctl status            # connect if possible; inventory + pending
./watchctl status --offline  # last-known inventory; never touches adb
./watchctl pending           # queued installs, with what changed
./watchctl install --all-pending --yes
./watchctl doctor            # tools, routes, state, signing
./test.sh                    # 110 tests, no device needed

./scripts/install-hook.sh    # the SessionStart offer (idempotent)
./watchctl timer install     # the 30-minute observe-only scan
```

`watchctl install` without `--yes` prints the plan and exits 3. That is
deliberate: installation is a person's decision, and the agent relays it.

## The projects

| id | package | what it is | version identity |
|---|---|---|---|
| `parking` | `il.co.avil.parkingreminder` | Pango parking assistant; the watch shows the session, drives activate/end, relays Pango's questions, shows the photo and last parked spot | APK hash (wear versionCode is hardcoded 1) |
| `wrist` | `com.wristterminal` | Claude Code decisions, working/finished state and output on the wrist | APK hash |
| `warden` | `com.warden` | Warden's parent watch client: children, live map, listen-in | versionCode (`.watch-build-number`) |
| `familylink` | `com.avilevi.familylinkauth` | Family Link lock/unlock, bonus time, device state | versionCode (`.build-number`) |
| `hc` | `com.hcexport` | HC Sync's workout/journal companion | versionCode, from the latest GitHub release |
| `personal-assistant` | `com.avilevi.personalassistant` | Personal Assistant on the wrist: ask, and read the latest exchange from the phone | versionCode (`publish.sh` bumps `android/.build-number`) |

Descriptions, APK paths, build commands, phone APKs and uninstall risks live in
`projects.json`. The file is the source of truth for the agent; add a project
there rather than adding a special case to the code.

## Routes

`watchctl connect` tries, in this order:

1. an explicit `--address ip:port`, through the phone first and then locally
2. a watch already attached to this machine's adb
3. a watch already attached to the phone's adb (ssh to Termux)
4. mDNS **on the phone** — this is how the rotating wireless-debugging port is
   found without a person reading it off a screen
5. addresses that worked before, with their ports, through the phone
6. mDNS here, then the same learned addresses locally

The watch is on the carrier network (`10.25.x`) almost all the time. This
machine cannot route to it; the phone can. The local route is still tried
because it works when the watch is on the house Wi-Fi, and `adb devices` costs
nothing.

What is known:

- phone: `u0_a412@100.74.154.110:8022` over Tailscale (the SSH username is the
  Android uid, not `avil`; it changes if Termux is reinstalled)
- watch Wi-Fi seed: `192.168.31.141` (a lease, ports rotate; it is a hint, not
  a route)
- watch carrier IP: learned from the watch's own interfaces on a successful
  connection and kept in state
- the wireless-debugging **port rotates**; mDNS or the watch's Wireless
  debugging screen is the only source
- **mDNS names do not resolve over Tailscale**; use the phone's IP. mDNS on
  the phone is still how the watch's current port is discovered.
- **Bluetooth adb does not work on Samsung watches** — Galaxy Wearable has no
  debug-over-Bluetooth host. Wireless debugging is the only route.

Termux's sshd does not survive a reboot. When it is down the hint says so; the
fix is to open Termux on the phone and run `sshd`. Nothing here can start it
for you. The one-time fix is `scripts/install-termux-boot-sshd.sh`, which drops
a Termux:Boot hook so sshd comes back on its own (Termux:Boot from F-Droid is
required, and Termux must be opened once after boot).

## Pending: how the promise is kept

A scan compares each project's artifact with what the watch reports. When they
differ, the item is written to `pending` in state. If the watch is unreachable,
`scan_offline` runs the same comparison against the **last known** device state,
so a new build is queued while the watch is away. The 30-minute observe-only
timer does this automatically; a SessionStart hook prints one line when
anything is queued.

`pending` never claims an install happened. `install` re-reads the package
after every install and refuses to record unless `lastUpdateTime` moved;
`scan_device` re-reads every package and drops a recorded hash when the app was
updated outside the manager.

## Install safety

Before installing, `watchctl` checks:

- the APK's package is the registry's package (wrong module/wrong app)
- no downgrade (Android refuses those)
- the watch APK's signing certificate matches the **phone** APK's, for the
  Wearable Data Layer projects; a mismatch is otherwise a silent "no connection
  to phone" on the wrist
- the device actually reports `ro.build.characteristics` containing `watch`

If the installed app was signed with a different key, the install fails with
`INSTALL_FAILED_UPDATE_INCOMPATIBLE`. `--uninstall` allows recovery, but prints
what state is lost first: Warden and FamilyLink lose their pairing tokens.

## A watch stuck sideways

A watch can come off the charger still locked to the landscape rotation it uses
while docked: the face and the UI sit 90° sideways. It is a **persisted
setting**, not a live charging state — the battery, wireless and dock services
all report off-charger, and the lock survives a reboot. The normal pose is
rotation 0.

```bash
./watchctl rotation            # lock 1 — STUCK sideways (settings user=1 accel=0)
./watchctl rotation --fix      # wm user-rotation lock 0, then read it back
```

Do not diagnose it from a screenshot: `screencap` returns the pre-rotation
framebuffer, so a correctly rotated watch still looks sideways in
`watchctl shot`. Confirm with the person.

## What changed

At install time the agent records the repo commit and the APK hash. `changes`
then shows `git log <install-commit>..HEAD` scoped to the watch module, plus
uncommitted work. For a build that predates the manager, the device's
`lastUpdateTime` is the fallback baseline, and the output says so.

`build_state` answers the separate question "is there anything to install
yet?". It looks at uncommitted changes under the watch paths and at source
files newer than the artifact — not at commit times, because a build usually
happens before the commit that records it.

## Commands

```
status [--json] [--offline] [--address IP:PORT]
scan [--quiet]                     # what the timer runs
projects [--json]                  # the inventory, no device needed
pending [--json]                   # queued installs + change summaries
changes <id> [--json]
connect [--address IP:PORT] [--pair IP:PAIR_PORT CODE]
pair <IP:PAIR_PORT> <CODE>
install <ids...> --yes | --all-pending --yes [--dry-run] [--uninstall] [--launch]
build <ids...>
device [--json]
shot [PATH]                        # retries through sleep/lock
rotation [--fix] [--lock 0-3] [--json]  # show/fix a stuck 90° rotation
open <id>
routes                             # known routes, addresses and why they rotate
brief [--hook]                     # one line for SessionStart; never connects
doctor [--connect] [--fix --yes]
timer install|status|remove
```

## State

`~/.local/state/watch-manager/state.json`, mode 600. It holds the learned
addresses and ports, the last seen time and route, the installed apps and their
recorded identity, and the pending queue. It is not in the repo because it is
personal and because a stale port in a committed file is a trap. The periodic
scan log is beside it.

## Not built (deliberately, for now)

- **Phone app versions.** The manager uses the phone APK only to check signing;
  it does not inventory the phone apps. The Data Layer projects can drift
  (a v1.7 Warden watch against a v1.16 phone), so a `watchctl phone` that reads
  the phone's package versions over adb would be the next useful addition.
- **A notification outside Claude.** When the timer finds the watch reachable
  with a queued install, it records it; the next session's hook offers it. It
  does not buzz the phone. That would need a channel the user actually reads,
  and the wrist terminal is already a better one.
- **Auto-starting Termux sshd.** It cannot be done from adb (Termux's data is
  not readable by the shell user, and RUN_COMMAND needs a permission shell does
  not hold). The one-time fix is the Termux:Boot script above.

## More than one watch

Add a second entry to `watches.json` with its own `id`, `model` and address
seeds. Every command that touches a watch takes `--watch <id>`; `status`,
`scan` and `install` default to the first entry. The state keeps a separate
installed map and pending queue per watch. The device matcher uses
`ro.build.characteristics` plus the configured model, so two watches on the
same adb server are not confused.

## Adding a project

Add an entry to `projects.json` with: `id`, `name`, `summary`, `description`,
`dir` (relative to `~/git/misc`), `watch_paths`, `package`, `activity`, `apk`
(paths relative to the project, first existing wins), `build` + `build_cwd`,
`version_mode` (`versioncode` or `hash`), `phone_apk` and `uninstall_risk`.
Run `./test.sh`; the registry tests check uniqueness and that the directories
exist.

## Tests

`./test.sh` runs the stdlib suite: parsers, version decisions, state, git
change summaries, route discovery with a fake adb, the install verification
path, and the hook line. No watch, no phone, no network.
