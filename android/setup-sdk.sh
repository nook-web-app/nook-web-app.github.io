#!/bin/bash
# Installs the Android SDK pieces the native app needs (platform 34, build tools 34.0.0) when the machine has none.
# Safe to run again: it only downloads what is missing. Takes about 3 minutes.
#
#   ./android/setup-sdk.sh                 installs into $ANDROID_HOME, or ~/android-sdk
#   export ANDROID_HOME=~/android-sdk      then build with ./android/release.sh (see CLAUDE.md)
set -euo pipefail
SDK=${ANDROID_HOME:-$HOME/android-sdk}
TOOLS_ZIP=commandlinetools-linux-11076708_latest.zip
mkdir -p "$SDK/cmdline-tools"
if [ ! -x "$SDK/cmdline-tools/latest/bin/sdkmanager" ]; then
  tmp=$(mktemp -d)
  curl -fsSL -o "$tmp/clt.zip" "https://dl.google.com/android/repository/$TOOLS_ZIP"
  unzip -q "$tmp/clt.zip" -d "$tmp/x"
  rm -rf "$SDK/cmdline-tools/latest"
  mv "$tmp/x/cmdline-tools" "$SDK/cmdline-tools/latest"
  rm -rf "$tmp"
fi
yes | "$SDK/cmdline-tools/latest/bin/sdkmanager" --sdk_root="$SDK" --licenses >/dev/null 2>&1 || true
"$SDK/cmdline-tools/latest/bin/sdkmanager" --sdk_root="$SDK" "platforms;android-34" "build-tools;34.0.0" "platform-tools" 2>&1 | grep -v "Picked up" | tail -3
echo "SDK ready: export ANDROID_HOME=$SDK"
