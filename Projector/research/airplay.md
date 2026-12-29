# AirPlay mirroring receiver for the Android projector: research

Date: 2026-12-30. Target: Hi3751V350, Android 9 (API 28), armeabi-v7a, 1 GB RAM, no GMS.

## Recommendation

1. Do not build from scratch. Use **jqssun/android-airplay-server** ("AirPlay Server", UxPlay core + Android shell). It is the only maintained, current Android AirPlay receiver found, it ships armeabi-v7a, minSdk 23, GPL-3.0.
2. Step 1 (about 1 hour, no build): sideload its prebuilt APK on the projector and test with the real iPhone/iPad/Mac. This answers the only question that matters (does the Hi3751 decoder and Wi-Fi stack cope) before any investment.
3. Step 2 if the test passes: keep it as a separate companion app (zero integration effort, GPL not an issue for private use), and have our DLNA app just coexist. Only fork/embed if we need a single app or custom UI; expect 1 to 2 weeks plus ongoing upstream tracking.
4. Fallback if it fails on this SoC: fix the decoder path in a fork (patches are the project's normal workflow), not a rewrite.

Caveat: all of this rests on documentation and issue trackers I read. Nothing was run on the projector.

## 1. Open-source receivers

### jqssun/android-airplay-server (best option)
- Repo: https://github.com/jqssun/android-airplay-server ; F-Droid: https://f-droid.org/en/packages/io.github.jqssun.airplay/
- Latest: v0.0.36, 2026-10-19; last commit on main 2026-10-19 (a46cca0 "decoder"). Active (about 10 releases in 2026). 32 open issues (page 1 read).
- Architecture: UxPlay (C, via JNI) for RAOP/mDNS/FairPlay/HLS; Android side uses MediaCodec (video), AudioTrack/Oboe, Media3 ExoPlayer (HLS video). Built-in FFmpeg for ALAC/AAC decode.
- Features: mirroring H.264 and H.265; audio AAC-ELD, AAC-LC, ALAC; AirPlay video via HLS ("Video playback with support for HLS, downloads, remote controls"); music with cover art; optional PIN (added v0.0.35). DRM content (Apple TV app, Netflix style) not supported.
- ABIs: `abiFilters` = arm64-v8a, armeabi-v7a, x86_64 (app/build.gradle.kts); F-Droid lists the same. GitHub APK is a 26.1 MB universal-looking `app-release.apk` (not inspected).
- minSdk 23, targetSdk 37 (README still says 7.0+, stale). Android 9 is fine.
- Build: NDK 27.0.12077973, CMake, `-DANDROID_STL=c++_shared`, submodules UxPlay (FDH2), libplist, openssl-cmake (builds OpenSSL), FFmpeg. `git submodule update --init --recursive && ./gradlew assembleDebug`. UxPlay patches applied by Gradle task `applyUxplayPatches`. So it builds for armeabi-v7a with a current NDK (they do it themselves).
- License: GPL-3.0-only. UxPlay core is GPLv3; its bundled PlayFair (FairPlay) is a third-party GPL lib whose "legal status is unclear" per UxPlay README. Private use on our own projector with no redistribution carries no GPL obligations. If we ever hand the APK to others we must offer source, and embedding it makes our whole app GPL-3.
- Known issues relevant to us (open issues):
  - #87 black screen, Realtek RTD6748 (RTK_EGL invalid size, pitch 0).
  - #116 Cb/Cr swapped on MediaTek MT8696/PowerVR output (workaround in thread). #89 wrong colours on another Android 13 box. Vendor decoder quirks are the main risk class for HiSilicon too.
  - #82 A/V sync offset changes per reconnect (Mi Box S, Android 9).
  - #97 TCL TV: vendor "FreezeManager" freezes the service, receiver advertised but connections hang (background-kill issue; on our box we have root so can whitelist).
  - #101 Android 14: NsdManager mDNS reply overflows 1500 bytes and receiver disappears from iPhone list.
  - #79, #111, #106: HLS/YouTube edge cases (query strings, no .m3u8, a native crash on video switch). #115 YouTube buffering.
  - No issue mentions HiSilicon, armeabi-v7a or 32-bit explicitly (page 1 only; 7 more on page 2 unread).
- iOS versions: README states none. Inherits UxPlay compatibility (below).

### UxPlay (the engine) 
- https://github.com/FDH2/UxPlay ; latest release 1.73.7 (2026-09-04), notes include "fix for changed TEARDOWN behavior in iOS 27". Maintained, tracks new iOS releases.
- Uses "Legacy Protocol" AirPlay (AirPlay 2 mirroring over legacy pairing). README: "no guarantee future iOS releases will keep supporting Legacy Protocol, iOS 17 continues support." README does not name iOS 18/26/27; the 1.73.7 TEARDOWN fix implies iOS 27 mirroring works after patching. One open issue, #535 (Jul 2026): mirroring negotiates but client never opens data connection on iOS 27. A fork (bestkakkoii/UxPlay-USB) self-reports iOS 26.6 working.
- Other receivers: RPiPlay (https://github.com/FD-/RPiPlay) is the old ancestor (Pi only, stale, iOS 17+ unreliable). dsafa22/AirplayServer (Android, ShairPlay based) appears defunct/removed; I could not reach it. Do not use. Everything current traces to UxPlay.
- AirPlay video: UxPlay supports only YouTube iOS app HLS (`-hls`); casting from the AirPlay icon in a browser/Photos/other apps is "not yet supported" in UxPlay. The Android port adds an ExoPlayer HLS proxy, so coverage may be somewhat better but is not verified. Expect AirPlay video URL casting to be partial; screen mirroring is the reliable feature.
- AirPlay 2 multi-room audio not supported.

## 2. Prebuilt APK
Yes, install as-is, no build needed:
- GitHub: https://github.com/jqssun/android-airplay-server/releases/download/v0.0.36/app-release.apk (sha256 b8c7c595ed93f91562feedce92c27800f08f9c84df424f6ac2045e82324cf2a4)
- F-Droid: https://f-droid.org/repo/io.github.jqssun.airplay_36.apk (also _33, _31 for rollback)
- Verify the sha256 before `adb install`. Also on Google Play but the box has no GMS. Note our own caveat: the README says nothing about armeabi-v7a being tested; F-Droid lists it.
- After install on the projector (root): exempt it from battery/background kill, grant it autostart, make sure the DLNA app and this app do not fight over the same ports (mDNS 5353 is shared via NsdManager; AirPlay uses its own TCP ports, check with `ss -ltnp`).

## 3. What modern iOS requires of a receiver
- Discovery: Bonjour `_airplay._tcp` and `_raop._tcp` with TXT records (features bitmask, model, deviceid, pk, flags, srcvers, pi). UxPlay posing as AppleTV3,2 (per its changelog) is the formula that currently works; the exact TXT values are in UxPlay source (`lib/dnssdint.h`, `lib/dnssd.c`), I did not extract them. Do not hand-roll; reuse UxPlay's.
- Pairing: UxPlay uses legacy (non-HomeKit) pairing with FairPlay fp-setup handshake (playfair). Features bit 27 "Supports Legacy Pairing" was disabled in UxPlay 1.65 per changelog (unverified detail). No HomeKit/MFi pairing is needed in this mode; devices show up under Screen Mirroring and connect.
- PIN: optional. UxPlay has `-pin` (Apple-TV-style one-time pin per connection), `-pw` (displayed rotating password), `-reg`, `-restrict/-allow/-block` (1.72/1.73 changelog). The Android app exposes an optional PIN.
- Acceptance risk: Apple can break legacy mirroring any release; iOS 27 already changed TEARDOWN and #535 shows iOS 27 breakage reports. Apple Developer Forums mention TEARDOWN differences between iOS 26.6 and 27.2: https://developer.apple.com/forums/tags/airplay . Forum complaints of "AirPlay broken in iOS 18" exist but were generic receiver complaints, no cause identified. I found no Apple document describing receiver requirements; the protocol is reverse-engineered.
- DRM: no FairPlay-licensed content (Netflix, Apple TV+, etc.). Fine for mirroring.
- Network: sender and receiver on the same subnet, multicast/mDNS allowed (client isolation on the router kills discovery).

## 4. Integration effort and risks (if we embed instead of using the app as-is)
- As-is companion app: about 0.5 day (install, battery whitelist, test matrix of iPhone/iPad/Mac, iOS versions).
- Fork and rebrand: 2 to 4 days (clone, install NDK 27 + CMake, `git submodule update`, build armeabi-v7a only to shrink size, fix any decoder quirks, own icon/PIN UI). Needs NDK (not installed yet; do not install per instructions).
- Embed into our plain-Java DLNA app: 1 to 2 weeks. You inherit JNI, Gradle NDK/CMake, 4 submodules including OpenSSL and FFmpeg, ExoPlayer dependency (our app is framework-only), and GPL-3 for the combined work. A cleaner option is a service-only module launched via Intent from our app.
- Main risks:
  1. Hi3751 MediaCodec behaviour (colour swap, pitch/stride, latency on a 1 GB box; H.265 mirroring may be negotiated by iOS, need to confirm H.264 can be forced). Mitigation: try the APK first; the project already has decoder patches.
  2. 1 GB RAM: FFmpeg + ExoPlayer + our DLNA app resident; kill-by-OS risk.
  3. Apple protocol drift each iOS major; need to track UxPlay releases (about every 1 to 3 months).
  4. mDNS via NsdManager: single-packet size limit (#101), service-name collisions with DLNA, multicast lock needed (`WifiManager.MulticastLock`).
  5. Audio: AAC-ELD/ALAC are supported via MediaCodec or FFmpeg, A/V sync drift reported (#82).
  6. GPL/PlayFair legal ambiguity for any public distribution.
- mDNS: the app already uses NsdManager with the required TXT records; no extra work if we use it as-is. If we write our own advertiser, copy UxPlay's records exactly.

## 5. Non-AirPlay alternatives for iPhone mirroring
- None free and open that I could find. App Store apps (DoCast https://apps.apple.com/app/id6446948344, AllCast https://apps.apple.com/app/id474717827, "Screen Mirroring App - TV Cast" https://apps.apple.com/us/app/-/id1435154766) mirror to DLNA/Android TV targets via ReplayKit but are free-with-in-app-purchases and mostly freemium/paywalled for full-screen mirroring; closed source, unvetted.
- Writing our own: an iOS ReplayKit Broadcast Upload Extension that streams H.264 to our receiver is technically straightforward on the Android side (we own the protocol) but needs an Apple Developer account (paid, about 99 USD/year) or 7-day free-profile sideloading via Xcode; no cost saving versus AirPlay and much more work. Not recommended.
- Mac: macOS "Screen Mirroring" uses AirPlay too, so it is covered by the same receiver. Cross-platform alternatives (Google Cast, Miracast) don't exist on iOS.

## Sources
- https://github.com/jqssun/android-airplay-server (README, releases, issues, build.gradle.kts, .gitmodules)
- https://f-droid.org/en/packages/io.github.jqssun.airplay/
- https://github.com/FDH2/UxPlay (README, releases, issues)
- https://github.com/FD-/RPiPlay
- https://developer.apple.com/forums/tags/airplay
- https://en.wikipedia.org/wiki/AirPlay
- https://github.com/bestkakkoii/UxPlay-USB/releases/tag/win-native-1.0 (self-reported iOS 26.6)

## Not verified
- Whether the GitHub APK actually contains armeabi-v7a libs (inspect with `unzip -l` before install).
- Exact mDNS TXT values; HLS coverage beyond YouTube; iOS 18/26 explicit confirmation from upstream; issues page 2 of the Android project; dsafa22 repo contents.
