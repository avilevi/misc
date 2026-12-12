#!/usr/bin/env bash
# Build the signed phone and watch release APKs with a fresh build number.
set -euo pipefail
cd "$(dirname "$0")"
. ./env.sh

N=$(cat .build-number 2>/dev/null || echo 0)
N=$((N + 1))
echo "$N" > .build-number

BUILD_NUMBER=$N ./gradlew --no-daemon test :app:assembleRelease :wear:assembleRelease

mkdir -p dist
cp app/build/outputs/apk/release/app-release.apk dist/find-my-kids.apk
cp wear/build/outputs/apk/release/wear-release.apk dist/find-my-kids-watch.apk
echo "phone: dist/find-my-kids.apk"
echo "watch: dist/find-my-kids-watch.apk"
