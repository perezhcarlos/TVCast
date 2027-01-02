#!/bin/bash
# Fetches the pinned open-source parts into upstream/ and deps/, and applies the patches.
# Safe to run again: it resets UxPlay to the pinned version first.
set -euo pipefail
cd "$(dirname "$0")"
TAG=v0.0.36          # commit a46cca0a6a1274e9e33c0e750f0f1c1eb1d881ea
OPENSSL=3.4.4
OPENSSL_SHA256=7bdf55ac20f2779e99e5eca306f824fad2b37dee5a06cc35ed5a8b85a6060010

[ -d upstream/.git ] || git clone -q --depth 1 -b "$TAG" https://github.com/jqssun/android-airplay-server upstream
T=app/src/main/cpp/third_party
git -C upstream submodule update -q --init --depth 1 "$T/UxPlay" "$T/libplist" "$T/ffmpeg"

UX="$PWD/upstream/$T/UxPlay"
git -C "$UX" checkout -q -- .
for p in upstream/app/src/main/cpp/patches/UxPlay/*.patch; do
    git -C "$UX" apply --unidiff-zero "$PWD/$p"
done
# Silence in the middle of a session must not look like lost packets.
git -C "$UX" apply "$PWD/native/uxplay-silence.patch"
# A broken or stalled connection must not leave the receiver deaf.
git -C "$UX" apply "$PWD/native/uxplay-robust.patch"
# A stream port that another app took meanwhile is replaced by a free one; two leaks.
git -C "$UX" apply "$PWD/native/uxplay-ports.patch"
# Local clock: CLOCK_MONOTONIC (Java's System.nanoTime), so a TV that sets its
# wall clock in the middle of a session does not upset the picture.
python3 - "$UX/lib" <<'P'
import re, sys, pathlib
d = pathlib.Path(sys.argv[1])
f = d / 'raop_ntp.c'
s = f.read_text()
new, n = re.subn(r'clock_gettime\(CLOCK_REALTIME, &time\)', 'clock_gettime(CLOCK_MONOTONIC, &time)', s)
assert n == 1, 'raop_ntp.c changed upstream'
f.write_text(new)
f = d / 'dnssdint.h'
s = f.read_text()
new, n = re.subn(r'#define AIRPLAY_PI .*', 'extern char opencast_airplay_pi[];\n#define AIRPLAY_PI opencast_airplay_pi', s)
assert n == 1, 'dnssdint.h changed upstream'
f.write_text(new)
P

mkdir -p deps
if [ ! -d "deps/openssl-$OPENSSL" ]; then
    curl -fsSL -o deps/openssl.tar.gz \
        "https://github.com/openssl/openssl/releases/download/openssl-$OPENSSL/openssl-$OPENSSL.tar.gz"
    echo "$OPENSSL_SHA256  deps/openssl.tar.gz" | shasum -a 256 -c -
    tar -xzf deps/openssl.tar.gz -C deps
fi
echo "Sources ready."
