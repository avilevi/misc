#!/usr/bin/env bash
#
# Build Scanner.
#
#   ./build.sh                    debug APK
#   ./build.sh --install          debug APK, then install it on the connected device
#   ./build.sh release            release APK
#   ./build.sh release --install  both
#
# Debug by default, and that is deliberate rather than lazy. This app has no server and no
# distribution channel — it is verified by putting it on the phone and using it, which is
# what the debug build is for, and what `probe.sh` drives. A release build is here for the
# day a signed one is wanted, and it is unsigned until a keystore exists in
# ~/.android-keys/; `apksigner verify` will say so, which is better than a script that
# quietly produces something the phone refuses.
#
# This only builds (and optionally installs). It does not touch git.
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
cd "$SCRIPT_DIR"

# shellcheck source=/dev/null
source ./env.sh

MODE="debug"
INSTALL=0
for arg in "$@"; do
    case "$arg" in
        debug|release) MODE="$arg" ;;
        --install)     INSTALL=1 ;;
        *) echo "unknown argument: $arg" >&2; sed -n '2,10p' "$0"; exit 1 ;;
    esac
done

# The version is not published anywhere — there is no updater in this app — but the fields
# are wired so that the day there is one, versionCode has been monotonic since the first
# build rather than needing to be invented then.
VERSION_MAJOR="${VERSION_MAJOR:-1}"
BUILD_NUMBER_FILE="$SCRIPT_DIR/.build-number"
prev="$(tr -d '[:space:]' < "$BUILD_NUMBER_FILE" 2>/dev/null || echo 0)"
[ -z "$prev" ] && prev=0
build_num=$((prev + 1))

TASK="assembleDebug"
[ "$MODE" = "release" ] && TASK="assembleRelease"

echo "==> Building $MODE  versionCode=$build_num  versionName=$VERSION_MAJOR.$build_num"
BUILD_NUMBER="$build_num" VERSION_MAJOR="$VERSION_MAJOR" ./android/gradlew --no-daemon -p android "$TASK"

APK="$SCRIPT_DIR/android/app/build/outputs/apk/$MODE/app-$MODE.apk"
if [ ! -f "$APK" ]; then
    echo "!! Build reported success but no APK at $APK" >&2
    exit 1
fi

BUILD_TOOLS="$ANDROID_HOME/build-tools/36.0.0"
echo "==> Verifying"
"$BUILD_TOOLS/aapt2" dump badging "$APK" 2>/dev/null \
    | grep -E "^package|uses-permission" | head -6 || true

# Only persist the counter once the build actually produced something.
echo "$build_num" > "$BUILD_NUMBER_FILE"

APK_SIZE="$(du -h "$APK" | cut -f1)"
echo ""
echo "==> Built: $APK  ($APK_SIZE)"

if [ "$MODE" = "release" ]; then
    if "$BUILD_TOOLS/apksigner" verify --print-certs "$APK" >/dev/null 2>&1; then
        "$BUILD_TOOLS/apksigner" verify --print-certs "$APK" | head -3
    else
        echo ""
        echo "!! This release APK is UNSIGNED and the phone will refuse to install it."
        echo "!! Create ~/.android-keys/scanner-release.jks and a matching"
        echo "!! scanner-keystore.properties exporting KEYSTORE_PATH / KEYSTORE_PASSWORD /"
        echo "!! KEY_ALIAS, then add a signingConfig to app/build.gradle.kts."
    fi
fi

if [ "$INSTALL" = "1" ]; then
    echo ""
    exec "$SCRIPT_DIR/probe.sh" install --apk "$APK"
fi
