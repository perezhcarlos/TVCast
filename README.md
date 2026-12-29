# TVCast

Wireless casting from a Mac, iPhone, Windows PC or Android phone to a TV or a cheap
Android projector, with no ads, no daily cast limit and no HDMI cable. It keeps working
while the sender is on a VPN, as long as the VPN leaves the local network alone
(most have an "Allow LAN access" option).

| Folder | What it is |
|---|---|
| [`tvcast.py`](tvcast.py) | Mac command-line screen mirroring to any DLNA renderer (ffmpeg → MPEG-TS over HTTP). `discover`, `start`, `test`, `screens`. |
| [`TVCastApp/`](TVCastApp/README.md) | macOS menu-bar app (SwiftUI) that wraps `tvcast.py`. |
| [`Projector/OpenCast/`](Projector/OpenCast/README.md) | **OpenCast**: an ad-free receiver app for Android TV boxes and projectors. It is a DLNA MediaRenderer with a low-latency live player, plus a web page for sending links, photos, videos and music from any browser. |
| [`Projector/research/airplay.md`](Projector/research/airplay.md) | Notes on AirPlay mirroring for iPhone and Mac, using the open-source [android-airplay-server](https://github.com/jqssun/android-airplay-server) (UxPlay). |
| [`Projector/SPEC.md`](Projector/SPEC.md) | The design contract OpenCast was built against, including notes on the HiSilicon projector it targets. |
| [`Projector/undo-debloat.sh`](Projector/undo-debloat.sh) | Re-enables the vendor apps that were disabled on the projector. |

## How each device mirrors to the projector

| Device | How |
|---|---|
| iPhone / iPad / Mac | Control Center → **Screen Mirroring** → **Projector**. This needs the AirPlay receiver below, set to mirror-only. |
| Mac (lowest delay) | The TVCast menu-bar app → **Projector (OpenCast)**. The projector adds about 0.09 s. |
| Windows | Open the Miracast app on the projector, then press Win+K. Video files can also go through "Cast to device" to OpenCast. |
| Android | Open the Miracast app on the projector, then use Cast / Smart View. DLNA apps can send to OpenCast. |
| Any browser | Scan the QR code on the OpenCast screen, or open `http://<projector-ip>:8090/`. |

### AirPlay receiver settings that matter

The projector used here cannot reach YouTube on its own network, so the receiver is
set to **mirror-only**. Otherwise the iOS YouTube app switches to AirPlay video mode and
asks the projector to fetch the stream itself. Sync was also tuned. All of these use
the app's broadcast settings receiver, with values passed as strings:

```sh
R=io.github.jqssun.airplay/.SettingsReceiver
for kv in server_name=Projector advertise_video=false \
          scheduled_output_buffer_release=true audio_auto_buffer=false audio_cushion_ms=80; do
  adb shell am broadcast -a io.github.jqssun.airplay.SET_SETTING -n $R \
      --es key "${kv%%=*}" --es value "${kv#*=}"
done
```

On HiSilicon boxes the vendor memory manager (HiRMS) force-stops background apps
unless the package name contains a keyword from `/vendor/etc/backend_whitelist_apps.xml`.
OpenCast's package name contains `media` for this reason. For the AirPlay app,
`airplay` was added to that file. See [`Projector/OpenCast/README.md`](Projector/OpenCast/README.md).

## Building OpenCast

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

OpenCast and the AirPlay receiver accept connections from anyone on the same Wi-Fi,
which is how casting works. OpenCast refuses cross-site requests from web pages
and limits request size and rate (see "Access rules" in the OpenCast README). The
projector this was built for also has root ADB open on port 5555, so only put it on a
network you trust.

## License

MIT. See [LICENSE](LICENSE). It includes Project Nayuki's QR Code generator (MIT).
