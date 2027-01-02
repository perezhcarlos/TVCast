#!/bin/bash
# Builds build/phone/share.apk, the app for Android phones. build.sh puts it into the receiver, whose
# web page offers it. Needs the Android SDK package "platforms;android-34".
set -euo pipefail
cd "$(dirname "$0")"
SDK="${ANDROID_SDK_ROOT:-/opt/homebrew/share/android-commandlinetools}"
BT="$SDK/build-tools/34.0.0"
PLATFORM="$SDK/platforms/android-34/android.jar"
[ -f "$PLATFORM" ] || { echo "missing $PLATFORM (sdkmanager 'platforms;android-34')" >&2; exit 1; }
JAVA_HOME="${OPENCAST_JAVA_HOME:-/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home}"
export JAVA_HOME PATH="$JAVA_HOME/bin:$PATH"
SIGNING="${OPENCAST_SIGNING:-../Projector/OpenCast/signing}"
B=build/phone
rm -rf "$B"
mkdir -p "$B/classes" "$B/dex"
"$BT/aapt2" compile --dir phone/res -o "$B/res.zip"
"$BT/aapt2" link -o "$B/unaligned.apk" -I "$PLATFORM" --manifest phone/AndroidManifest.xml "$B/res.zip"
find phone/src -name '*.java' > "$B/sources.txt"
javac --release 8 -Xlint:-options -cp "$PLATFORM" -d "$B/classes" @"$B/sources.txt"
find "$B/classes" -name '*.class' > "$B/classes.txt"
"$BT/d8" --release --min-api 21 --lib "$PLATFORM" --output "$B/dex" @"$B/classes.txt"
(cd "$B/dex" && zip -q ../unaligned.apk classes.dex)
"$BT/zipalign" -f 4 "$B/unaligned.apk" "$B/aligned.apk"
"$BT/apksigner" sign --ks "$SIGNING/opencast.jks" --ks-pass "file:$SIGNING/keystore.pass" --out "$B/share.apk" "$B/aligned.apk"
rm -f "$B/share.apk.idsig"
"$BT/apksigner" verify "$B/share.apk"
ls -l "$B/share.apk"
