# OpenCast

One app for the projector (Android 9) and the living room TV (Konka A55U, Android 4.4.4):

- **AirPlay screen mirroring**: pick the screen in the Mac's or iPhone's own **Screen Mirroring** menu.
- **Any computer's browser** (Chrome or Edge, for example on Windows): open the screen's web page and choose **Share this
  computer's screen**. Nothing to install.
- **Android phones**: the small app **OpenCast Share** (`phone/`), which the screen's web page offers as a download.
- **DLNA renderer**: TVCast on the Mac, Windows "Cast to device", and apps such as BubbleUPnP.
- **Web page** on port 8090: send a link, photo or video from any browser.

It replaces the first OpenCast (`org.opencast.mediarenderer`, in `../Projector/OpenCast`), which only did the last
two. Uninstall that one: both use port 8090, and the home screen says so when the port is taken.

- Package: `org.opencast.media.airplay`, minSdk 19 (Android 4.4), targetSdk 28. Keep a name with "media" in it: the
  projector's HiRMS process killer spares such names.
- Names on the network: **Projector (OpenCast)** and **A55U (OpenCast)**, the same for AirPlay and DLNA
- The DLNA identifier (UDN) is random and made at the first start, so it differs from the first OpenCast's.
- Not supported: AirPlay video from inside apps, H.265 over AirPlay, protected video

## State

| | |
|---|---|
| Projector, 0.6 | AirPlay, browser sharing, TVCast and the phone app work at 30 fps, about 0.1 s behind; takeovers between AirPlay and browsers in both directions. `test_browser.py` passes. `test_receiver.py` passes except "sound in step" now and then: its 2.4 GHz Wi-Fi stalls for up to a second. 5 GHz is not tried yet |
| A55U TV, 0.6 | AirPlay (30 fps, about 0.1 s), TVCast (about 1 s) and browser sharing work, takeovers too. `test_browser.py` passes. `test_receiver.py` (normal, still, size, takeover, song) passes except "sound in step" in 4 of 9 runs: the sound stays in time, but is corrected 2 to 5 times in 12 s where the test allows 2, probably because of Wi-Fi delays |
| Any TV build, 0.6, 64-bit | `test_receiver.py` (normal, still, size, takeover, song) and `test_browser.py` (normal, last, flood) pass on an Android 14 emulator. |
| Real Mac and iPhone | mirroring confirmed by the user on both screens (0.2) |
| Browser sharing | tested with Chrome on a Mac, with a test picture and the certificate check off. A **real Windows PC is not tested yet** |
| Phone app | tested on an Android 14 emulator, to the real projector: picture, sound, turning the phone, slow network, lost screen, stopping on either side. **No real phone yet.** The Android 5.1 and 9 emulators have no usable H.264 encoder, so older versions are untested |

## Build

Needs the Android SDK (build-tools 34.0.0, platforms android-28 and android-34, NDK 25.2.9519653, the last for Android 4.4) and JDK 17.

```sh
./prepare.sh                          # fetches the pinned sources, once
./build-native.sh                     # the AirPlay engine
./build-phone.sh                      # the app for Android phones; build.sh puts it into the receiver
./build.sh                            # out/OpenCast-AirPlay.apk, the projector, up to 60 fps
OPENCAST_TV_NAME="A55U" ./build.sh    # out/OpenCast-AirPlay-A55U.apk, the TV, up to 30 fps, with texts for a TV
# for any TV or projector, 32 and 64 bit (the one on GitHub's releases page):
./build-native.sh arm64-v8a && ABIS="armeabi-v7a arm64-v8a" OPENCAST_TV_NAME="TV" ./build.sh
```

It is signed with the first OpenCast's key (`../Projector/OpenCast/signing`). Never regenerate that key.

## Install

- Projector: `adb connect <projector>:5555 && adb install -r out/OpenCast-AirPlay.apk`, then open it once.
- TV: copy the APK to a FAT32 USB stick, install it with the TV's file manager, then open it once.
  Later versions can go over the network; the TV asks before it installs them:
  `curl -H 'X-OpenCast: 1' --data-binary @out/OpenCast-AirPlay-A55U.apk http://<tv>:8091/api/update`

After that it starts with the device. Back or Home on the remote ends the mirroring.

## The last one wins

Only one thing plays at a time, because a device may have a single video decoder. Both sides claim the screen
under one lock (`Player.HANDOVER`):

- AirPlay mirroring starts: DLNA playback is stopped, and the AirPlay decoder opens when the other one is free.
- DLNA or web page playback starts: the AirPlay session is ended, and the player opens when its decoder is free.
- Either one waits 5 s at most for each step, then goes on.
- A browser or phone takes the screen from AirPlay and the other way round. AirPlay music without a picture goes on
  unheard while a browser has the screen.
- After DLNA ends a session the AirPlay server restarts. A sender that connects in that moment (about 0.2 s on the
  emulators) is turned away and has to try again.
- TVCast sends Play again by itself when the TV stops. While AirPlay mirrors, Play for the media that AirPlay
  interrupted is therefore refused (UPnP error 701). New media, or a new cast, takes the screen. A cast that is
  still connecting when AirPlay starts can take the screen back, because TVCast then tries other formats.

## When something is wrong

The home screen shows whether each part runs; one part works without the other. `http://<device>:8091/` shows the
state and the AirPlay log, `http://<device>:8090/api/status` the DLNA player. Settings, which restart the receiver:

```sh
curl -X POST -H 'X-OpenCast: 1' 'http://<device>:8091/api/set?fps=30&height=720&width=1280'
```

`name`, `width`, `height`, `fps`, `audio_delay_ms` (-500 to 500, positive = later sound), `skip_when_late` (0 or 1),
`start_markers` (-1 to 9: empty units after the first pictures, which make the projector's decoder show a screen on
which nothing moves; -1 = automatic: 5 on HiSilicon decoders and 0 on others, because some stop working after them), `low_latency` (0 or 1: the Konka decoder's own key, without which it
holds back one picture).

Any device on the same Wi-Fi can use this page, so a guest could rename the receiver or restart it. Nothing can be
installed from it without the remote, and only updates signed with the same key are accepted.

Ports: TCP 8090 and UDP 1900 (DLNA and web page); TCP 7100 and 7104, UDP 7101-7103, TCP 8091, TCP 8443
(browsers and phones), mDNS on UDP 5353. When another app has one of 7100 to 7104,
all five move up by 10 (7110 to 7114, and so on up to 7190); the status page shows the port in use.

## Browsers and Android phones

`MirrorServer` serves a page and a WebSocket (`/mirror`) on https port 8443; its header comment describes the messages.
Browsers only share a screen over https, and the device makes its own certificate, so they warn once: **Advanced**,
then **Continue**. Sound needs the whole screen shared with system audio on.

Windows' own Win+K and Android's Cast button cannot find this app: the first needs Wi-Fi Direct, which an app cannot
announce, and the second a certificate from Google.

The phone app finds screens by mDNS (`_opencast._tcp`), or by address. Sound needs Android 10 and the "record audio"
permission (the microphone is not used), and apps can refuse to have theirs captured. Protected video stays black.
The app does not check the screen's certificate: nobody can listen in, but it does not prove which screen it is.

## DLNA and web page

These parts came over from the first OpenCast; its README has the details (API rules, live stream decoding,
uploads). They are in `src/org/opencast/mediarenderer`, the page in `assets/portal`. `tools/tv_portal.py` rewords
the page for a TV build: no YouTube or SmartTube advice.

## Tests

`tools/make_media.sh` makes test clips, `tools/fake_sender.py` mirrors them the way an Apple device does, and
`tools/test_receiver.py <device>` checks picture, sound and sessions that end badly (about three minutes, with
pictures and beeps on the screen). `tools/test_browser.py <device>` does the
same for port 8443 (about two minutes). The Python scripts need the `cryptography` package.

## Parts and licence

`prepare.sh` changes UxPlay with the patches of android-airplay-server and three in `native/`: silence in a session is
not packet loss, a broken connection does not leave the receiver deaf, and a stream port that is taken is replaced by a
free one. It also switches the clock to CLOCK_MONOTONIC and makes the `pi` identifier this device's own. The app shows
all licences at `http://<device>:8090/licences.txt`.

GPL-3.0 (`LICENSE`), because the AirPlay engine is: [UxPlay](https://github.com/FDH2/UxPlay) with the Android patches
of [android-airplay-server](https://github.com/jqssun/android-airplay-server), libplist, FFmpeg (sound decoding) and
OpenSSL. The DLNA part and the page come from TVCast (MIT) and include Project Nayuki's QR Code generator (MIT); the
app as a whole is GPL-3.0. The engine contains PlayFair, a reimplementation of Apple's FairPlay handshake whose legal
status is unclear.
