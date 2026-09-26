#!/usr/bin/env bash
#
# Rebuild and restart the Warden API, then prove the running container has the code that
# is on disk.
#
#   ./scripts/deploy.sh          deploy
#   ./scripts/deploy.sh --check  report whether a deploy is needed, change nothing
#
# This exists because the same mistake has been made twice: the tests run against source,
# the deployment runs an image, and a green suite says nothing about what is serving
# requests. Both times the symptom was a feature that simply did not happen, with no error
# anywhere — which is far more expensive to diagnose than a crash would have been.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/.." && pwd)"
SERVER="$ROOT/server"
CHECK_ONLY=false
if [ "${1:-}" = "--check" ]; then CHECK_ONLY=true; fi

red()  { printf '\033[31m%s\033[0m\n' "$*"; }
green(){ printf '\033[32m%s\033[0m\n' "$*"; }
dim()  { printf '\033[2m%s\033[0m\n' "$*"; }

# Newest modification time under the server's source, in epoch seconds.
newest_source_epoch() {
  find "$SERVER/src" "$SERVER/prisma" -type f -name '*.js' -o -type f -name '*.prisma' \
    | xargs stat -c '%Y' 2>/dev/null | sort -n | tail -1
}

# When the running container's image was built.
image_epoch() {
  docker inspect warden-api-1 --format '{{.Created}}' 2>/dev/null \
    | xargs -I{} date -d {} +%s 2>/dev/null
}

source_epoch="$(newest_source_epoch || echo 0)"
built_epoch="$(image_epoch || echo 0)"

if [ "${built_epoch:-0}" = "0" ]; then
  red "the api container is not running. Start it with: cd server && docker compose up -d"
  exit 1
fi

if [ "${source_epoch:-0}" -le "$built_epoch" ]; then
  green "up to date — the running container was built after the last source change"
  exit 0
fi

age=$(( (source_epoch - built_epoch) / 60 ))
dim "==> source is ${age} minute(s) newer than the running image"

if $CHECK_ONLY; then
  red "STALE: the running server does not have the current code."
  red "Run ./scripts/deploy.sh"
  exit 1
fi

dim "==> rebuilding"
(cd "$SERVER" && docker compose build api)

dim "==> restarting"
(cd "$SERVER" && docker compose up -d api)

dim "==> waiting for health"
for _ in $(seq 1 45); do
  status="$(docker inspect --format='{{.State.Health.Status}}' warden-api-1 2>/dev/null || echo missing)"
  [ "$status" = "healthy" ] && break
  sleep 2
done

if [ "${status:-}" != "healthy" ]; then
  red "the container did not become healthy (last status: ${status:-unknown})"
  (cd "$SERVER" && docker compose logs api --tail 30)
  exit 1
fi

# Re-check rather than assuming the rebuild took. A Docker layer cache miss is silent,
# and "I deployed it" is exactly the belief this script exists to test.
new_built="$(image_epoch || echo 0)"
if [ "${new_built:-0}" -lt "${source_epoch:-0}" ]; then
  red "the image still predates the source — the rebuild did not take"
  exit 1
fi

green "deployed — the running container has the current code"
