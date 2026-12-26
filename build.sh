#!/usr/bin/env bash
# Build PriyoBD Chat APK without Gradle.
# Requires: JDK 17, Android SDK platform 34 + build-tools 34.0.0
#   export ANDROID_HOME=/path/to/android-sdk
set -euo pipefail
cd "$(dirname "$0")"

ANDROID_HOME="${ANDROID_HOME:-${ANDROID_SDK_ROOT:-$HOME/workspace/.cache/android-sdk}}"
BT="$ANDROID_HOME/build-tools/34.0.0"
PLATFORM="$ANDROID_HOME/platforms/android-34/android.jar"
# Some SDK layouts name the platform dir android-34-ext* etc.
if [ ! -f "$PLATFORM" ]; then
  PLATFORM="$(ls "$ANDROID_HOME"/platforms/*/android.jar | head -1)"
fi
SRC=app/src/main
BUILD=build
rm -rf "$BUILD/classes" "$BUILD/dex" "$BUILD/gen"
mkdir -p "$BUILD/classes" "$BUILD/dex" "$BUILD/gen"

echo "== resources =="
"$BT/aapt2" compile --dir "$SRC/res" -o "$BUILD/res.zip"
"$BT/aapt2" link -o "$BUILD/unsigned.apk" \
  -I "$PLATFORM" \
  --manifest "$SRC/AndroidManifest.xml" \
  --java "$BUILD/gen" \
  "$BUILD/res.zip"

echo "== compile =="
find "$SRC/java" "$BUILD/gen" -name '*.java' > "$BUILD/sources.txt"
javac -encoding UTF-8 -source 8 -target 8 -bootclasspath "$PLATFORM" \
  -d "$BUILD/classes" @"$BUILD/sources.txt" 2>/dev/null || \
javac -encoding UTF-8 --release 8 -cp "$PLATFORM" \
  -d "$BUILD/classes" @"$BUILD/sources.txt"

echo "== dex =="
"$BT/d8" --lib "$PLATFORM" --min-api 26 --output "$BUILD/dex" \
  $(find "$BUILD/classes" -name '*.class')

echo "== package =="
cp "$BUILD/unsigned.apk" "$BUILD/with-dex.apk"
(cd "$BUILD/dex" && zip -q ../with-dex.apk classes.dex)
"$BT/zipalign" -f 4 "$BUILD/with-dex.apk" "$BUILD/aligned.apk"

if [ ! -f "$BUILD/debug.keystore" ]; then
  keytool -genkeypair -keystore "$BUILD/debug.keystore" \
    -storepass android -keypass android -alias androiddebugkey \
    -keyalg RSA -keysize 2048 -validity 10000 \
    -dname "CN=PriyoBD Debug,O=PriyoBD,C=BD" >/dev/null 2>&1
fi

echo "== sign =="
"$BT/apksigner" sign --ks "$BUILD/debug.keystore" \
  --ks-pass pass:android --key-pass pass:android \
  --out "$BUILD/PriyoBD-Chat-v1.8.4.apk" "$BUILD/aligned.apk"
"$BT/apksigner" verify --verbose "$BUILD/PriyoBD-Chat-v1.8.4.apk" | head -5
"$BT/aapt" dump badging "$BUILD/PriyoBD-Chat-v1.8.4.apk" | head -5
ls -lh "$BUILD/PriyoBD-Chat-v1.8.4.apk"
