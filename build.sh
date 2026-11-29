#!/bin/bash
set -euo pipefail
ROOT="$(cd "$(dirname "$0")" && pwd)"
SDK="${ANDROID_HOME:-$HOME/Library/Android/sdk}"
JDK="${JAVA_HOME:-$(/usr/libexec/java_home)}"
TOOLS="$SDK/build-tools/36.0.0"
ANDROID="$SDK/platforms/android-37.0/android.jar"
BUILD="$ROOT/work/build-macos"
mkdir -p "$BUILD/classes" "$BUILD/dex" "$ROOT/outputs"
find "$ROOT/app/src/main/java" -name '*.java' > "$BUILD/sources.txt"
"$JDK/bin/javac" -encoding UTF-8 --release 8 -classpath "$ANDROID" -d "$BUILD/classes" @"$BUILD/sources.txt"
"$JDK/bin/jar" cf "$BUILD/classes.jar" -C "$BUILD/classes" .
"$JDK/bin/java" -cp "$TOOLS/lib/d8.jar" com.android.tools.r8.D8 --min-api 26 --lib "$ANDROID" --output "$BUILD/dex" "$BUILD/classes.jar"
"$TOOLS/aapt2" link -o "$BUILD/unsigned.apk" --manifest "$ROOT/app/src/main/AndroidManifest.xml" -I "$ANDROID" --min-sdk-version 26 --target-sdk-version 32
"$JDK/bin/jar" uf "$BUILD/unsigned.apk" -C "$BUILD/dex" classes.dex
"$TOOLS/zipalign" -f -p 4 "$BUILD/unsigned.apk" "$BUILD/aligned.apk"
# Reuse the original signing key so the APK can update the installed Demo.
KEYSTORE="$ROOT/work/demo-signing.jks"
if [ ! -f "$KEYSTORE" ]; then
    "$JDK/bin/keytool" -genkeypair -keystore "$KEYSTORE" -storepass android -keypass android -alias demo -keyalg RSA -keysize 2048 -validity 3650 -dname 'CN=DiLink Speed Demo' -storetype JKS
fi
APK="$ROOT/outputs/byd-speed-demo.apk"
"$JDK/bin/java" -jar "$TOOLS/lib/apksigner.jar" sign --ks "$KEYSTORE" --ks-key-alias demo --ks-pass pass:android --key-pass pass:android --out "$APK" "$BUILD/aligned.apk"
"$JDK/bin/java" -jar "$TOOLS/lib/apksigner.jar" verify --verbose --print-certs "$APK"
"$TOOLS/zipalign" -c -p 4 "$APK"
(cd "$ROOT/outputs" && shasum -a 256 byd-speed-demo.apk > byd-speed-demo.apk.sha256)
echo "APK: $APK"
