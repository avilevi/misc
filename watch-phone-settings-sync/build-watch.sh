#!/usr/bin/env bash
# The watch-manager's entry point for `watchctl build settings-sync`.
# Bumps the shared build number, sources the toolchain/keystore env, and builds only
# the watch APK.
set -euo pipefail
cd "$(dirname "$0")"
. ./env.sh

N=$(cat .build-number 2>/dev/null || echo 0)
N=$((N + 1))
echo "$N" > .build-number

BUILD_NUMBER=$N ./gradlew --no-daemon :wear:assembleRelease
echo "wear/build/outputs/apk/release/wear-release.apk versionCode $N"
