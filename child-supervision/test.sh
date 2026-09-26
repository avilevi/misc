#!/usr/bin/env bash
#
# The Warden test suite.
#
#   ./test.sh              everything
#   ./test.sh server       server only
#   ./test.sh android      Android unit tests only
#   ./test.sh server:unit  server unit tests only
#
# Run this before committing. It is the thing that catches a change breaking something
# three milestones away from where you were working.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
SERVER="$ROOT/server"
ANDROID="$ROOT/android/warden"
WHAT="${1:-all}"

# Postgres needs the dev override to publish its loopback port. Bringing the stack up
# WITHOUT it silently drops that mapping and the tests then fail with "can't reach
# database server" — which reads like a code problem and is not one. This script always
# passes both files so that cannot happen.
COMPOSE=(docker compose -f "$SERVER/docker-compose.yml" -f "$SERVER/docker-compose.dev.yml")

red()  { printf '\033[31m%s\033[0m\n' "$*"; }
green(){ printf '\033[32m%s\033[0m\n' "$*"; }
dim()  { printf '\033[2m%s\033[0m\n' "$*"; }

# ── Database ─────────────────────────────────────────────────────────────────
prepare_database() {
  if [ ! -f "$SERVER/.env" ]; then
    red "server/.env is missing. Copy server/.env.example to server/.env and fill it in."
    exit 1
  fi

  dim "==> ensuring postgres is up (with the dev override, so the test port is published)"
  (cd "$SERVER" && "${COMPOSE[@]}" up -d postgres >/dev/null)

  for _ in $(seq 1 40); do
    status="$(docker inspect --format='{{.State.Health.Status}}' warden-postgres-1 2>/dev/null || echo missing)"
    [ "$status" = "healthy" ] && break
    sleep 1
  done

  if [ "${status:-}" != "healthy" ]; then
    red "postgres did not become healthy (last status: ${status:-unknown})"
    exit 1
  fi

  local pgpass host_port
  pgpass="$(grep '^POSTGRES_PASSWORD=' "$SERVER/.env" | cut -d'"' -f2)"
  host_port="$(grep '^TEST_DB_PORT=' "$SERVER/.env" 2>/dev/null | cut -d'"' -f2 || true)"
  host_port="${host_port:-5433}"
  TEST_URL="postgresql://warden:${pgpass}@127.0.0.1:${host_port}/warden_test"

  dim "==> ensuring warden_test exists and is migrated"
  if ! (cd "$SERVER" && docker compose exec -T postgres \
        psql -U warden -d warden -tc "SELECT 1 FROM pg_database WHERE datname='warden_test'" | grep -q 1); then
    (cd "$SERVER" && docker compose exec -T postgres \
      psql -U warden -d warden -c "CREATE DATABASE warden_test" >/dev/null)
  fi

  (cd "$SERVER" && DATABASE_URL="$TEST_URL" npx prisma migrate deploy >/dev/null 2>&1) || {
    red "could not apply migrations to the test database"
    exit 1
  }
}

# ── Server ───────────────────────────────────────────────────────────────────
run_server() {
  local scope="${1:-}"
  prepare_database

  if [ ! -d "$SERVER/node_modules" ]; then
    dim "==> installing server dependencies"
    (cd "$SERVER" && npm install --no-audit --no-fund >/dev/null)
  fi

  dim "==> server tests${scope:+ ($scope)}"
  (cd "$SERVER" && npm run "test${scope:+:$scope}")
}

# ── Android ──────────────────────────────────────────────────────────────────
run_android() {
  dim "==> Android unit tests"
  if [ ! -x "$ANDROID/gradlew" ]; then
    red "no gradle wrapper at $ANDROID/gradlew"
    exit 1
  fi
  (cd "$ANDROID" && ./gradlew --no-daemon testDebugUnitTest --console=plain -q)
}

case "$WHAT" in
  all)           run_server "" && echo && run_android ;;
  server)        run_server "" ;;
  server:unit)   run_server "unit" ;;
  server:integration) run_server "integration" ;;
  android)       run_android ;;
  *)
    red "unknown target: $WHAT"
    echo "usage: $0 [all|server|server:unit|server:integration|android]"
    exit 1
    ;;
esac

echo
green "✓ $WHAT passed"

# ── Is what you just tested what is actually running? ────────────────────────
#
# Tests run against source; the deployment runs an image. A green suite says nothing
# about what is serving requests, and this has twice produced a feature that simply did
# not happen with no error anywhere. Said loudly at the end of every run, because the
# moment after the tests pass is exactly when it is worth knowing.
if [ -x "$ROOT/scripts/deploy.sh" ]; then
  echo
  if ! "$ROOT/scripts/deploy.sh" --check; then
    echo
    red "The suite passed, but the running server is older than the code you tested."
  fi
fi
