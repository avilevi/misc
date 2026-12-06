#!/usr/bin/env bash
# Build both signed release APKs with a fresh build number.
set -euo pipefail
cd "$(dirname "$0")"
. ./env.sh

N=$(cat .build-number 2>/dev/null || echo 0)
N=$((N + 1))
echo "$N" > .build-number

BUILD_NUMBER=$N ./gradlew --no-daemon test assembleRelease
echo "phone: app/build/outputs/apk/release/app-release.apk"
echo "watch: wear/build/outputs/apk/release/wear-release.apk"
