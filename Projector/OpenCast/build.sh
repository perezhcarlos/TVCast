#!/bin/bash
# Builds out/OpenCast.apk without Gradle:
#   aapt2 compile/link -> javac --release 8 -> d8 -> zipalign -> apksigner
# Re-runnable; everything it generates lives in build/ and out/.
set -euo pipefail
cd "$(dirname "$0")"

SDK="${ANDROID_SDK_ROOT:-/opt/homebrew/share/android-commandlinetools}"
BT="$SDK/build-tools/34.0.0"
PLATFORM="$SDK/platforms/android-28/android.jar"
JAVA_HOME="${OPENCAST_JAVA_HOME:-/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home}"
export JAVA_HOME PATH="$JAVA_HOME/bin:$PATH"
KEYSTORE=signing/opencast.jks
KEYPASS=signing/keystore.pass

for f in "$BT/aapt2" "$BT/d8" "$BT/zipalign" "$BT/apksigner" "$PLATFORM" "$JAVA_HOME/bin/javac" "$KEYSTORE" "$KEYPASS"; do
    [ -e "$f" ] || { echo "build.sh: missing $f" >&2; exit 1; }
done

rm -rf build
mkdir -p build/res build/gen build/classes build/dex out

echo "== resources"
"$BT/aapt2" compile --dir res -o build/res/compiled.zip
"$BT/aapt2" link -o build/base.apk -I "$PLATFORM" --manifest AndroidManifest.xml \
    --java build/gen -A assets --min-sdk-version 21 --target-sdk-version 28 build/res/compiled.zip

echo "== java"
find src build/gen -name '*.java' > build/sources.txt
javac --release 8 -Xlint:-options -cp "$PLATFORM" -d build/classes @build/sources.txt

echo "== dex"
find build/classes -name '*.class' > build/classes.txt
"$BT/d8" --release --min-api 21 --lib "$PLATFORM" --output build/dex @build/classes.txt

echo "== package"
cp build/base.apk build/unaligned.apk
(cd build/dex && zip -q -j ../unaligned.apk classes.dex)
"$BT/zipalign" -f 4 build/unaligned.apk build/aligned.apk
"$BT/apksigner" sign --ks "$KEYSTORE" --ks-pass "file:$KEYPASS" \
    --out out/OpenCast.apk build/aligned.apk
rm -f out/OpenCast.apk.idsig
"$BT/apksigner" verify out/OpenCast.apk
ls -l out/OpenCast.apk
echo "Built out/OpenCast.apk  (install: adb -s 192.168.1.28:5555 install -r out/OpenCast.apk)"
