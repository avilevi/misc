#!/usr/bin/env bash
#
# Drive Scanner over adb.
#
#   ./probe.sh devices            what is connected
#   ./probe.sh install [--apk F]  install or refresh the app on the phone
#   ./probe.sh log                stream the app's logcat
#   ./probe.sh shot [file]        screenshot to /tmp (default: scanner-shot.png)
#   ./probe.sh pull <remote> <local>   pull a file out of the app's private storage
#   ./probe.sh ls                 what documents are on the device
#   ./probe.sh clear              wipe the app's data
#
# `ls` and `pull` are the two that matter while this is being tuned on a real phone: the
# interesting failures are in the engine, and the engine's inputs and outputs are files. A
# document's raw photograph is what the detector actually saw, and pulling it out is how a
# detection that looked wrong on screen gets reproduced as a unit test instead of a guess.
set -uo pipefail

SCRIPT_DIR="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
PKG=com.avilevi.scanner
TAG=Scanner

# Prefer the platform-tools from a sibling project — this app has no tools/ of its own and
# does not need one for a single binary.
ADB="${ADB:-}"
if [ -z "$ADB" ]; then
    for candidate in \
        "$SCRIPT_DIR/tools/platform-tools/adb" \
        "$HOME/android-sdk/platform-tools/adb" \
        "$(command -v adb 2>/dev/null || true)"
    do
        [ -x "$candidate" ] && { ADB="$candidate"; break; }
    done
fi

if [ -z "${ADB:-}" ] || [ ! -x "$ADB" ]; then
    echo "No adb found. Set ADB=/path/to/adb, or install platform-tools." >&2
    exit 1
fi

# One device at a time. Wireless debugging re-registers a phone under more than one entry
# (an mDNS name plus the explicit ip:port), and with two entries every command below fails
# with "more than one device" — which, with stderr redirected, looks like empty output.
pick_device() {
    local devices
    devices="$("$ADB" devices | awk 'NR>1 && $2=="device" {print $1}')"
    local count
    count="$(printf '%s\n' "$devices" | grep -c . || true)"
    if [ "$count" -eq 0 ]; then
        echo "NO DEVICE — connect over wireless debugging (the port rotates) or USB." >&2
        return 1
    fi
    if [ "$count" -gt 1 ]; then
        echo "$devices" | head -1
        return 0
    fi
    printf '%s\n' "$devices"
}

DEV=""
need_device() {
    DEV="$(pick_device)" || exit 1
}

APK="$SCRIPT_DIR/android/app/build/outputs/apk/debug/app-debug.apk"

case "${1:-}" in
    devices)
        "$ADB" devices -l
        ;;

    install)
        shift
        if [ "${1:-}" = "--apk" ]; then
            APK="$2"
        fi
        [ -f "$APK" ] || { echo "No APK at $APK — run ./build.sh first." >&2; exit 1; }
        need_device
        "$ADB" -s "$DEV" install -r "$APK"
        echo ""
        echo "Installed. Open Scanner on the phone and scan something."
        ;;

    log)
        need_device
        "$ADB" -s "$DEV" logcat -c 2>/dev/null || true
        exec "$ADB" -s "$DEV" logcat -s "$TAG" ScanLibrary PageProcessor CaptureScreen AndroidRuntime:E
        ;;

    shot)
        need_device
        out="${2:-/tmp/scanner-shot.png}"
        "$ADB" -s "$DEV" exec-out screencap -p > "$out"
        echo "$out"
        ;;

    ls)
        need_device
        "$ADB" -s "$DEV" shell run-as "$PKG" find files/scans -type f 2>/dev/null \
            || echo "Could not read the app's storage — is the app a debug build, and installed?"
        ;;

    pull)
        need_device
        remote="${2:?usage: probe.sh pull <remote-path> <local-path>}"
        local_path="${3:?usage: probe.sh pull <remote-path> <local-path>}"
        # `run-as` reads the app's private directory without root, which only works for a
        # debuggable build — one more reason the debug APK is the one that gets used.
        "$ADB" -s "$DEV" exec-out run-as "$PKG" cat "$remote" > "$local_path"
        echo "$local_path"
        ;;

    clear)
        need_device
        "$ADB" -s "$DEV" shell pm clear "$PKG"
        ;;

    *)
        sed -n '2,16p' "$0"
        exit 1
        ;;
esac
