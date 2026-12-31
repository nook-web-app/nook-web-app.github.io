#!/bin/bash
# The Android app's own code against the pretend server. First: cd android && ./g.sh :app:bundleDebugClassesToRuntimeJar :app:compileDebugUnitTestKotlin
# tests/stress/android.sh <class path of the unit tests> [part of a scenario's name]
set -e; cd "$(dirname "$0")"; D=$(mktemp -d); trap 'kill $N 2>/dev/null; rm -rf "$D"' EXIT
openssl req -x509 -newkey rsa:2048 -nodes -days 2 -keyout "$D/key.pem" -out "$D/cert.pem" -subj /CN=dekvjxjwjknfydswkihy.supabase.co -addext subjectAltName=DNS:dekvjxjwjknfydswkihy.supabase.co 2>/dev/null
keytool -importcert -noprompt -alias t -file "$D/cert.pem" -keystore "$D/t.p12" -storetype PKCS12 -storepass pretend >/dev/null 2>&1
node serve.js "$D" > "$D/port" & N=$!; for i in $(seq 50); do [ -s "$D/port" ] && break; sleep 0.1; done
env -u JAVA_TOOL_OPTIONS NOOK_PRETEND=$(cat "$D/port") NOOK_ONLY="$2" java -Djavax.net.ssl.trustStore="$D/t.p12" -Djavax.net.ssl.trustStorePassword=pretend -cp "$1" org.junit.runner.JUnitCore io.github.nookwebapp.native_ui.PretendTest 2>&1 | grep -vE '^\s+at '
