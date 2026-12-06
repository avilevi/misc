#!/usr/bin/env bash
# Toolchain paths for this machine. Sourced by build.sh; also handy to source by hand
# before running ./gradlew. No shebang-to-run: this file is only ever sourced.
export JAVA_HOME=/home/avil/java/jdk-17.0.19+10
export ANDROID_HOME=/home/avil/android-sdk
export PATH="$JAVA_HOME/bin:$ANDROID_HOME/cmdline-tools/latest/bin:$ANDROID_HOME/platform-tools:$PATH"
