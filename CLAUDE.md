# TVCast

Screen mirroring to Android TVs and projectors, without ads, limits or a cable, also while the sender is on a VPN.

## Parts

- `AirPlayReceiver/`: **the receiver app, where work happens.** One app per screen: AirPlay, browser sharing
  (https 8443), DLNA and web page (8090). `AirPlayReceiver/phone/` is the Android phone app. Read its README first.
- `tvcast.py`, `TVCastApp/`: Mac mirroring over DLNA, and its menu-bar app. The app has its own copy of
  `tvcast.py`: run `zsh TVCastApp/build.sh` after editing it.
- `Projector/OpenCast/`: the first receiver. Replaced; do not extend it. Its `signing/` folder is still in use.

## Rules

- This repository is public. Never commit keys or passwords (`signing/`, `*.jks`, `*.pass`), Wi-Fi names, email
  addresses, `.omc/` or build output. Look through what is staged before every push.
- Never make a new signing key: installed apps only accept updates signed with the same one.
- One receiver app per screen. Do not propose a second one, and do not depend on HappyCast.
- The receiver's package name must keep "media" in it: the projector kills background apps without such a word.
- Receiver code must run on Android 4.4 (API 19): no newer API without a version check.
- No Gradle and no libraries in the apps; the build scripts call the SDK tools.
- Raise `versionCode` and `versionName` in the manifest for every build that leaves this Mac.

## Build and test (in `AirPlayReceiver/`)

```sh
./prepare.sh && ./build-native.sh     # once, and after changes in native/
./build-phone.sh                      # after changes in phone/; build.sh packs the result
./build.sh                            # the projector
OPENCAST_TV_NAME=A55U ./build.sh      # the Konka TV
tools/make_media.sh                   # test clips, once
tools/test_receiver.py <screen>       # AirPlay; needs Python with "cryptography"
tools/test_browser.py <screen>        # browser and phone way in
```

- The tests show pictures and beep on the real screen; say so before running them.
- Projector: Android 9, `adb connect <ip>:5555`, install with `adb install -r`. Its 2.4 GHz Wi-Fi stalls now and then,
  which fails "sound in step"; compare with the previous build before blaming a change.
- Konka A55U: Android 4.4.4, no adb. Updates go to `POST http://<ip>:8091/api/update` and someone has to press
  Install with the remote.
- Video decoders differ a lot. A trick one needs can stop another: test the general build on an emulator with a new
  Android as well as on the real screens.

## Release

GitHub release with these asset names, because the README links to `releases/latest/download/`:
`OpenCast-TV.apk` (the general build for 32 and 64 bit, which comes out as `out/OpenCast-AirPlay-TV.apk`: rename it) and
`OpenCast-Share.apk` (`build/phone/share.apk`). The Mac app is in release v1.3.0. Note in the release what was tested on which device.
