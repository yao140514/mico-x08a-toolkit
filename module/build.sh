#!/bin/bash
set -e

ROOT=/workspace/rev/xposed
SDK=/workspace/rev/sdk/android-9
ANDROID_JAR=$SDK/android.jar
JAVA8=/root/.local/share/mise/installs/java/temurin-8/bin
export PATH="$JAVA8:$PATH"
OUT=$ROOT/build

rm -rf "$OUT"
mkdir -p "$OUT/stubs" "$OUT/classes" "$OUT/dex" "$OUT/apk"

echo "== compile stubs =="
find "$ROOT/stubs" -name '*.java' > "$OUT/stubs.txt"
"$JAVA8/javac" -source 8 -target 8 -bootclasspath "$ANDROID_JAR" \
    -d "$OUT/stubs" @"$OUT/stubs.txt"

echo "== compile module =="
find "$ROOT/src" -name '*.java' > "$OUT/src.txt"
"$JAVA8/javac" -source 8 -target 8 -bootclasspath "$ANDROID_JAR" \
    -classpath "$OUT/stubs" -d "$OUT/classes" @"$OUT/src.txt"

echo "== dex =="
find "$OUT/classes" -name '*.class' > "$OUT/classes.txt"
"$JAVA8/java" -cp "$SDK/lib/d8.jar" com.android.tools.r8.D8 \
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
    --ks /workspace/rev/tools/mico_mod.jks \
    --ks-key-alias mico_mod \
    --ks-pass pass:android \
    --key-pass pass:android \
    --out "$ROOT/MicoHook-2.5.0.apk" \
    "$OUT/apk/aligned.apk"
"$SDK/apksigner" verify --verbose "$ROOT/MicoHook-2.5.0.apk"

echo "== result =="
ls -lh "$ROOT/MicoHook-2.5.0.apk"
sha256sum "$ROOT/MicoHook-2.5.0.apk"
