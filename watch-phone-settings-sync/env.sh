#!/usr/bin/env bash
# Source this before building: . ./env.sh
export JAVA_HOME=/home/avil/java/jdk-17.0.19+10
export ANDROID_HOME=/home/avil/android-sdk
export PATH="$JAVA_HOME/bin:$ANDROID_HOME/platform-tools:$ANDROID_HOME/build-tools/36.0.0:$PATH"

# The release keystore lives outside the repo on purpose. Both the phone and the watch
# APK must be signed by it; the Wearable Data Layer checks the certificate.
if [ -f "$HOME/.android-keys/settings-sync-keystore.properties" ]; then
    set -a
    . "$HOME/.android-keys/settings-sync-keystore.properties"
    set +a
fi
