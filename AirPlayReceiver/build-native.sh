#!/bin/bash
# Builds build/native/<abi>/libopencast_airplay.so (default: armeabi-v7a, what the
# projector and the TV run; arm64-v8a is for the emulator). Run prepare.sh first.
set -euo pipefail
cd "$(dirname "$0")"
ROOT=$PWD
ABI="${1:-armeabi-v7a}"
SDK="${ANDROID_SDK_ROOT:-/opt/homebrew/share/android-commandlinetools}"
# r25 is the last NDK that supports Android 4.4.
NDK="$SDK/ndk/25.2.9519653"
TC="$NDK/toolchains/llvm/prebuilt/darwin-x86_64/bin"
OPENSSL=3.4.4
CPP="$ROOT/upstream/app/src/main/cpp"
UX="$CPP/third_party/UxPlay/lib"
PL="$CPP/third_party/libplist"
JOBS=$(sysctl -n hw.ncpu)
case "$ABI" in
    armeabi-v7a) API=19; TRIPLE=armv7a-linux-androideabi; OSSL=android-arm; FF="--arch=arm --cpu=armv7-a"; ARCH="-mthumb -mfpu=neon" ;;
    arm64-v8a)   API=21; TRIPLE=aarch64-linux-android;    OSSL=android-arm64; FF="--arch=aarch64"; ARCH="" ;;
    *) echo "unknown ABI $ABI" >&2; exit 1 ;;
esac
CC="$TC/$TRIPLE$API-clang"
[ -x "$CC" ] || { echo "missing $CC (sdkmanager 'ndk;25.2.9519653')" >&2; exit 1; }
B="$ROOT/build/native/$ABI"
mkdir -p "$B"

if [ ! -f "$B/openssl/libcrypto.a" ]; then
    echo "== openssl ($ABI)"
    rm -rf "$B/openssl"; mkdir -p "$B/openssl"
    (cd "$B/openssl"
     export ANDROID_NDK_ROOT="$NDK" PATH="$TC:$PATH"
     "$ROOT/deps/openssl-$OPENSSL/Configure" "$OSSL" "-D__ANDROID_API__=$API" no-shared no-tests no-apps \
         no-engine no-legacy no-dso no-ui-console no-quic no-tls no-dtls no-cms no-ts no-ocsp no-cmp > configure.log 2>&1
     make -j"$JOBS" build_generated > make.log 2>&1
     make -j"$JOBS" libcrypto.a >> make.log 2>&1) || { tail -20 "$B/openssl/"*.log; exit 1; }
fi

if [ ! -f "$B/ffmpeg/lib/libavcodec.a" ]; then
    echo "== ffmpeg ($ABI)"
    rm -rf "$B/ffmpeg" "$B/ffmpeg-build"; mkdir -p "$B/ffmpeg-build"
    (cd "$B/ffmpeg-build"
     "$CPP/third_party/ffmpeg/configure" --prefix="$B/ffmpeg" --target-os=android $FF --enable-cross-compile \
         --cc="$CC" --ar="$TC/llvm-ar" --nm="$TC/llvm-nm" --ranlib="$TC/llvm-ranlib" --strip="$TC/llvm-strip" \
         --enable-pic --disable-all --disable-debug --disable-network --disable-autodetect \
         --enable-avcodec --enable-decoder=alac,aac --enable-static --disable-shared > configure.log 2>&1
     make -j"$JOBS" install > make.log 2>&1) || { tail -20 "$B/ffmpeg-build/"*.log; exit 1; }
fi

echo "== bridge ($ABI)"
rm -rf "$B/obj"; mkdir -p "$B/obj"
CFLAGS="$ARCH -O2 -fPIC -std=gnu17 -fvisibility=hidden -ffunction-sections -fdata-sections -fstack-protector-strong
    -DANDROID -D_GNU_SOURCE -DHAVE_STRNDUP -DPLIST_210 -DTARGET_RT_LITTLE_ENDIAN=1 -DLIBPLIST_STATIC
    -I$UX -I$UX/llhttp -I$UX/playfair -I$PL/include -I$PL/src -I$PL/libcnary/include -I$CPP
    -I$B/openssl/include -I$ROOT/deps/openssl-$OPENSSL/include -I$B/ffmpeg/include
    -Wno-everything"
SRC=()
for f in airplay_video byteutils compat crypto fairplay_playfair http_request http_response httpd logger \
         mirror_buffer netutils pairing raop raop_buffer raop_ntp raop_rtp raop_rtp_mirror srp utils \
         llhttp/api llhttp/http llhttp/llhttp \
         playfair/hand_garble playfair/modified_md5 playfair/omg_hax playfair/playfair playfair/sap_hash; do
    SRC+=("$UX/$f.c")
done
for f in base64 bplist bytearray hashtable jplist jsmn oplist out-default out-limd out-plutil plist ptrarray time64 xplist; do
    SRC+=("$PL/src/$f.c")
done
for f in cnary node node_list; do SRC+=("$PL/libcnary/$f.c"); done
SRC+=("$CPP/android_dnssd_shim.c" "$ROOT/native/bridge.c")
printf '%s\n' "${SRC[@]}" | xargs -P "$JOBS" -I{} sh -c '
    o="$1/$(echo "$2" | md5 -q).o"; shift 2; exec "$@" -o "$o"' _ "$B/obj" {} \
    "$CC" $CFLAGS '-DPACKAGE_VERSION="2.6.0"' -c {}
"$CC" $ARCH -shared -Wl,--gc-sections -Wl,--no-undefined -Wl,--exclude-libs,ALL -Wl,-soname,libopencast_airplay.so \
    -o "$B/libopencast_airplay.full.so" "$B"/obj/*.o \
    "$B/ffmpeg/lib/libavcodec.a" "$B/ffmpeg/lib/libavutil.a" "$B/openssl/libcrypto.a" -lm -llog -latomic
"$TC/llvm-strip" --strip-unneeded -o "$B/libopencast_airplay.so" "$B/libopencast_airplay.full.so"
ls -l "$B/libopencast_airplay.so"
