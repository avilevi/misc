#!/usr/bin/env bash
#
# The Scanner test suite.
#
#   ./test.sh
#
# Plain JVM unit tests over the engine under `scan/`, which is deliberately free of Android
# types so no device and no Robolectric are involved. It runs in about ten seconds, which is
# the only reason it gets run — a suite that needs a phone is a suite that does not.
#
# What is *not* here, and cannot be: the camera, the storage, and every screen. Those are
# verified by using the app, with `probe.sh` to drive it.
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
# shellcheck source=/dev/null
source "$ROOT/env.sh"

exec "$ROOT/android/gradlew" --no-daemon -p "$ROOT/android" testDebugUnitTest --console=plain
