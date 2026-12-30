# OpenCast

Cast receiver for the projector (Android 9, HiSilicon Hi3751V350, 192.168.1.28). No ads, no daily limit.
It shows up on the network as **Projector (OpenCast)**, next to the bundled HappyCast ("My TV"), which
stays installed as a fallback and is not touched.

- Package: `org.opencast.mediarenderer`, version 1.3, minSdk 19 (Android 4.4), targetSdk 28
- Plain Java 8 against the Android framework only. No Gradle, AndroidX, Kotlin or native code.
- Contract: `../SPEC.md`

## What it does

| Part | What |
|---|---|
| DLNA / UPnP MediaRenderer:1 | AVTransport, RenderingControl, ConnectionManager with SOAP faults and GENA events (`LastChange`) |
| SSDP | Answers M-SEARCH on 239.255.255.250:1900, announces alive/byebye, shares port 1900 with HappyCast |
| Web portal + API | `http://<projector>:8090/` and `/api/status`, `/api/play`, `/api/control`, `/api/upload` |
| Player | Video, audio (now-playing screen), pictures; live MPEG-TS screen mirroring with about 80 ms receiver delay |
| YouTube | A YouTube link sent to `/api/play` is handed to SmartTube (`org.smarttube.stable`) |
| Home screen | Name, address, QR code for the portal, service status, how-to per device |

Remote control in the player: OK = pause/resume, left/right = 10 s back/forward, Back = stop.

## Build

Needs the Android SDK command line tools (build-tools 34.0.0, platform android-28) and JDK 17.
The paths are at the top of `build.sh`.

```sh
./build.sh          # writes out/OpenCast.apk (signed), for the projector
OPENCAST_TV_NAME="A55U" ./build.sh   # writes out/OpenCast-A55U.apk, for a TV with that name
```

Steps inside: `aapt2 compile/link` -> `javac --release 8` -> `d8 --min-api 19` -> `zipalign` -> `apksigner`.

**Signing key:** `signing/opencast.jks`, password in `signing/keystore.pass`. Android only accepts an update
signed with the same key. Keep both files; never regenerate them. If they are lost, the app has to be
uninstalled before a new build can be installed.

Icons are generated with `swift tools/make_icons.swift` (only needed when the artwork changes).

### TV build (Android 4.4 and later)

`OPENCAST_TV_NAME` builds the same app under another name ("A55U (OpenCast)"), with TV wording and without
the hints for the projector's AirPlay, Miracast and SmartTube apps. Written for a 2017 Konka TV (MStar 6A638,
Android 4.4.4). Version 1.1 was
run on that TV on 2026-12-30: live test pattern, stop and restart, MP4, AVI, photos, seek, pause and uploads work.
Version 1.2 crashed there on 720p streams
(the decoder refused the requested input buffer); 1.3 does not. Measured with 1.3 on 2026-12-31: frames pile up
while this decoder starts, so mirroring began 0.7-0.8 s behind and recovered by only about 1 % of real time.
`tvcast.py` now watches `delayMs` and leaves out about a second of video when it is over 300 ms, which brought
both 1080p and 720p to about 0.13 s. Other senders do not do this.
`delayMs` in `/api/status` shows the receive-to-screen time during live mirroring. The low-delay decoder keys
below are HiSilicon's, so they are not expected to help on MStar.

On Android 4.4 the app turns on TLS 1.2 for its own web requests. Some `https` links can still fail, because
the TV's certificate list is from its firmware date.

Android 4.4 reads a response to its end when a connection is closed. After Stop on a chunked live stream, or
with a server that does not answer HEAD with a length, some data may keep downloading in the background.
Mirroring from the Mac app is not chunked and is not affected.

If ADB is off, copy the APK to a FAT32 USB stick, open it in the TV's file manager, allow unknown sources,
and open OpenCast once so its service starts.

## Install, update, uninstall

```sh
adb connect 192.168.1.28:5555
adb -s 192.168.1.28:5555 install -r out/OpenCast.apk      # install or update
adb -s 192.168.1.28:5555 uninstall org.opencast.mediarenderer
```

After an install or update the service restarts by itself (`MY_PACKAGE_REPLACED`). It also starts at boot
and whenever the app is opened. Nothing was installed to `/system` and no system file was changed, so
uninstalling removes everything.

Quick check:

```sh
curl http://192.168.1.28:8090/api/status
cd ../.. && /usr/bin/python3 tvcast.py discover --json --timeout 5
adb -s 192.168.1.28:5555 logcat -s 'OpenCast.*'
```

## Why the package name contains "media"

The projector's memory manager (HiRMService, `/system/app/HiRMService`) force-stops every non-system app
that is not in the foreground each time the launcher comes to the front. A foreground service does not
protect against that. It spares process names that contain a keyword from
`/vendor/etc/backend_whitelist_apps.xml` (`launcher`, `media`, `market`, `voice`, `live`, `android`, ...).
The package is named `org.opencast.mediarenderer` so that it matches `media`. That is the whole trick; no
system change was needed. **Do not rename the package** without keeping one of those keywords.

A second kill path exists for real memory pressure (it kills by process importance); the foreground
service keeps OpenCast at a high importance there. It was not triggered in testing.

## Architecture

```
CastService (foreground service, started at boot and by the app)
 ├─ HttpServer :8090        thread per connection, Connection: close, bodies streamed
 │   ├─ Dlna                /dlna/device.xml, SCPDs, /dlna/control/*, /dlna/event/*  (SOAP + GENA)
 │   └─ WebApi              /  (assets/portal/index.html), /api/*
 ├─ Ssdp                    multicast listener + announcements
 └─ Player (singleton)      state machine: NO_MEDIA_PRESENT / STOPPED / TRANSITIONING / PLAYING / PAUSED_PLAYBACK
      └─ PlayerActivity     full screen; picks an engine per item:
           ├─ LiveTsPlayer  endless MPEG-TS (no Content-Length): own demuxer -> MediaCodec -> Surface / AudioTrack
           ├─ MediaPlayer   files and ordinary streams (MP4, MKV, MP3, HLS, ...)
           └─ ImageView     pictures (downscaled, EXIF rotation)
HomeActivity                 launcher screen with QR code (io.nayuki.qrcodegen, MIT, vendored unchanged)
BootReceiver                 BOOT_COMPLETED, QUICKBOOT_POWERON, MY_PACKAGE_REPLACED
```

Player state is the single source of truth: DLNA answers, GENA events and `/api/status` all read it, and
the activity reports what really happens (started, position, ended, failed) back into it.

### Low-latency mirroring

The Mac app sends H.264 + AAC in MPEG-TS over HTTP without an end. `MediaPlayer` buffers such a stream for
about a second, so `LiveTsPlayer` decodes it directly:

- The HiSilicon decoder holds frames back unless asked not to. Two `MediaFormat` keys switch that off:
  `fast-output-mode = 1` (integer) and `vendor.hisi.fast-output-mode = "true"` (string). Both are needed.
- Frames are shown as soon as they are decoded, with a small adaptive delay that only grows when the
  network delivers unevenly. The backlog the sender has queued at connect time is played fast-forward.
- Audio goes to an `AudioTrack`; when its queue grows, old audio is dropped rather than delaying the picture.

Every 5 s logcat (`OpenCast.LiveTs`) shows `receive-to-screen X ms avg, Y ms max, N fps`.

## Uploads

Files sent to `/api/upload` are streamed to the app's private storage
(`/data/data/org.opencast.mediarenderer/files/uploads/`). Only the newest 3 are kept, and an upload is
refused (HTTP 413) when it would leave less than 200 MB free.

## Access rules

There is no login, as with any DLNA renderer, but a few rules keep other web sites and broken clients out:

- Requests that carry an `Origin` header are refused (403) unless the origin is the projector's own
  address and port (or its `.local` name). No CORS headers are sent. DLNA controllers and tools such as
  curl send no `Origin` and are not affected.
- `/api/play` and `/api/control` need `Content-Type: application/json` (415 otherwise); JSON nested deeper
  than 32 levels is refused. SOAP calls need the `SOAPACTION` header.
- `/api/upload` needs `Content-Length`; chunked uploads are refused (411). Space is reserved per upload.
- Request line and headers must arrive within 10 s and fit in 32 KB; at most 8 connections per client IP.
- At most 32 event subscriptions (6 per client IP, 3 callback URLs each).
- Links to the projector itself (loopback) or to link-local addresses are not played.

Example: `curl -H 'Content-Type: application/json' -d '{"action":"stop"}' http://192.168.1.28:8090/api/control`

## Known limits

- Live MPEG-TS: video H.264 or HEVC, audio AAC (ADTS) only. Other audio codecs in a live stream stay silent.
- Live audio and video are each played as early as possible and are not locked to each other, so lip sync
  can be off by a few tens of milliseconds.
- Pressing Home (or opening another app) stops playback: the player never plays invisibly in the background.
- No pause for a live stream on the sender side: pausing freezes the picture, resuming jumps to "now".
- No authentication: anyone on the same Wi-Fi can cast, as with any DLNA renderer.
- `SetNextAVTransportURI` is accepted and stored but there is no gapless playback.
- YouTube links depend on SmartTube. OpenCast only starts it; whether the video then loads is up to
  SmartTube and the projector's internet access.
- AirPlay and Miracast are not implemented here. AirPlay screen mirroring is the separate app
  `io.github.jqssun.airplay` (shown as "Projector"); Miracast is the built-in `com.hisilicon.miracast`,
  which was seen idle (Wi-Fi Direct off) while its app was closed, so the home screen tells people to open
  it first. The home screen only describes these; it does not control them.

## Files

```
AndroidManifest.xml   build.sh   README.md
assets/portal/index.html      web portal (maintained separately)
res/                          icon, TV banner, strings
signing/                      keystore + password (keep!)
src/org/opencast/mediarenderer/   the app
src/io/nayuki/qrcodegen/          QR code generator (MIT)
tools/make_icons.swift
out/OpenCast.apk              build result
```

## Known limitations (independent review, 2026-12-30: approved, Low only)
- `Net.isLocalOnly` matches by text: numeric forms such as `http://2130706433/` and DNS names that resolve to 127.0.0.1 are not refused.
- A GENA subscriber whose callback accepts slowly can delay, but never drop, event delivery to other controllers, by up to 5 s per callback.
- Subscription limits (32 in total, 6 per IP) are checked before insert, so simultaneous SUBSCRIBEs can go slightly over.
- An `OutOfMemoryError` from `pool.execute` in the accept loop is not caught.
- A race in the per-IP counter can make the limit slightly looser, but it never locks a client out.
- Bytes an in-progress upload has already written are counted twice, so a second simultaneous upload can get an unnecessary 413 when space is tight.
