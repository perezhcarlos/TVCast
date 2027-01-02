#!/bin/bash
# Makes the test picture and sound for fake_sender.py in build/test. macOS, needs ffmpeg.
set -euo pipefail
cd "$(dirname "$0")/.."
T=build/test; mkdir -p "$T"
PF=upstream/app/src/main/cpp/third_party/UxPlay/lib/playfair
clang -O2 -w -dynamiclib -o "$T/libplayfair.dylib" "$PF"/*.c
clip() {    # name size fps [profile]: one keyframe at the start and none after, no B-frames, like a real sender
    [ -s "$T/$1.h264" ] || ffmpeg -v error -y -f lavfi -i "testsrc2=size=$2:rate=$3:duration=40,drawbox=w=iw:h=ih/4:color=white:t=fill:enable='lt(mod(t,1),0.1)'" \
        -c:v libx264 -preset veryfast -tune zerolatency -profile:v ${4:-high} -pix_fmt yuv420p -b:v 12M -maxrate 14M -bufsize 4M \
        -x264-params "keyint=infinite:scenecut=0:bframes=0:slices=4" -f h264 "$T/$1.h264" &
}
clip 1080p30 1920x1080 30
clip 1080p60 1920x1080 60
clip 720p30 1280x720 30
clip phone 498x1080 30
clip base720 1280x720 30 baseline       # all that the software decoder of Android 5 can do
clip basephone 332x720 30 baseline
wait
# a beep at the start of every second, together with the white bar
[ -s "$T/beep.pcm" ] || ffmpeg -v error -y -f lavfi -i "aevalsrc='0.5*sin(2*PI*1000*t)*lt(mod(t,1),0.1)|0.5*sin(2*PI*1000*t)*lt(mod(t,1),0.1)':s=44100:d=40" \
    -f s16le -c:a pcm_s16le "$T/beep.pcm"
[ -s "$T/beep.eld" ] || { swiftc -O -o "$T/eld" tools/eld.swift && "$T/eld" "$T/beep.pcm" "$T/beep.eld"; }
ls -l "$T"
