# TVCast

Wireless screen mirroring from a Mac, iPhone, Windows PC or Android phone to an Android TV, TV box or
projector, with no ads, no daily limit and no cable. It keeps working while the sender is on a VPN, as
long as the VPN leaves the local network alone (most have an "Allow LAN access" option).

## Install OpenCast on your TV or projector

**[Download OpenCast-TV.apk](https://github.com/perezhcarlos/TVCast/releases/latest/download/OpenCast-TV.apk)**

It needs Android 4.4 or later. It does not run on TVs without Android (Samsung, LG, Roku, Apple TV).

1. Get the APK onto the device: copy it to a USB stick (FAT32) and open it with the device's file manager,
   or open the link in the device's browser.
2. Allow installing from unknown sources when it asks.
3. Open **OpenCast** once. It shows how to connect, and from then on it starts with the device.

Then, on the same Wi-Fi:

| From | How |
|---|---|
| iPhone, iPad, Mac | Control Center → **Screen Mirroring** → **TV (OpenCast)** |
| Windows PC | Open the address that the screen shows in Chrome or Edge → **Share this computer's screen**. The browser warns about the certificate the first time: **Advanced** → **Continue**. |
| Android phone | Scan the code on the screen and get the small **OpenCast Share** app. Sound needs Android 10. |
| Photos, videos, links | The same address, from any browser |

Protected video (Netflix and the like) cannot be mirrored. Anyone on the same Wi-Fi can use the screen, so
install it only at home or on a network you trust.

## What is in here

| Folder | What it is |
|---|---|
| [`tvcast.py`](tvcast.py) | Mac command-line screen mirroring to any DLNA renderer (ffmpeg → MPEG-TS over HTTP). `discover`, `start`, `test`, `screens`. |
| [`TVCastApp/`](TVCastApp/README.md) | macOS menu-bar app (SwiftUI) that wraps `tvcast.py`. |
| [`AirPlayReceiver/`](AirPlayReceiver/README.md) | **OpenCast**, the current receiver app: AirPlay, browser sharing, DLNA and the web page in one. Also the Android phone app. |
| [`Projector/OpenCast/`](Projector/OpenCast/README.md) | The first OpenCast (DLNA and web page only), replaced by the one above: an ad-free receiver app for Android TV boxes and projectors. It is a DLNA MediaRenderer with a low-latency live player, plus a web page for sending links, photos, videos and music from any browser. |
| [`Projector/research/airplay.md`](Projector/research/airplay.md) | Notes on AirPlay mirroring for iPhone and Mac, using the open-source [android-airplay-server](https://github.com/jqssun/android-airplay-server) (UxPlay). |
| [`Projector/SPEC.md`](Projector/SPEC.md) | The design contract OpenCast was built against, including notes on the HiSilicon projector it targets. |
| [`Projector/undo-debloat.sh`](Projector/undo-debloat.sh) | Re-enables the vendor apps that were disabled on the projector. |

## Building OpenCast

See [`AirPlayReceiver/README.md`](AirPlayReceiver/README.md). It signs with the key described below.

## Building the first OpenCast

Requirements are JDK 17 and Android SDK `platforms;android-28` plus `build-tools;34.0.0`. No Gradle is needed.
The signing key is not in this repository, so make your own once:

```sh
cd Projector/OpenCast
mkdir -p signing
printf '%s' 'choose-a-password' > signing/keystore.pass
keytool -genkeypair -keystore signing/opencast.jks -alias opencast -keyalg RSA -keysize 2048 \
        -validity 10000 -dname "CN=OpenCast" -storepass:file signing/keystore.pass
zsh build.sh            # -> out/OpenCast.apk
adb install -r out/OpenCast.apk
```

Keep that keystore. Android only installs an update signed with the same key.

## Security note

OpenCast accepts connections from anyone on the same Wi-Fi,
which is how casting works. OpenCast refuses cross-site requests from web pages
and limits request size and rate (see "Access rules" in the OpenCast README). The
projector this was built for also has root ADB open on port 5555, so only put it on a
network you trust.

## License

MIT, see [LICENSE](LICENSE), except for [`AirPlayReceiver/`](AirPlayReceiver/), which is
[GPL-3.0](AirPlayReceiver/LICENSE) because its AirPlay engine is. Includes Project Nayuki's QR Code generator (MIT).
