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
# Default: the projector. For a TV: OPENCAST_TV_NAME="A55U" ./build.sh
TV_NAME="${OPENCAST_TV_NAME:-}"
[[ "$TV_NAME" =~ ^[A-Za-z0-9\ ._-]*$ ]] || { echo "build.sh: use only letters, digits, space, . _ - in OPENCAST_TV_NAME" >&2; exit 1; }
if [ -n "$TV_NAME" ]; then NAME="$TV_NAME"; TV=true; APK="out/OpenCast-${TV_NAME// /_}.apk"
else NAME=Projector; TV=false; APK=out/OpenCast.apk; fi

for f in "$BT/aapt2" "$BT/d8" "$BT/zipalign" "$BT/apksigner" "$PLATFORM" "$JAVA_HOME/bin/javac" "$KEYSTORE" "$KEYPASS"; do
    [ -e "$f" ] || { echo "build.sh: missing $f" >&2; exit 1; }
done

rm -rf build
mkdir -p build/res build/gen build/classes build/dex out

mkdir -p build/gen/org/opencast/mediarenderer
cat > build/gen/org/opencast/mediarenderer/BuildInfo.java <<EOF
package org.opencast.mediarenderer;

final class BuildInfo {
    static final String NAME = "$NAME";
    static final boolean TV = $TV;
}
EOF
cp -R assets build/assets
if [ "$TV" = true ]; then
    python3 tools/tv_portal.py build/assets/portal/index.html "$NAME"
fi

echo "== resources"
"$BT/aapt2" compile --dir res -o build/res/compiled.zip
"$BT/aapt2" link -o build/base.apk -I "$PLATFORM" --manifest AndroidManifest.xml \
    --java build/gen -A build/assets --min-sdk-version 19 --target-sdk-version 28 build/res/compiled.zip

echo "== java"
find src build/gen -name '*.java' > build/sources.txt
javac --release 8 -Xlint:-options -cp "$PLATFORM" -d build/classes @build/sources.txt

echo "== dex"
find build/classes -name '*.class' > build/classes.txt
"$BT/d8" --release --min-api 19 --lib "$PLATFORM" --output build/dex @build/classes.txt

echo "== package"
cp build/base.apk build/unaligned.apk
(cd build/dex && zip -q -j ../unaligned.apk classes.dex)
"$BT/zipalign" -f 4 build/unaligned.apk build/aligned.apk
"$BT/apksigner" sign --ks "$KEYSTORE" --ks-pass "file:$KEYPASS" \
    --out "$APK" build/aligned.apk
rm -f "$APK.idsig"
"$BT/apksigner" verify "$APK"
ls -l "$APK"
echo "Built $APK  (install: adb -s <device-ip>:5555 install -r $APK)"
