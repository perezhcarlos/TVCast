# TVCast.app

A macOS menu bar app (SwiftUI `MenuBarExtra`, macOS 13+) that wraps
`../tvcast.py` to mirror your Mac's screen to a DLNA TV (made for a Samsung
UA32N5300). The app is a front-end only: it runs the copy of `tvcast.py` bundled
in `TVCast.app/Contents/Resources/` with `/usr/bin/python3` and reads its
`--json` / `--status` machine output.

## Build

```sh
zsh TVCastApp/build.sh        # from the folder that contains tvcast.py
```

This compiles `Sources/*.swift` with `swiftc` (Swift 6 language mode, arm64,
macOS 13 target), compiles the audio helper `Tools/tvcast-audio.swift` into
`TVCast.app/Contents/MacOS/tvcast-audio`, renders the icon
(`Tools/make_icon.swift` → `.iconset` → `iconutil`), copies `../tvcast.py` and
`Info.plist` into the bundle, and signs it with the identifier
`com.carlos.tvcast` (the helper as `com.carlos.tvcast.audio`). It uses your
"Apple Development" certificate when there is one, so privacy grants survive
rebuilds, and falls back to ad-hoc signing otherwise. Override this with
`SIGN_IDENTITY=…`. It also copies the helper next to `tvcast.py`
(`../tvcast-audio`) so the command-line tool can use it on its own. Output:
`../TVCast.app` (next to `tvcast.py`). Intermediates go to
`TVCastApp/build/`.

Run the build script again after `tvcast.py` or the helper changes, because the
app uses its own bundled copies.

## Launch

```sh
open TVCast.app              # from the folder that contains tvcast.py
```

There is no Dock icon. Click the TV icon in the menu bar. To quit, use
**More ▸ Quit TVCast**, run `osascript -e 'tell application "TVCast" to quit'`,
or run `pkill -x TVCast`. Every one of these stops a running cast first: SIGINT
to tvcast, which sends Stop to the TV and ends ffmpeg and tvcast-audio. If
tvcast dies without cleaning up, the app kills any ffmpeg or tvcast-audio it
left behind.

## Requirements and permissions

* **ffmpeg** from Homebrew: `brew install ffmpeg`. The app adds
  `/opt/homebrew/bin` and `/usr/local/bin` to the child's PATH, because GUI
  apps do not inherit your shell PATH.
* **python3** at `/usr/bin/python3`. If it is missing, the app falls back to
  `/opt/homebrew/bin/python3` and then `/usr/local/bin/python3`.
* **Screen Recording**: System Settings ▸ Privacy & Security ▸ Screen Recording
  ▸ enable **TVCast**. The permission belongs to TVCast.app, not to Terminal.
  macOS caches the answer for each running process, so use the banner's
  **Relaunch** button after you grant it. Test pattern mode works without this
  permission.
* **Local Network**: macOS asks the first time TVCast looks for the TV
  (SSDP/DLNA). Click Allow, or turn on TVCast later under Privacy & Security ▸
  Local Network. If discovery still finds nothing, type the TV's IP into
  "or enter IP…" and click **Use**.
* **On the TV**, accept the "Allow" pop-up the first time. If the TV rejects
  the stream, open Settings ▸ General ▸ External Device Manager ▸ Device
  Connection Manager and allow this Mac.
* **Audio (optional)**: install BlackHole (`brew install blackhole-2ch`). The
  Audio toggle stays off until `tvcast.py screens --json` reports BlackHole.
  While a cast with Audio runs, tvcast switches the Mac's sound output to
  BlackHole, so sound plays on the TV (use the TV remote for volume), and
  switches it back when the cast stops. If you already chose BlackHole or a
  Multi-Output Device as the output, tvcast leaves it alone. The first cast with
  Audio asks for Microphone access, because BlackHole is an audio input.

If the build had to fall back to ad-hoc signing (no "Apple Development"
certificate), the code hash changes on every rebuild. Then, if Screen Recording
stops working after a rebuild, remove TVCast from the Screen Recording list,
add it again, and relaunch.

## Audio capture (tvcast-audio)

ffmpeg's avfoundation audio input loses about 1 in 8 of BlackHole's 10.67 ms
buffers: it keeps only one pending buffer and polls every 10 ms. On the TV that
sounds like a cut every ~85 ms, and the delay keeps growing. So with Audio on,
tvcast runs the small Swift helper `tvcast-audio` instead:

* It reads the device (`--device`, a name substring, default `BlackHole`) with
  AVAudioEngine, which does not lose samples, and writes interleaved float32
  stereo 48 kHz to stdout, which is piped into ffmpeg's stdin
  (`-f f32le -ar 48000 -ac 2 -i pipe:0`).
* Timing: tvcast reads the mach uptime clock (`CLOCK_UPTIME_RAW`) just before it
  starts ffmpeg and passes it as `--epoch`. The helper writes silence from that
  epoch up to its first buffer's host time, and inserts silence if the
  device's sample time ever jumps (each jump is counted on stderr). ffmpeg runs
  with `-copyts -itsoffset -<epoch>` on the screen input, so video and audio
  share one timeline. Measured on the UA32N5300 stream with a flash and a beep
  every 2 s: picture minus sound was −1 ms at the start of a 2-minute cast and
  −10 ms at the end.
* It never blocks the audio callback: a writer thread drains a bounded queue of
  10 s. It exits on SIGTERM/SIGINT, when ffmpeg closes the pipe, or when its
  parent process dies. If the device is missing (exit 2) or Microphone access is
  denied (exit 3), it prints a clear error, and tvcast ends the cast with STATUS
  `error`: code `blackhole_missing` for a missing device, `other` for
  everything else.
* tvcast looks for it in `$TVCAST_AUDIO_HELPER`, next to `tvcast.py`,
  `../MacOS/tvcast-audio` (inside the app bundle), and then `PATH`. If it is not
  found, tvcast logs a warning and falls back to ffmpeg's own (lossy)
  avfoundation audio.
* With `--verbose`, its stderr shows in the log, including a summary line when
  it stops: frames written, discontinuities, and dropped frames.

## Usage

1. **TV**: choose a TV found on the network, or enter an IP address. Use ↻ to
   search again. The app remembers the last TV you used, and if a search does
   not find it, the list shows it as "Last used: IP".
2. **Display**: choose which screen to capture. "Display N" is passed as
   `--display N`.
3. **Resolution**: 1080p is recommended. 1440p and 4K need newer TVs. The
   UA32N5300 is a 1080p-class TV.
4. **Quality**: Auto lets tvcast choose the bitrate from the resolution (4M,
   6M, 10M or 16M). The other options pass `--bitrate`.
5. **Start mirroring** / **Stop**. The line under the button shows progress:
   searching, connecting, waiting for "Allow" on the TV, mirroring, or an
   error.
6. **More**: Show test pattern (runs `tvcast.py test`; stop it with the same
   Stop button), Show log (tvcast's stderr and STATUS lines, with Copy and
   Clear), Verbose log (adds `--verbose`), and Quit.

The app builds these commands (arguments in brackets are optional):

```
/usr/bin/python3 …/Resources/tvcast.py start --status --tv IP --display N --res WxH [--bitrate R] [--audio] [--verbose]
/usr/bin/python3 …/Resources/tvcast.py test  --status --tv IP --res WxH [--bitrate R] [--verbose]
/usr/bin/python3 …/Resources/tvcast.py discover --json --timeout 4
/usr/bin/python3 …/Resources/tvcast.py screens --json
```

The log window shows each exact command line as it runs.

## Files

| File | Purpose |
| --- | --- |
| `Sources/TVCastApp.swift` | App entry point, the `MenuBarExtra`, and the AppDelegate (quit and SIGTERM handling) |
| `Sources/CastController.swift` | Child processes, STATUS parsing, discovery and screen listing, stop escalation (SIGINT, then SIGTERM after 8 s, then SIGKILL), killing orphaned ffmpeg/tvcast-audio, and the log store |
| `Sources/Models.swift` | Codable JSON models, presets, and mapping session state to status text |
| `Sources/ContentView.swift` | The popover UI |
| `Sources/LogWindow.swift` | The log window |
| `Sources/Permissions.swift` | Screen Recording check and request, relaunch, and pasteboard helpers |
| `Tools/make_icon.swift` | Draws the app icon with CoreGraphics |
| `Tools/tvcast-audio.swift` | Audio helper: lossless BlackHole capture to f32le on stdout (see Audio capture) |
| `Info.plist` | Bundle metadata, including `LSUIElement` and `NSLocalNetworkUsageDescription` |
| `build.sh` | Build script |
