#!/usr/bin/env bash
#
# Build the Warden release APK and publish it to ../../server/downloads/.
#
# Warden does not use GitHub Releases. The server serves its own APK, and the app checks
# <serverUrl>/downloads/version.json against its own versionCode — the same arrangement
# as NovaLife, which replaced GitHub Releases with self-hosting for exactly these
# reasons: one artifact works for every instance, no token for a private repo, and the
# update path stays inside infrastructure we control.
#
# The Android app compares versionCodes, so the number produced here MUST increase
# monotonically. A local counter in .build-number guarantees that; a CI run number could
# not, because this build is not run in CI.
#
# Git is left alone: this only builds and publishes. Commit the bumped .build-number
# yourself, as its own commit.
#
# Usage:  cd android/warden && ./build-and-publish.sh
set -euo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
cd "$SCRIPT_DIR"

# shellcheck source=/dev/null
source ./env.sh

# Signing credentials live outside the repo. See ~/.android-keys/warden-keystore.properties.
KEY_PROPS="${HOME}/.android-keys/warden-keystore.properties"
if [ -f "$KEY_PROPS" ]; then
    # shellcheck source=/dev/null
    source "$KEY_PROPS"
    export KEYSTORE_PATH KEYSTORE_PASSWORD KEY_ALIAS
else
    echo "!! Signing credentials not found at $KEY_PROPS" >&2
    echo "!! The release APK would be unsigned and refuse to install." >&2
    exit 1
fi

VERSION_MAJOR="${VERSION_MAJOR:-1}"
BUILD_NUMBER_FILE="$SCRIPT_DIR/.build-number"
DOWNLOADS_DIR="$SCRIPT_DIR/../../server/downloads"
APK_SRC="$SCRIPT_DIR/app/build/outputs/apk/release/app-release.apk"

# ── Bump the monotonic build number ─────────────────────────────────────────
prev="$(tr -d '[:space:]' < "$BUILD_NUMBER_FILE" 2>/dev/null || echo 0)"
[ -z "$prev" ] && prev=0
build_num=$((prev + 1))
version_name="${VERSION_MAJOR}.${build_num}"

# Guard against publishing a downgrade, which would silently fail to install on a phone
# that already has a newer build — check the number the SERVER is actually serving, not
# just the local counter, since the two can drift if a publish was rolled back.
live="$(curl -fsS --max-time 10 "https://child.nvlf.uk/downloads/version.json" 2>/dev/null \
    | grep -o '"versionCode":[0-9]*' | grep -o '[0-9]*' || echo 0)"
if [ "${live:-0}" -ge "$build_num" ]; then
    echo "==> Local counter is $prev but the server serves $live — catching up."
    build_num=$((live + 1))
    version_name="${VERSION_MAJOR}.${build_num}"
fi

echo "==> Building release APK  versionCode=$build_num  versionName=$version_name"

BUILD_NUMBER="$build_num" VERSION_MAJOR="$VERSION_MAJOR" ./gradlew --no-daemon assembleRelease

if [ ! -f "$APK_SRC" ]; then
    echo "!! Build reported success but no APK at: $APK_SRC" >&2
    exit 1
fi

# ── Verify before publishing ────────────────────────────────────────────────
# An unsigned or wrongly-signed APK installs over nothing, and the failure only shows up
# on the child's phone. Catching it here is much cheaper.
BUILD_TOOLS="$ANDROID_HOME/build-tools/36.0.0"
echo "==> Verifying signature"
"$BUILD_TOOLS/apksigner" verify --print-certs "$APK_SRC" | head -4

echo "==> Verifying manifest"
"$BUILD_TOOLS/aapt2" dump xmltree --file AndroidManifest.xml "$APK_SRC" \
    | grep -E 'versionCode|foregroundServiceType' | head -4

# ── Publish ─────────────────────────────────────────────────────────────────
mkdir -p "$DOWNLOADS_DIR"
cp -f "$APK_SRC" "$DOWNLOADS_DIR/app-release.apk"

build_date="$(date -u +'%Y-%m-%dT%H:%M:%SZ')"
cat > "$DOWNLOADS_DIR/version.json" <<EOF
{
  "versionCode": $build_num,
  "versionName": "$version_name",
  "buildDate": "$build_date"
}
EOF

# Persist the counter only after a fully successful build + publish, so a failure here
# doesn't burn a version number.
echo "$build_num" > "$BUILD_NUMBER_FILE"

apk_size="$(du -h "$DOWNLOADS_DIR/app-release.apk" | cut -f1)"
echo ""
echo "==> Published:"
echo "      $DOWNLOADS_DIR/app-release.apk   ($apk_size)"
echo "      $DOWNLOADS_DIR/version.json      (v$version_name, $build_date)"
echo ""
echo "    Served at https://child.nvlf.uk/downloads/ once the tunnel is live."
echo "    Reminder: commit the bumped .build-number as its own commit."
