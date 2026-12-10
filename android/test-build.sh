#!/bin/bash
# Builds Nook Test: the new look as an app of its own (package io.github.nookwebapp.nativeui.test, named Nook Test, with a violet icon),
# signed with the release key. It installs next to Nook and never touches it: no notifications (Nook already gets them), no passkeys
# (they belong to Nook's package), none of Nook's links, and it updates itself only from apk/nook-test.apk.
#
#   NOOK_KS=/path/to/release.jks NOOK_KS_PASS=... ./android/test-build.sh
#
# Each run is the next test build (apk/version-test.json counts them), so an installed Nook Test picks it up as an update.
# It only builds and copies: commit apk/nook-test.apk and apk/version-test.json yourself.
set -uo pipefail
cd "$(dirname "$0")/.." || exit 1
[ -n "${NOOK_KS:-}" ] && [ -n "${NOOK_KS_PASS:-}" ] || { echo "set NOOK_KS (the release key) and NOOK_KS_PASS first"; exit 1; }

prev=$(sed -n 's/.*"build":\([0-9]*\).*/\1/p' apk/version-test.json 2>/dev/null)
n=$(( ${prev:-0} + 1 ))
name=$(sed -n "s/.*versionName '\([0-9.]*\)'.*/\1/p" android/app/build.gradle)
base=$(sed -n 's/.*versionCode \([0-9]*\);.*/\1/p' android/app/build.gradle)
[ -n "$name" ] && [ -n "$base" ] || { echo "cannot read the version from android/app/build.gradle"; exit 1; }
code=$(( base * 1000 + n ))
echo "Nook Test build $n ($name, code $code)"

APK=android/app/build/outputs/apk/release/app-release.apk
rm -f $APK
LOG=$(mktemp)
(cd android && ./g.sh :app:assembleRelease -PnookTest=$n) > "$LOG" 2>&1
if grep -q "FAILURE\|^e: " "$LOG" || [ ! -f $APK ]; then echo "the build failed:"; grep "^e: \|What went wrong" -A3 "$LOG" | head -20; rm -f "$LOG"; exit 1; fi
rm -f "$LOG"

# it must be the test app, this version, and signed with the same key as Nook
SDK=$(sed -n 's/^sdk.dir=//p' android/local.properties)
AAPT=$(ls "$SDK"/build-tools/*/aapt2 | tail -1); AS=$(ls "$SDK"/build-tools/*/apksigner | tail -1)
pkg=$("$AAPT" dump badging $APK | sed -n "s/^package: name='\([^']*\)'.*/\1/p")
got=$("$AAPT" dump badging $APK | sed -n "s/.*versionCode='\([0-9]*\)'.*/\1/p" | head -1)
[ "$pkg" = "io.github.nookwebapp.nativeui.test" ] || { echo "the apk is $pkg, not Nook Test"; exit 1; }
[ "$got" = "$code" ] || { echo "the apk has version code $got, not $code"; exit 1; }
sig() { "$AS" verify --print-certs "$1" 2>&1 | sed -n 's/.*certificate SHA-256 digest: //p' | head -1; }
[ -n "$(sig $APK)" ] && [ "$(sig $APK)" = "$(sig apk/nook.apk)" ] || { echo "the apk is not signed with the same key as apk/nook.apk"; exit 1; }

cp $APK apk/nook-test.apk
printf '{"code":%s,"name":"%s","build":%s}\n' "$code" "$name" "$n" > apk/version-test.json
echo "ready: apk/nook-test.apk ($(du -h apk/nook-test.apk | cut -f1)), apk/version-test.json"
