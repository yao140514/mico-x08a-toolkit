#!/usr/bin/env bash
# Build the LSPosed module.
# Required env:
#   ANDROID_SDK   Android 9 SDK dir containing android.jar, aapt, zipalign,
#                 apksigner and lib/d8.jar
# Optional env:
#   JAVA8_HOME    JDK 8 bin dir (must support -source/-target 8)
#   KEYSTORE      signing keystore (default: ../tools/mico_mod.jks)
#   KS_PASS       keystore password (default: android)
#   KEY_ALIAS     key alias (default: mico_mod)
#   KEY_PASS      key password (default: same as KS_PASS)
set -euo pipefail

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")" && pwd)"
SDK="${ANDROID_SDK:?set ANDROID_SDK to the Android SDK directory}"
ANDROID_JAR="$SDK/android.jar"
KEYSTORE="${KEYSTORE:-$ROOT/../tools/mico_mod.jks}"
KS_PASS="${KS_PASS:-android}"
KEY_ALIAS="${KEY_ALIAS:-mico_mod}"
KEY_PASS="${KEY_PASS:-$KS_PASS}"
APK_NAME="${APK_NAME:-MicoHook-2.0.2.apk}"

if [ -n "${JAVA8_HOME:-}" ]; then
    export PATH="$JAVA8_HOME:$PATH"
fi
JAVAC="${JAVAC:-javac}"
JAVA="${JAVA:-java}"
OUT="$ROOT/build"

rm -rf "$OUT"
mkdir -p "$OUT/stubs" "$OUT/classes" "$OUT/dex" "$OUT/apk"

echo "== compile stubs =="
find "$ROOT/stubs" -name '*.java' > "$OUT/stubs.txt"
"$JAVAC" -source 8 -target 8 -bootclasspath "$ANDROID_JAR" \
    -d "$OUT/stubs" @"$OUT/stubs.txt"

echo "== compile module =="
find "$ROOT/src" -name '*.java' > "$OUT/src.txt"
"$JAVAC" -source 8 -target 8 -bootclasspath "$ANDROID_JAR" \
    -classpath "$OUT/stubs" -d "$OUT/classes" @"$OUT/src.txt"

echo "== dex =="
find "$OUT/classes" -name '*.class' > "$OUT/classes.txt"
"$JAVA" -cp "$SDK/lib/d8.jar" com.android.tools.r8.D8 \
    --min-api 26 --lib "$ANDROID_JAR" --output "$OUT/dex" $(cat "$OUT/classes.txt")

echo "== package =="
"$SDK/aapt" package -f -M "$ROOT/AndroidManifest.xml" -S "$ROOT/res" \
    -I "$ANDROID_JAR" -F "$OUT/apk/unsigned.apk"
cp "$OUT/dex/classes.dex" "$OUT/apk/classes.dex"
mkdir -p "$OUT/apk/assets"
cp "$ROOT/assets/xposed_init" "$OUT/apk/assets/xposed_init"
(
    cd "$OUT/apk"
    "$SDK/aapt" add -f unsigned.apk classes.dex
    "$SDK/aapt" add -f unsigned.apk assets/xposed_init
)

echo "== sign =="
"$SDK/zipalign" -f 4 "$OUT/apk/unsigned.apk" "$OUT/apk/aligned.apk"
"$SDK/apksigner" sign \
    --ks "$KEYSTORE" \
    --ks-key-alias "$KEY_ALIAS" \
    --ks-pass "pass:$KS_PASS" \
    --key-pass "pass:$KEY_PASS" \
    --out "$ROOT/$APK_NAME" \
    "$OUT/apk/aligned.apk"
"$SDK/apksigner" verify --verbose "$ROOT/$APK_NAME"

echo "== result =="
ls -lh "$ROOT/$APK_NAME"
sha256sum "$ROOT/$APK_NAME"
