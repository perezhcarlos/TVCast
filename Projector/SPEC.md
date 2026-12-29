# OpenCast — ad-free, limit-free cast receiver for the projector

Written 2026-12-30. This is the shared contract for every lane.

## The device

- Projector at **192.168.1.28** (mDNS `Android.local`) on 2.4 GHz Wi-Fi; the Mac is on the same LAN.
- HiSilicon Hi3751V350, **Android 9 (API 28)**, `eng` build, **armeabi-v7a only**, 1 GB RAM, 1920x1080.
- `adb connect 192.168.1.28:5555` gives a **root** shell (no auth prompt). adb is at /opt/homebrew/bin/adb.
- No Google Play Services. System WebView is Chromium 66 (old).
- Launcher: `com.stellamore.launcher/.LauncherActivity`.
- Existing receiver **HappyCast** `com.hpplay.happyplay.aw` (AirPlay+DLNA+Lebo, ad-supported, daily free-cast quota). **Keep it installed and enabled. Do not patch, bypass or interfere with its quota/paywall.** Our app must coexist with it (both on SSDP port 1900).
- Built-in Miracast sink: `com.hisilicon.miracast` (enabled). Leave it alone.
- Already done on the device: SmartTube installed (YouTube client, check its real package with `pm list packages | grep -i smarttube`); disabled with `pm disable-user`: `com.zeasn.deviceportal.asdprovider.xym_hisi351`, `com.tongji.cesu`, `com.qiyivideo.sibichi`. Do not re-enable or remove them. Undo script: `Projector/undo-debloat.sh`.
- Do NOT turn off network ADB.

### HiRMS process killer (critical)

`com.hisilicon.rmservice` (`/system/app/HiRMService`) calls `killBackgroundApps` on every window change (e.g. when the launcher comes to front) and force-stops non-system apps. It exempts system apps (`isSystemApplication`) and, from the logs, package names matching keywords such as `voice`, `toofifi`, `qcode`, `packageinstaller`, `media`, `market`, `live` (see `adb logcat -d | grep HiRMS`). That is how HappyCast was killed at 01:27:30. The receiver service must survive pressing HOME. Prefer the least invasive approach that is verified to work (e.g. a package name containing a whitelisted keyword); installing into /system/priv-app via root is acceptable only if needed, and must be documented with its exact undo.

## The app

- Name on screen: **OpenCast**. DLNA friendly name: **"Projector (OpenCast)"**.
- Plain Java 8, Android framework APIs only (no AndroidX, no Gradle, no Kotlin). minSdk 21, targetSdk 28. No native code.
- Source tree: `Projector/OpenCast/` (manifest, `src/`, `res/`, `assets/`). Build script `Projector/OpenCast/build.sh` using the SDK at `/opt/homebrew/share/android-commandlinetools` (platforms;android-28, build-tools;34.0.0: aapt2, d8, zipalign, apksigner) and JDK 17 at `/opt/homebrew/opt/openjdk@17/libexec/openjdk.jdk/Contents/Home` (javac `--release 8`). Signing keystore kept in `Projector/OpenCast/signing/` (needed for future updates; never regenerate once used).
- Web portal file (owned by the portal lane): `Projector/OpenCast/assets/portal/index.html`, single self-contained file, served at `/`.

### One HTTP server, port 8090 (all interfaces)

DLNA paths (exact names up to the app lane): device description, 3 SCPDs, 3 SOAP control URLs, 3 GENA event URLs.

Portal API (JSON, `Access-Control-Allow-Origin: *`, errors `{"ok":false,"error":"..."}` with 4xx/5xx):

| Method & path | Body | Result |
|---|---|---|
| `GET /` | | portal HTML |
| `GET /api/status` | | `{"ok":true,"state":"IDLE\|LOADING\|PLAYING\|PAUSED\|STOPPED","kind":"video\|audio\|image\|none","title":"","uri":"","positionMs":0,"durationMs":0,"volume":0-100,"muted":false,"source":"dlna\|web\|none","device":"Projector (OpenCast)","ip":"192.168.1.28","version":"1.0"}` |
| `POST /api/play` | `{"url":"https://…","title":"optional"}` | YouTube URLs (youtube.com, youtu.be, m.youtube.com, music.youtube.com) are handed to SmartTube; everything else is played by the OpenCast player (kind by extension / Content-Type). `{"ok":true,"handledBy":"player\|smarttube"}` |
| `POST /api/upload?name=<filename>` | raw file bytes, `Content-Type` = file MIME, `Content-Length` required | saved in app storage (keep only the latest few uploads), then played/shown. 413 if too big for free space. `{"ok":true}` |
| `POST /api/control` | `{"action":"pause\|resume\|toggle\|stop\|seek\|seekBy\|volume\|volumeBy\|mute","value":<number>}` | seek = absolute ms, seekBy = relative ms, volume = 0-100, volumeBy = delta, mute = 1/0. `{"ok":true}` |

## How each device casts (for on-screen help and the portal)

- **Any phone/PC browser**: open `http://192.168.1.28:8090` (or scan the QR on the projector) → send a video/photo/music file or paste a link.
- **Mac**: the TVCast menu-bar app (DLNA screen mirroring) now finds "Projector (OpenCast)"; pick it. Or AirPlay to "My TV" (HappyCast, quota applies).
- **Windows**: Win+K → Miracast (built-in), or right-click a video → "Cast to device" → Projector (OpenCast) (DLNA).
- **Android**: Miracast/"Smart View"/"Screen cast" where the phone supports it; DLNA apps (BubbleUPnP, Web Video Caster, VLC-like) → Projector (OpenCast); or the browser portal.
- **iPhone/iPad**: the browser portal (photos/videos/links); AirPlay to "My TV" (HappyCast, quota applies); DLNA apps.
- **YouTube from any phone**: open SmartTube on the projector → Settings → Remote control → link the phone's YouTube app with "Watch on TV → Link with TV code". Works through YouTube's servers, so it works even when the phone is on a VPN or mobile data.
- **VPN**: casting is local-network traffic. A VPN that captures LAN traffic breaks it on the *sending* device; fix by turning on the VPN's "Allow LAN access / Bypass LAN / Local network sharing" option, or split-tunnel 192.168.0.0/16. Discovery (SSDP/mDNS multicast) is the first thing a VPN breaks, so the portal URL and the Mac app's manual IP entry work even when discovery does not. A DHCP reservation for the projector on the router keeps 192.168.1.28 stable.
