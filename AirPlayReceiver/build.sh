#!/bin/bash
# Builds OpenCast (AirPlay, DLNA and the web page): out/OpenCast-AirPlay.apk for the projector, or for a TV:
#   OPENCAST_TV_NAME="A55U" ./build.sh      -> out/OpenCast-AirPlay-A55U.apk
# ABIS="armeabi-v7a arm64-v8a" adds the emulator's. Run prepare.sh and build-native.sh first,
# and build-phone.sh again after a change in phone/.
set -euo pipefail
cd "$(dirname "$0")"
SDK="${ANDROID_SDK_ROOT:-/opt/homebrew/share/android-commandlinetools}"
BT="$SDK/build-tools/34.0.0"
PLATFORM="$SDK/platforms/android-28/android.jar"
JAVA_HOME="${OPENCAST_JAVA_HOME:-/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home}"
export JAVA_HOME PATH="$JAVA_HOME/bin:$PATH"
# The key of the first OpenCast. Never regenerate it: updates need the same key.
SIGNING="${OPENCAST_SIGNING:-../Projector/OpenCast/signing}"
ABIS="${ABIS:-armeabi-v7a}"
TV_NAME="${OPENCAST_TV_NAME:-}"
[[ "$TV_NAME" =~ ^[A-Za-z0-9\ ._-]*$ ]] || { echo "use only letters, digits, space, . _ - in OPENCAST_TV_NAME" >&2; exit 1; }
if [ -n "$TV_NAME" ]; then NAME="$TV_NAME"; TV=true; FPS="${FPS:-30}"; APK="out/OpenCast-AirPlay-${TV_NAME// /_}.apk"
else NAME=Projector; TV=false; FPS="${FPS:-60}"; APK=out/OpenCast-AirPlay.apk; fi
VERSION=$(sed -n 's/.*versionName="\([^"]*\)".*/\1/p' AndroidManifest.xml)

B=build/app
rm -rf "$B"
mkdir -p "$B/res" "$B/gen/org/opencast/media/airplay" "$B/classes" "$B/dex" out
for abi in $ABIS; do
    [ -f "build/native/$abi/libopencast_airplay.so" ] || { echo "run ./build-native.sh $abi first" >&2; exit 1; }
    mkdir -p "$B/apk/lib/$abi"
    cp "build/native/$abi/libopencast_airplay.so" "$B/apk/lib/$abi/"
done
cat > "$B/gen/org/opencast/media/airplay/BuildInfo.java" <<J
package org.opencast.media.airplay;

public final class BuildInfo {
    public static final String NAME = "$NAME";
    public static final String VERSION = "$VERSION";
    /** Built for a TV instead of the projector. */
    public static final boolean TV = $TV;
    static final int FPS = $FPS;
}
J
cp -R assets "$B/assets"
[ -f build/phone/share.apk ] || ./build-phone.sh
cp build/phone/share.apk "$B/assets/portal/share.apk"
TP=upstream/app/src/main/cpp/third_party
{
    echo "OpenCast $VERSION is free software under the GNU GPL 3.0, without any warranty."
    echo "Source code and build scripts: https://github.com/perezhcarlos/TVCast (folder AirPlayReceiver)"
    echo "It contains UxPlay (GPL-3.0), android-airplay-server (GPL-3.0), PlayFair, libplist and FFmpeg (LGPL-2.1),"
    echo "OpenSSL (Apache-2.0), llhttp, Project Nayuki's QR Code generator and TVCast (MIT). Their licences follow."
    for f in LICENSE "$TP/UxPlay/lib/playfair/LICENSE.md" "$TP/ffmpeg/COPYING.LGPLv2.1" "$TP/libplist/COPYING.LESSER" \
             "deps/openssl-3.4.4/LICENSE.txt" "$TP/UxPlay/lib/llhttp/LICENSE-MIT" ../LICENSE; do
        printf '\n\n==================== %s\n\n' "${f##*third_party/}"
        cat "$f"
    done
    printf '\n\n==================== QR Code generator\n\n'
    sed -n '1,/\*\//p' src/io/nayuki/qrcodegen/QrCode.java
} > "$B/assets/portal/licences.txt"
if [ "$TV" = true ]; then python3 tools/tv_portal.py "$B/assets/portal/index.html" "$NAME"; fi
"$BT/aapt2" compile --dir res -o "$B/res/compiled.zip"
"$BT/aapt2" link -o "$B/base.apk" -I "$PLATFORM" --manifest AndroidManifest.xml \
    --java "$B/gen" -A "$B/assets" --min-sdk-version 19 --target-sdk-version 28 "$B/res/compiled.zip"
find src "$B/gen" -name '*.java' > "$B/sources.txt"
javac --release 8 -Xlint:-options -cp "$PLATFORM" -d "$B/classes" @"$B/sources.txt"
find "$B/classes" -name '*.class' > "$B/classes.txt"
"$BT/d8" --release --min-api 19 --lib "$PLATFORM" --output "$B/dex" @"$B/classes.txt"
cp "$B/dex/classes.dex" "$B/apk/"
cp "$B/base.apk" "$B/unaligned.apk"
(cd "$B/apk" && zip -q -r ../unaligned.apk classes.dex lib)
"$BT/zipalign" -f 4 "$B/unaligned.apk" "$B/aligned.apk"
"$BT/apksigner" sign --ks "$SIGNING/opencast.jks" --ks-pass "file:$SIGNING/keystore.pass" --out "$APK" "$B/aligned.apk"
rm -f "$APK.idsig"
"$BT/apksigner" verify --min-sdk-version 19 "$APK"
ls -l "$APK"
