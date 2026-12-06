#!/usr/bin/env bash
#
# Build the Wear OS APK and publish it beside the phone's.
#
# The watch APK must be signed with the **same release key as the phone**. The Wearable
# Data Layer matches the two apps by applicationId *and* signing certificate, and when
# they differ it fails silently — no error, no log, messages just never arrive. This
# script refuses to publish a watch build whose certificate does not match the published
# phone APK.
#
# The watch keeps its own version counter. Bumping the phone's .build-number because a
# watch was rebuilt would make every phone take an update it does not need.
#
# Usage:  cd android/warden && ./build-watch.sh
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
cd "$SCRIPT_DIR"

# shellcheck source=/dev/null
source ./env.sh

KEY_PROPS="${HOME}/.android-keys/warden-keystore.properties"
if [ ! -f "$KEY_PROPS" ]; then
    echo "!! Signing credentials not found at $KEY_PROPS" >&2
    echo "!! A debug-signed watch APK will not exchange data with the release phone app." >&2
    exit 1
fi
# shellcheck source=/dev/null
source "$KEY_PROPS"
export KEYSTORE_PATH KEYSTORE_PASSWORD KEY_ALIAS

COUNTER="$SCRIPT_DIR/.watch-build-number"
DOWNLOADS_DIR="$SCRIPT_DIR/../../server/downloads"
APK_SRC="$SCRIPT_DIR/wear/build/outputs/apk/release/wear-release.apk"
PHONE_APK="$DOWNLOADS_DIR/app-release.apk"
BUILD_TOOLS="$ANDROID_HOME/build-tools/36.0.0"

prev="$(tr -d '[:space:]' < "$COUNTER" 2>/dev/null || echo 0)"
[ -z "$prev" ] && prev=0
build_num=$((prev + 1))
version_name="1.${build_num}"

echo "==> Building Wear OS APK  versionCode=$build_num  versionName=$version_name"
WATCH_BUILD_NUMBER="$build_num" ./gradlew --no-daemon :wear:assembleRelease

if [ ! -f "$APK_SRC" ]; then
    echo "!! Build reported success but no APK at: $APK_SRC" >&2
    exit 1
fi

echo "==> Verifying signature"
"$BUILD_TOOLS/apksigner" verify --print-certs "$APK_SRC" | head -4

echo "==> Verifying package and manifest"
"$BUILD_TOOLS/aapt2" dump badging "$APK_SRC" \
    | grep -E "^package:|sdkVersion|targetSdkVersion" | head -4
"$BUILD_TOOLS/aapt2" dump xmltree --file AndroidManifest.xml "$APK_SRC" \
    | grep -E 'foregroundServiceType|hardware.type.watch' | head -4

# ── The certificate must match the phone's ─────────────────────────────────
#
# This is the check that turns the Data Layer's silent failure into a build error.
# Compare against the *published* phone APK, which is what is installed on the parent's
# phone, rather than a local debug build.
if [ -f "$PHONE_APK" ]; then
    watch_cert="$("$BUILD_TOOLS/apksigner" verify --print-certs "$APK_SRC" \
        | grep 'certificate SHA-256' | head -1 | awk '{print $NF}')"
    phone_cert="$("$BUILD_TOOLS/apksigner" verify --print-certs "$PHONE_APK" \
        | grep 'certificate SHA-256' | head -1 | awk '{print $NF}')"

    if [ "$watch_cert" != "$phone_cert" ]; then
        echo "!! The watch and phone signing certificates differ." >&2
        echo "!! The Wearable Data Layer will silently drop every message." >&2
        echo "   watch: $watch_cert" >&2
        echo "   phone: $phone_cert" >&2
        exit 1
    fi
    echo "==> Certificate matches the published phone APK"
else
    echo "!! No published phone APK at $PHONE_APK — could not compare certificates." >&2
    echo "!! Verify by hand that the watch is signed with the phone's release key." >&2
fi

# ── Publish ─────────────────────────────────────────────────────────────────
mkdir -p "$DOWNLOADS_DIR"
cp -f "$APK_SRC" "$DOWNLOADS_DIR/warden-watch.apk"

build_date="$(date -u +'%Y-%m-%dT%H:%M:%SZ')"
cat > "$DOWNLOADS_DIR/watch-version.json" <<EOF
{
  "versionCode": $build_num,
  "versionName": "$version_name",
  "buildDate": "$build_date"
}
EOF

echo "$build_num" > "$COUNTER"

apk_size="$(du -h "$DOWNLOADS_DIR/warden-watch.apk" | cut -f1)"
echo ""
echo "==> Published:"
echo "      $DOWNLOADS_DIR/warden-watch.apk   ($apk_size)"
echo "      $DOWNLOADS_DIR/watch-version.json"
echo ""
echo "    Served at https://child.nvlf.uk/downloads/warden-watch.apk"
echo ""
echo "    Install: the build machine may not reach the watch. Push the APK to the"
echo "    phone and install from its Termux over wireless debugging:"
echo "      adb connect <watch-ip>:<port>"
echo "      adb -s <watch-ip>:<port> install -r warden-watch.apk"
echo "    The watch's wireless-debugging port rotates; re-pairing is needed after a reset."
echo ""
echo "    Remember: a debug phone build pairs only with a debug watch build (both use"
echo "    the debug key and the .debug applicationId)."
