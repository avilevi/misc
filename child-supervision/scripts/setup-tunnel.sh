#!/usr/bin/env bash
#
# Wire child.nvlf.uk to the Warden API through the existing cloudflared tunnel.
#
#   ./scripts/setup-tunnel.sh          # run it
#   ./scripts/setup-tunnel.sh --check  # report what would change, touch nothing
#
# Safe to run repeatedly: every step checks first and skips what is already done, so
# re-running after a partial failure is fine.
#
# Needs sudo for two things: editing /etc/cloudflared/config.yml and restarting the
# cloudflared service. Everything else runs as you.

# Sourced rather than executed? Then don't let `set -e` or `exit` kill the caller's shell.
_WARDEN_SOURCED=false
if [ "${BASH_SOURCE[0]}" != "$0" ]; then
  _WARDEN_SOURCED=true
else
  set -euo pipefail
fi

HOSTNAME_TO_ROUTE="child.nvlf.uk"
UPSTREAM="http://localhost:8090"
API_PORT="8090"
CONFIG="/etc/cloudflared/config.yml"
CHECK_ONLY=false
# An if, not `[ ... ] && CHECK_ONLY=true` — under `set -e` the short-circuit form
# returns non-zero when the test fails, which exits the script on the very first line
# whenever it is run without --check.
if [ "${1:-}" = "--check" ]; then
  CHECK_ONLY=true
fi

red()   { printf '\033[31m%s\033[0m\n' "$*"; }
green() { printf '\033[32m%s\033[0m\n' "$*"; }
dim()   { printf '\033[2m%s\033[0m\n' "$*"; }
step()  { printf '\n\033[1m==> %s\033[0m\n' "$*"; }
ok()    { printf '    \033[32m✓\033[0m %s\n' "$*"; }
warn()  { printf '    \033[33m!\033[0m %s\n' "$*"; }

fail() {
  printf '\n'
  red "FAILED: $*"
  printf '\n'
  if $_WARDEN_SOURCED; then return 1; else exit 1; fi
}

# ── Preflight ────────────────────────────────────────────────────────────────
step "Checking prerequisites"

command -v cloudflared >/dev/null 2>&1 || fail "cloudflared is not on PATH."
ok "cloudflared $(cloudflared --version 2>&1 | awk '{print $3}')"

[ -f "$CONFIG" ] || fail "$CONFIG not found. Is the tunnel set up on this machine?"
ok "$CONFIG exists"

# The tunnel will happily route to a dead upstream and serve 502s. Catching it here is
# much easier to diagnose than a 502 from the phone.
if curl -fsS --max-time 5 "http://127.0.0.1:${API_PORT}/readyz" >/dev/null 2>&1; then
  ok "Warden API is answering on :${API_PORT}"
else
  warn "nothing is answering on :${API_PORT} — the tunnel would serve 502s"
  warn "start it first:  cd server && docker compose up -d"
fi

# ── Read the existing tunnel config ──────────────────────────────────────────
step "Reading the tunnel configuration"

TUNNEL_ID="$(awk '/^tunnel:/ {print $2; exit}' "$CONFIG")"
[ -n "$TUNNEL_ID" ] || fail "could not read the tunnel id from $CONFIG"
ok "tunnel $TUNNEL_ID"

if grep -q "$HOSTNAME_TO_ROUTE" "$CONFIG"; then
  ok "$HOSTNAME_TO_ROUTE is already in the ingress — no config change needed"
  NEEDS_CONFIG=false
else
  warn "$HOSTNAME_TO_ROUTE is not routed yet — will add it"
  NEEDS_CONFIG=true
fi

# ── Build the new config ─────────────────────────────────────────────────────
NEW_CONFIG="$(mktemp /tmp/cloudflared-config.XXXXXX.yml)"
# Cleaned up explicitly rather than with a trap: `trap ... RETURN` behaves differently
# when the script is sourced (which this one supports), and `trap ... EXIT` would leave
# a trap on the caller's shell.
cleanup() { rm -f "$NEW_CONFIG"; }

if $NEEDS_CONFIG; then
  # Insert above the catch-all. Tunnel ingress is first-match-wins, so anything placed
  # after `http_status:404` is unreachable — this ordering is the whole trick.
  awk -v host="$HOSTNAME_TO_ROUTE" -v upstream="$UPSTREAM" '
    /^[[:space:]]*-[[:space:]]*service:[[:space:]]*http_status:404/ && !done {
      print "  # Warden — API, WebSocket and the APK download endpoint."
      print "  - hostname: " host
      print "    service: " upstream
      done = 1
    }
    { print }
  ' "$CONFIG" > "$NEW_CONFIG"

  grep -q "$HOSTNAME_TO_ROUTE" "$NEW_CONFIG" \
    || fail "could not find the http_status:404 catch-all to insert before — edit $CONFIG by hand"

  echo
  dim "    the change:"
  diff "$CONFIG" "$NEW_CONFIG" | sed 's/^/      /' || true
fi

if $CHECK_ONLY; then
  cleanup
  printf '\n'
  green "--check only: nothing was changed."
  if $_WARDEN_SOURCED; then return 0; else exit 0; fi
fi

# ── Apply ────────────────────────────────────────────────────────────────────
if $NEEDS_CONFIG; then
  step "Applying the ingress change (needs sudo)"

  BACKUP="${CONFIG}.bak.$(date +%Y%m%d-%H%M%S)"
  sudo cp "$CONFIG" "$BACKUP" || fail "could not back up $CONFIG"
  ok "backed up to $BACKUP"

  sudo cp "$NEW_CONFIG" "$CONFIG" || fail "could not write $CONFIG"

  # Validate before restarting, so a typo doesn't take the other hostnames down too.
  if sudo cloudflared tunnel ingress validate 2>&1 | sed 's/^/      /'; then
    ok "config validates"
  else
    warn "validation failed — restoring the backup"
    sudo cp "$BACKUP" "$CONFIG"
    cleanup
    fail "the new config was rejected; $CONFIG is back to how it was"
  fi
  cleanup

  step "Restarting cloudflared"
  # Existing connections drop for a second or two — api.nvlf.uk included.
  sudo systemctl restart cloudflared || fail "could not restart cloudflared"
  ok "restarted"
else
  step "Ingress already correct — nothing to apply"
fi

# ── DNS ──────────────────────────────────────────────────────────────────────
step "Checking DNS"

if dig @1.1.1.1 +short "$HOSTNAME_TO_ROUTE" 2>/dev/null | grep -q .; then
  ok "$HOSTNAME_TO_ROUTE already resolves"
else
  warn "no DNS record — creating one"
  # Uses ~/.cloudflared/cert.pem, so no sudo needed for this part.
  cloudflared tunnel route dns "$TUNNEL_ID" "$HOSTNAME_TO_ROUTE" 2>&1 | sed 's/^/      /' \
    || fail "could not create the DNS record; add a proxied CNAME for $HOSTNAME_TO_ROUTE to ${TUNNEL_ID}.cfargotunnel.com in the Cloudflare dashboard"
  ok "CNAME created"
  dim "    (propagation can take a few seconds)"
fi

# ── Verify ───────────────────────────────────────────────────────────────────
step "Verifying end to end"

# Resolve through a public resolver and pin it with --resolve, rather than letting curl
# use this machine's resolver.
#
# The local resolver — and the LAN router behind it — will still hold the NXDOMAIN they
# cached before the record existed, for as long as their negative TTL. That says nothing
# about whether the deployment works, and a check that fails while the thing it verifies
# is healthy is worse than no check: it teaches you to ignore it. This already happened
# once on this machine.
PUBLIC_IP="$(dig @1.1.1.1 +short "$HOSTNAME_TO_ROUTE" 2>/dev/null | grep -E '^[0-9.]+$' | head -1)"

if [ -z "$PUBLIC_IP" ]; then
  warn "no public DNS record for $HOSTNAME_TO_ROUTE yet"
  cat <<EOF

    Either the CNAME was not created, or it has not propagated. Check:
      dig @1.1.1.1 +short $HOSTNAME_TO_ROUTE
EOF
  if $_WARDEN_SOURCED; then return 1; else exit 1; fi
fi

VERIFIED=false
for attempt in $(seq 1 10); do
  response="$(curl -fsS --max-time 10 \
    --resolve "${HOSTNAME_TO_ROUTE}:443:${PUBLIC_IP}" \
    "https://${HOSTNAME_TO_ROUTE}/readyz" 2>/dev/null || true)"
  if printf '%s' "$response" | grep -q '"ok":true'; then
    ok "https://${HOSTNAME_TO_ROUTE}/readyz -> $response  (via $PUBLIC_IP)"
    VERIFIED=true
    break
  fi
  sleep 2
done

if ! $VERIFIED; then
  warn "no healthy response"
  cat <<EOF

    The record resolves publicly, so the problem is behind it. Cheapest first:
      1. The API is not running.  Check: curl -s http://127.0.0.1:${API_PORT}/readyz
      2. The tunnel did not pick up the config, or the hostname sits below the
         http_status:404 catch-all.  Check: sudo journalctl -u cloudflared -n 40 --no-pager
      3. Cloudflare's edge is still serving a cached error. Usually clears in a minute.
EOF
  if $_WARDEN_SOURCED; then return 1; else exit 1; fi
fi

# Separately: can THIS machine resolve it? Worth reporting, because a stale negative
# cache on the router also affects phones on the same wifi — but it is a cache problem
# with a wait-shaped fix, not a deployment failure.
if dig +short "$HOSTNAME_TO_ROUTE" 2>/dev/null | grep -q .; then
  ok "this machine resolves it normally too"
else
  warn "this machine still cannot resolve it — the local resolver is holding the old"
  warn "NXDOMAIN. The deployment is fine; the cache will expire on its own."
  cat <<EOF

    Note: phones on the same wifi use the same route and will hit the same cache.
    To test immediately, either use mobile data, or set Android's
    Settings -> Network -> Private DNS to  1.1.1.1
EOF
fi

printf '\n'
green "Done. The app can reach https://${HOSTNAME_TO_ROUTE}"
printf '\n'
cat <<EOF
   Install on a phone:
     https://${HOSTNAME_TO_ROUTE}/downloads/app-release.apk

   Then, on your phone:      "This is my phone"            -> create an account
   Then, on the child's:     "This is my child's phone"    -> enter the pairing code
                             from "Add a device"

   The last onboarding step needs the screen open — it is the only moment Android
   allows the mic foreground service to start.
EOF
