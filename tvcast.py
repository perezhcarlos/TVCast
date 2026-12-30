#!/usr/bin/env python3
"""tvcast - mirror the macOS screen to an older Samsung Smart TV over DLNA/UPnP.

Built for 2016-2017 Samsung Tizen TVs (no AirPlay), but should work with most
DLNA MediaRenderers that can play live MPEG-TS over HTTP. Expect 2-5 s of lag.

USAGE
    python3 tvcast.py discover [--timeout S] [--json]   list DLNA renderers on the LAN
    python3 tvcast.py screens [--json]                  list capture screens / audio devices
    python3 tvcast.py start [--tv IP] [--display N] [--res WxH] [--bitrate RATE]
                            [--muxrate auto|RATE|0] [--audio] [--port P] [--status]
    python3 tvcast.py test  [--tv IP] [--res ...] [--bitrate ...] [--port P]
                            [--no-tv] [--bind IP] [--status]   synthetic test pattern
    Add -v/--verbose (before or after the subcommand) for HTTP/SOAP/ffmpeg logs.
    Press Ctrl+C (or send SIGTERM) to stop; the TV is sent Stop and ffmpeg is
    terminated.

RESOLUTION AND BITRATE
    --res accepts any even WxH from 320x240 up to 3840x2160; the usual choices
    are 1280x720, 1920x1080 (default), 2560x1440 and 3840x2160. Above 1080p
    the stream uses H.264 High level 5.1 (4.1 otherwise), which the TV must be
    able to decode. Without --bitrate the video bitrate follows the resolution:
    4M up to 720p, 6M at 1080p, 10M at 1440p, 16M at 2160p.

MACHINE-READABLE OUTPUT (for a GUI driving this script)
    discover --json   stdout is only a JSON array of renderers:
                      {"name","ip","model","manufacturer","control_url",
                       "location","udn"} (empty array if none; exit 0).
    screens --json    stdout is only a JSON object: {"ffmpeg": path|null,
                      "screens": [{"display","index","name"}],
                      "audio": [{"index","name"}], "blackhole": {...}|null}.
    start/test --status
                      stdout carries only status lines, one per state change:
                        STATUS {"state":"...","detail":"...","ts":1700000000.0,...}
                      states: searching, found (+name, ip), starting (+url),
                      connecting (+attempt), waiting_allow, playing (+protocol),
                      tv_stopped, stopping, stopped, error (+code: ffmpeg_missing,
                      no_renderer, screen_permission, blackhole_missing,
                      rejected, ffmpeg_exit, soap, other; a failed
                      tvcast-audio reports blackhole_missing when the device
                      is gone, otherwise other).
    In these modes all human-readable logs go to stderr.

REQUIREMENTS
    * macOS, Python 3.9+ (standard library only).
    * ffmpeg from Homebrew:  brew install ffmpeg
    * Screen Recording permission for the app running this script (Terminal,
      iTerm, ...): System Settings > Privacy & Security > Screen Recording.
    * Mac and TV on the same Wi-Fi/subnet; allow incoming connections for
      Python if the macOS firewall asks.
    * Optional (--audio): BlackHole virtual audio device
      (brew install blackhole-2ch). While casting, the Mac's sound output is
      switched to BlackHole (sound plays on the TV) and restored afterwards;
      --keep-output leaves your own routing (e.g. a Multi-Output Device) alone.
      The app running tvcast needs Microphone permission (BlackHole is an input).
    * Recommended with --audio: the tvcast-audio helper (built from
      TVCastApp/Tools/tvcast-audio.swift by TVCastApp/build.sh). It is looked
      up in $TVCAST_AUDIO_HELPER, next to this script, ../MacOS/ (inside
      TVCast.app), then PATH. Without it tvcast falls back to ffmpeg's own
      avfoundation audio, which drops about 1 in 8 BlackHole buffers (audio
      cuts out on the TV) and warns about it.

HOW IT WORKS
    1. SSDP M-SEARCH finds MediaRenderers; their device description XML gives
       the AVTransport control URL.
    2. ONE ffmpeg process captures the screen (avfoundation), encodes H.264
       with VideoToolbox plus an AAC track (silent unless --audio) and writes
       MPEG-TS to stdout. With --audio, tvcast-audio reads BlackHole with
       AVAudioEngine (no lost buffers) and pipes f32le stereo 48 kHz into
       ffmpeg's stdin. Both are timed on the mach uptime clock: the helper pads
       its start with silence back to an epoch taken just before ffmpeg starts,
       and ffmpeg runs with -copyts -itsoffset -<epoch>, so picture and sound
       share one timeline (measured A/V offset on the TV stream: about 10 ms).
       If the helper dies, the cast stops with an error instead of going on
       without sound.
    3. A small threaded HTTP server re-chunks that TS on packet boundaries and
       fans it out at http://<mac-ip>:<port>/stream.ts to any number of
       clients, starting new clients at a recent keyframe.
    4. SOAP calls (Stop, SetAVTransportURI, Play) point the TV at the stream,
       trying several DLNA protocolInfo variants until the TV actually plays.

TROUBLESHOOTING
    * No TV found: same subnet? Guest/hotel Wi-Fi often isolates clients. On
      the TV: Settings > General > External Device Manager > Device Connection
      Manager - enable Access Notification and allow this Mac in Device List.
    * Accept the "Allow" pop-up on the TV the first time it appears.
    * Black screen / ffmpeg errors: grant Screen Recording permission and
      restart the terminal app. Try `tvcast.py test` to rule out capture issues.
    * TV says the format is unsupported: try --res 1280x720 --bitrate 4M. Many
      2016-2017 TVs cannot decode 1440p/2160p (level 5.1) streams; use 1080p.
    * Too much lag: the TV fills its buffer by bytes, so tvcast pads the TS to a
      constant rate (--muxrate auto, ~1.25x the bitrate). On a Samsung UA32N5300
      this cut lag from ~6 s to ~2-4 s. A higher --muxrate (e.g. 12M) may cut it
      further if the Wi-Fi keeps up; --muxrate 0 disables padding.
    * Offline pipeline check: `tvcast.py test --no-tv` then
      `curl -o x.ts http://127.0.0.1:8089/stream.ts`.
"""

import argparse
import collections
import ctypes
import ctypes.util
import dataclasses
import ipaddress
import json
import os
import queue
import re
import shutil
import signal
import socket
import subprocess
import sys
import threading
import time
import traceback
import urllib.error
import urllib.parse
import urllib.request
import xml.etree.ElementTree as ET
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from typing import Any, Deque, Dict, Iterator, List, Optional, Set, Tuple
from xml.sax.saxutils import escape as _sax_escape

# ---------------------------------------------------------------------------
# Constants
# ---------------------------------------------------------------------------

VERSION = "1.0"
SERVER_STRING = "Linux/3.x UPnP/1.0 tvcast/%s" % VERSION
USER_AGENT = "macOS UPnP/1.0 DLNADOC/1.50 tvcast/%s" % VERSION

SSDP_ADDR = ("239.255.255.250", 1900)
ST_RENDERER = "urn:schemas-upnp-org:device:MediaRenderer:1"
ST_AVTRANSPORT = "urn:schemas-upnp-org:service:AVTransport:1"
AVT_PREFIX = "urn:schemas-upnp-org:service:AVTransport:"
NS_DEVICE = "urn:schemas-upnp-org:device-1-0"
NS_SOAP_ENV = "http://schemas.xmlsoap.org/soap/envelope/"
NS_SOAP_ENC = "http://schemas.xmlsoap.org/soap/encoding/"

STREAM_PATH = "/stream.ts"
DEFAULT_PORT = 8089
FRAMERATE = 30
AUDIO_HELPER = "tvcast-audio"         # Swift helper: lossless BlackHole capture as f32le on stdout
AUDIO_HELPER_EXIT_NO_DEVICE = 2

TS_PACKET = 188
TS_SYNC = 0x47
READ_SIZE = 64 * 1024
RING_BYTES = 3 * 1024 * 1024          # a few seconds of backlog at 6 Mbit/s
CLIENT_QUEUE_CHUNKS = 256             # per-client bounded queue
CLIENT_SOCKET_TIMEOUT = 30            # seconds before a stalled TV is dropped

PLAY_POLL_WINDOW = 20.0               # seconds to wait for each protocolInfo attempt to reach PLAYING
ALLOW_WAIT_WINDOW = 45.0              # extended wait while the TV sits in TRANSITIONING (Allow pop-up)
ALLOW_HINT_AFTER = 8.0                # seconds in TRANSITIONING before hinting about the pop-up
MONITOR_INTERVAL = 5.0

QUOTE_ENTITIES = {'"': "&quot;", "'": "&apos;"}
FATAL_PATTERNS = ("screen recording", "operation not permitted", "input/output error",
                  "not authorized", "permission denied", "error opening input",
                  "unknown input format", "cannot open")
PERMISSION_PATTERNS = ("screen recording", "not permitted", "not authorized", "input/output")

MAX_WIDTH, MAX_HEIGHT = 3840, 2160
# (max pixels, default video bitrate): <=720p 4M, 1080p 6M, 1440p 10M, 2160p 16M
DEFAULT_BITRATES = ((1280 * 720, 4000000), (1920 * 1080, 6000000),
                    (2560 * 1440, 10000000), (MAX_WIDTH * MAX_HEIGHT, 16000000))

# STATUS "error" codes (see --status).
ERROR_CODES = ("ffmpeg_missing", "no_renderer", "screen_permission", "blackhole_missing",
               "rejected", "ffmpeg_exit", "soap", "other")


class TvcastError(Exception):
    """A user-facing error; main() prints it and exits non-zero.

    `code` is the machine-readable reason reported by --status (ERROR_CODES)."""

    def __init__(self, msg: str, code: str = "other") -> None:
        super().__init__(msg)
        self.code = code if code in ERROR_CODES else "other"


# All HTTP calls go to devices on the LAN: bypass macOS/system proxy settings.
_OPENER = urllib.request.build_opener(urllib.request.ProxyHandler({}))


# ---------------------------------------------------------------------------
# Logging
# ---------------------------------------------------------------------------

_VERBOSE = False
_STATUS = False                       # --status: emit STATUS lines on stdout
_MACHINE_OUT: Optional[Any] = None    # real stdout while human output is diverted to stderr
_machine_printed = False              # something was written by machine_print()
_print_lock = threading.Lock()
_status_lock = threading.Lock()


def _stamp() -> str:
    return time.strftime("%H:%M:%S")


def divert_human_output() -> None:
    """--status/--json: keep the real stdout for machine output only.

    Every human-readable print()/log() in this file writes to sys.stdout, so
    pointing sys.stdout at stderr moves all of it (including input() prompts)
    off the machine channel in one place."""
    global _MACHINE_OUT
    if _MACHINE_OUT is None:
        _MACHINE_OUT = sys.stdout
        sys.stdout = sys.stderr


def _write_or_silence(stream: Any, text: str) -> None:
    """Write + flush; if the reader is gone, point the stream's fd at /dev/null
    so neither later writes nor the interpreter's final flush can fail (which
    would raise out of cleanup code or turn exit 0 into 120). Never raises."""
    try:
        stream.write(text)
        stream.flush()
    except (OSError, ValueError):
        try:
            devnull = os.open(os.devnull, os.O_WRONLY)
            os.dup2(devnull, stream.fileno())
            os.close(devnull)
        except (OSError, ValueError, AttributeError):
            pass


def machine_print(text: str) -> None:
    """Write one block of machine-readable output to the real stdout, flushed."""
    global _machine_printed
    _machine_printed = True
    _write_or_silence(_MACHINE_OUT if _MACHINE_OUT is not None else sys.stdout, text + "\n")


def status(state: str, detail: str = "", **extra: Any) -> None:
    """Emit `STATUS {json}` on stdout for --status; a no-op otherwise."""
    if not _STATUS:
        return
    payload: Dict[str, Any] = {"state": state, "detail": detail, "ts": time.time()}
    payload.update(extra)
    line = "STATUS " + json.dumps(payload, separators=(",", ":"))
    with _status_lock:
        machine_print(line)


def log(msg: str) -> None:
    with _print_lock:
        _write_or_silence(sys.stdout, "[%s] %s\n" % (_stamp(), msg))


def vlog(msg: str) -> None:
    if _VERBOSE:
        log("  . " + msg)


def err(msg: str) -> None:
    with _print_lock:
        _write_or_silence(sys.stderr, "[%s] ERROR: %s\n" % (_stamp(), msg))


# ---------------------------------------------------------------------------
# Small helpers
# ---------------------------------------------------------------------------

def xml_escape(text: str) -> str:
    return _sax_escape(text, QUOTE_ENTITIES)


def parse_resolution(text: str) -> Tuple[int, int]:
    m = re.fullmatch(r"\s*(\d{3,4})\s*[xX]\s*(\d{3,4})\s*", text or "")
    if not m:
        raise ValueError("resolution must look like WIDTHxHEIGHT, e.g. 1920x1080, 1280x720, "
                         "2560x1440 or 3840x2160")
    w, h = int(m.group(1)), int(m.group(2))
    if w % 2 or h % 2:
        raise ValueError("width and height must be even numbers")
    if not (320 <= w <= MAX_WIDTH and 240 <= h <= MAX_HEIGHT):
        raise ValueError("resolution must be between 320x240 and %dx%d" % (MAX_WIDTH, MAX_HEIGHT))
    return w, h


def h264_level(width: int, height: int) -> str:
    """H.264 level for h264_videotoolbox: 4.1 up to a 1080p frame size (8160
    macroblocks, i.e. 1920x1088, in any orientation), 5.1 above (1440p/2160p)."""
    return "5.1" if width * height > 1920 * 1088 else "4.1"


def default_bitrate(width: int, height: int) -> int:
    pixels = width * height
    for max_pixels, bps in DEFAULT_BITRATES:
        if pixels <= max_pixels:
            return bps
    return DEFAULT_BITRATES[-1][1]


def parse_bitrate(text: str) -> int:
    m = re.fullmatch(r"\s*(\d+(?:\.\d+)?)\s*([kKmM]?)\s*", text or "")
    if not m:
        raise ValueError("bitrate must look like 6M, 4.5M or 6000k")
    mult = {"": 1, "k": 1000, "m": 1000000}[m.group(2).lower()]
    bps = int(float(m.group(1)) * mult)
    if not 300000 <= bps <= 40000000:
        raise ValueError("bitrate must be between 300k and 40M (use a k or M suffix)")
    return bps


def parse_muxrate(text: str):
    t = (text or "").strip().lower()
    if t == "auto":
        return "auto"
    if t in ("0", "off", "none"):
        return 0
    return parse_bitrate(text)


def _argtype(fn, name: str):
    def wrapper(text: str):
        try:
            return fn(text)
        except ValueError as exc:
            raise argparse.ArgumentTypeError(str(exc))
    wrapper.__name__ = name
    return wrapper


def parse_ip(text: str) -> str:
    try:
        return str(ipaddress.IPv4Address(text.strip()))
    except ValueError:
        raise ValueError("not a valid IPv4 address: %r" % text)


def parse_port(text: str) -> int:
    try:
        port = int(text)
    except ValueError:
        raise ValueError("port must be a number")
    if not 1 <= port <= 65535:
        raise ValueError("port must be between 1 and 65535")
    return port


def local_ip_for(target_ip: str) -> str:
    """Return the local IPv4 address the kernel would use to reach target_ip.

    A UDP connect() sends no packets; it only selects a route/interface."""
    s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
    try:
        s.connect((target_ip, 9))
        return s.getsockname()[0]
    finally:
        s.close()


def default_local_ip() -> Optional[str]:
    for probe in (SSDP_ADDR[0], "10.255.255.255", "192.168.255.255"):
        try:
            ip = local_ip_for(probe)
        except OSError:
            continue
        if ip and not ip.startswith(("0.", "127.")):
            return ip
    return None


def find_ffmpeg() -> Optional[str]:
    path = shutil.which("ffmpeg")
    if path:
        return path
    for cand in ("/opt/homebrew/bin/ffmpeg", "/usr/local/bin/ffmpeg"):
        if os.access(cand, os.X_OK):
            return cand
    return None


def find_audio_helper() -> Optional[str]:
    """The tvcast-audio binary: $TVCAST_AUDIO_HELPER, next to this script,
    ../MacOS/ (inside TVCast.app), then PATH."""
    env = os.environ.get("TVCAST_AUDIO_HELPER")
    if env and not (os.path.isfile(env) and os.access(env, os.X_OK)):
        log("Warning: TVCAST_AUDIO_HELPER=%s is not an executable file; ignoring it" % env)
        env = None
    here = os.path.dirname(os.path.realpath(__file__))
    for cand in (env, os.path.join(here, AUDIO_HELPER), os.path.join(here, "..", "MacOS", AUDIO_HELPER)):
        if cand and os.path.isfile(cand) and os.access(cand, os.X_OK):
            return os.path.abspath(cand)
    return shutil.which(AUDIO_HELPER)


# ---------------------------------------------------------------------------
# Discovery (SSDP + device description)
# ---------------------------------------------------------------------------

@dataclasses.dataclass
class Renderer:
    friendly_name: str
    ip: str
    manufacturer: str
    model_name: str
    location: str
    control_url: str
    service_type: str
    udn: str = ""
    usn: str = ""

    @property
    def model(self) -> str:
        return " ".join(x for x in (self.manufacturer, self.model_name) if x) or "unknown"


def _msearch(st: str, mx: int, host: str) -> bytes:
    return ("M-SEARCH * HTTP/1.1\r\n"
            "HOST: %s:1900\r\n"
            'MAN: "ssdp:discover"\r\n'
            "MX: %d\r\n"
            "ST: %s\r\n"
            "USER-AGENT: %s\r\n\r\n" % (host, mx, st, USER_AGENT)).encode("ascii")


def _parse_ssdp_response(data: bytes) -> Optional[Dict[str, str]]:
    lines = data.decode("utf-8", "replace").splitlines()
    if not lines or not lines[0].upper().startswith("HTTP/") or " 200" not in lines[0]:
        return None
    headers = {}
    for line in lines[1:]:
        if ":" in line:
            key, value = line.split(":", 1)
            headers[key.strip().lower()] = value.strip()
    return headers


def ssdp_search(timeout: float = 3.5, unicast_ip: Optional[str] = None) -> Dict[str, Dict[str, str]]:
    """Send M-SEARCH and collect responses keyed by LOCATION (deduped by USN uuid too)."""
    mx = 2
    host = unicast_ip or SSDP_ADDR[0]
    dest = (unicast_ip, 1900) if unicast_ip else SSDP_ADDR
    sock = socket.socket(socket.AF_INET, socket.SOCK_DGRAM, socket.IPPROTO_UDP)
    found: Dict[str, Dict[str, str]] = {}
    seen_uuids: Set[str] = set()
    try:
        sock.setsockopt(socket.SOL_SOCKET, socket.SO_REUSEADDR, 1)
        sock.setsockopt(socket.IPPROTO_IP, socket.IP_MULTICAST_TTL, 2)
        iface = default_local_ip()
        if iface and not unicast_ip:
            try:
                sock.setsockopt(socket.IPPROTO_IP, socket.IP_MULTICAST_IF, socket.inet_aton(iface))
            except OSError as exc:
                vlog("IP_MULTICAST_IF %s failed: %s" % (iface, exc))
        sock.bind(("", 0))

        def send_all() -> None:
            for st in (ST_RENDERER, ST_AVTRANSPORT):
                try:
                    sock.sendto(_msearch(st, mx, host), dest)
                except OSError as exc:
                    vlog("M-SEARCH send to %s failed: %s" % (dest[0], exc))

        send_all()
        resent = False
        start = time.monotonic()
        deadline = start + timeout
        while True:
            now = time.monotonic()
            if now >= deadline:
                break
            if not resent and now - start >= 1.0:
                send_all()               # UDP is lossy; one retransmission
                resent = True
            sock.settimeout(min(deadline - now, 0.5))
            try:
                data, addr = sock.recvfrom(65507)
            except socket.timeout:
                continue
            except OSError as exc:
                vlog("SSDP receive error: %s" % exc)
                break
            headers = _parse_ssdp_response(data)
            if not headers or not headers.get("location"):
                continue
            loc = headers["location"]
            uuid = headers.get("usn", "").split("::")[0]
            # One root device answers once per ST (and per retransmission):
            # dedupe by LOCATION, and by the USN's uuid part.
            if loc in found or (uuid and uuid in seen_uuids):
                continue
            if uuid:
                seen_uuids.add(uuid)
            headers["_addr"] = addr[0]
            found[loc] = headers
            vlog("SSDP response from %s: %s (%s)" % (addr[0], loc, headers.get("st", "")))
    finally:
        sock.close()
    return found


def _local(tag: str) -> str:
    return tag.rsplit("}", 1)[-1]


def _child(el: ET.Element, name: str) -> Optional[ET.Element]:
    found = el.find("{%s}%s" % (NS_DEVICE, name))
    if found is not None:
        return found
    for c in el:                       # tolerate descriptions without/with odd namespaces
        if _local(c.tag) == name:
            return c
    return None


def _children(el: ET.Element, name: str) -> List[ET.Element]:
    found = el.findall("{%s}%s" % (NS_DEVICE, name))
    return found if found else [c for c in el if _local(c.tag) == name]


def _text(el: Optional[ET.Element], name: str) -> str:
    if el is None:
        return ""
    c = _child(el, name)
    return (c.text or "").strip() if c is not None else ""


def _walk_devices(dev: ET.Element) -> Iterator[ET.Element]:
    yield dev
    dlist = _child(dev, "deviceList")
    if dlist is not None:
        for sub in _children(dlist, "device"):
            yield from _walk_devices(sub)


def parse_description(xml_bytes: bytes, location: str, ip: str, usn: str = "") -> Optional[Renderer]:
    root = ET.fromstring(xml_bytes)
    base = _text(root, "URLBase") or location
    top = _child(root, "device")
    if top is None:
        return None
    best = None
    for dev in _walk_devices(top):
        slist = _child(dev, "serviceList")
        if slist is None:
            continue
        services = []
        for svc in _children(slist, "service"):
            stype = _text(svc, "serviceType")
            ctrl = _text(svc, "controlURL")
            if stype.startswith(AVT_PREFIX) and ctrl:
                services.append((stype, ctrl))
        if not services:
            continue
        services.sort(key=lambda s: 0 if s[0].endswith(":1") else 1)   # prefer AVTransport:1
        cand = (dev, services[0][0], services[0][1])
        if "MediaRenderer" in _text(dev, "deviceType"):
            best = cand
            break
        if best is None:
            best = cand
    if best is None:
        return None
    dev, stype, ctrl = best
    return Renderer(
        friendly_name=_text(dev, "friendlyName") or _text(top, "friendlyName") or ip,
        ip=ip,
        manufacturer=_text(dev, "manufacturer") or _text(top, "manufacturer"),
        model_name=_text(dev, "modelName") or _text(top, "modelName"),
        location=location,
        control_url=urllib.parse.urljoin(base, ctrl),
        service_type=stype,
        udn=_text(dev, "UDN"),
        usn=usn,
    )


def fetch_renderer(location: str, ip: str, usn: str = "", timeout: float = 3.0) -> Optional[Renderer]:
    if urllib.parse.urlsplit(location).scheme.lower() not in ("http", "https"):
        vlog("ignoring LOCATION with unsupported scheme: %s" % location)
        return None
    req = urllib.request.Request(location, headers={"User-Agent": USER_AGENT})
    try:
        with _OPENER.open(req, timeout=timeout) as resp:
            data = resp.read(1024 * 1024)
        return parse_description(data, location, ip, usn)
    except (urllib.error.URLError, socket.timeout, OSError, ET.ParseError, ValueError) as exc:
        vlog("description %s unusable: %s" % (location, exc))
        return None


def _renderers_from(responses: Dict[str, Dict[str, str]]) -> List[Renderer]:
    results: Dict[str, Renderer] = {}
    lock = threading.Lock()

    def worker(loc: str, hdr: Dict[str, str]) -> None:
        ip = urllib.parse.urlsplit(loc).hostname or ""
        try:
            ipaddress.IPv4Address(ip)
        except ValueError:          # hostname, IPv6 or garbage: use the SSDP responder address
            ip = hdr.get("_addr", "")
        r = fetch_renderer(loc, ip, hdr.get("usn", ""))
        if r is not None:
            with lock:
                results[loc] = r

    threads = [threading.Thread(target=worker, args=(loc, hdr), daemon=True)
               for loc, hdr in responses.items()]
    for t in threads:
        t.start()
    for t in threads:
        t.join(4.0)
    unique: Dict[str, Renderer] = {}
    with lock:
        for r in results.values():
            unique.setdefault(r.udn or r.control_url, r)
    return sorted(unique.values(), key=lambda r: (r.ip, r.friendly_name))


def discover(timeout: float = 3.5) -> List[Renderer]:
    log("Searching for DLNA renderers (%.1f s)..." % timeout)
    return _renderers_from(ssdp_search(timeout))


def _is_opencast(r: Renderer) -> bool:
    return (r.manufacturer.lower() == "opencast" or r.model_name.lower() == "opencast"
            or "opencast" in r.friendly_name.lower())


def prefer_opencast(renderers: List[Renderer]) -> List[Renderer]:
    """Where one device runs both OpenCast and another renderer (e.g. HappyCast,
    which has a daily cast quota), keep only OpenCast for that IP."""
    oc_ips = {r.ip for r in renderers if _is_opencast(r)}
    return [r for r in renderers if r.ip not in oc_ips or _is_opencast(r)]


def find_renderer_by_ip(ip: str, timeout: float = 3.5) -> Optional[Renderer]:
    for r in prefer_opencast(discover(timeout)):
        if r.ip == ip:
            if not _is_opencast(r):
                # OpenCast's SSDP reply may have been lost; ask it directly before
                # falling back to another renderer (HappyCast has a daily cast quota).
                oc = fetch_renderer("http://%s:8090/dlna/device.xml" % ip, ip)
                if oc is not None and _is_opencast(oc):
                    return oc
            return r
    vlog("no multicast answer from %s; trying unicast M-SEARCH" % ip)
    for r in prefer_opencast(_renderers_from(ssdp_search(2.5, unicast_ip=ip))):
        if r.ip == ip:
            return r
    for loc in ("http://%s:8090/dlna/device.xml" % ip,   # OpenCast
                "http://%s:9197/dmr" % ip):          # Samsung's usual DMR description URL
        r = fetch_renderer(loc, ip)
        if r is not None:
            return r
    return None


def print_renderers(renderers: List[Renderer]) -> None:
    for i, r in enumerate(renderers, 1):
        print("  %d) %s" % (i, r.friendly_name))
        print("     IP:          %s" % r.ip)
        print("     Model:       %s" % r.model)
        print("     Control URL: %s" % r.control_url)


def print_discovery_checklist() -> None:
    print("""No DLNA renderer (TV) found. Checklist:
  1. Mac and TV must be on the same network/subnet (this Mac: %s).
  2. Some networks isolate devices (hotel/rental/guest Wi-Fi, "client/AP isolation").
  3. On the TV: Settings > General > External Device Manager > Device Connection
     Manager: turn on Access Notification and allow this Mac under Device List.
  4. Accept the "Allow" pop-up on the TV if one appears.
  5. Make sure the TV is fully on (not in standby), then try again
     (or pass --tv <IP> if you know the TV's address).""" % (default_local_ip() or "unknown"))


def pick_renderer(renderers: List[Renderer]) -> Renderer:
    if len(renderers) == 1:
        r = renderers[0]
        log("Using %s (%s, %s)" % (r.friendly_name, r.ip, r.model))
        return r
    print("Several renderers found:")
    print_renderers(renderers)
    if _STATUS:
        # Driven by another program: there is nobody to answer a prompt.
        raise TvcastError("several TVs found (%s); pass --tv IP to choose one"
                          % ", ".join("%s %s" % (r.friendly_name, r.ip) for r in renderers))
    while True:
        try:
            answer = input("Pick a TV [1-%d]: " % len(renderers)).strip()
        except EOFError:
            raise TvcastError("no selection made (stdin closed); use --tv IP")
        if answer.isdigit() and 1 <= int(answer) <= len(renderers):
            return renderers[int(answer) - 1]
        print("Please enter a number between 1 and %d." % len(renderers))


def resolve_renderer(tv_ip: Optional[str]) -> Renderer:
    status("searching", tv_ip or "")
    if tv_ip:
        r = find_renderer_by_ip(tv_ip)
        if r is None:
            print_discovery_checklist()
            raise TvcastError("no DLNA MediaRenderer with AVTransport found at %s" % tv_ip,
                              "no_renderer")
        log("Found %s (%s) at %s" % (r.friendly_name, r.model, r.ip))
    else:
        renderers = prefer_opencast(discover())
        if not renderers:
            print_discovery_checklist()
            raise TvcastError("no TV found", "no_renderer")
        r = pick_renderer(renderers)
    status("found", r.model, name=r.friendly_name, ip=r.ip)
    return r


# ---------------------------------------------------------------------------
# AVFoundation devices and ffmpeg command line
# ---------------------------------------------------------------------------

@dataclasses.dataclass
class AvfDevices:
    video: List[Tuple[int, str]]
    audio: List[Tuple[int, str]]

    @property
    def screens(self) -> List[Tuple[int, str]]:
        return [d for d in self.video if d[1].lower().startswith("capture screen")]


_AVF_LINE = re.compile(r"^\[[^\]]*\]\s*\[(\d+)\]\s*(.+?)\s*$")


def list_avf_devices(ffmpeg: str) -> AvfDevices:
    try:
        proc = subprocess.run([ffmpeg, "-hide_banner", "-f", "avfoundation", "-list_devices", "true", "-i", ""],
                              stdin=subprocess.DEVNULL, stdout=subprocess.PIPE, stderr=subprocess.PIPE,
                              timeout=20)
    except subprocess.TimeoutExpired:
        raise TvcastError("ffmpeg timed out while listing avfoundation devices")
    devs = AvfDevices([], [])
    section = None
    for line in proc.stderr.decode("utf-8", "replace").splitlines():
        if "AVFoundation video devices" in line:
            section = devs.video
            continue
        if "AVFoundation audio devices" in line:
            section = devs.audio
            continue
        m = _AVF_LINE.match(line)
        if m and section is not None:
            section.append((int(m.group(1)), m.group(2)))
    return devs


def resolve_screen(devs: AvfDevices, display: int) -> Tuple[int, str]:
    screens = devs.screens
    if not screens:
        raise TvcastError("ffmpeg reports no 'Capture screen' devices. Grant Screen Recording "
                          "permission (System Settings > Privacy & Security > Screen Recording) "
                          "to the app running tvcast (Terminal or TVCast) and restart it.", "screen_permission")
    for idx, name in screens:
        if name.lower() == "capture screen %d" % display:
            return idx, name
    if 0 <= display < len(screens):
        return screens[display]
    raise TvcastError("--display %d does not exist; available: %s"
                      % (display, ", ".join("%d (%s)" % (i, n) for i, (_, n) in enumerate(screens))))


def find_blackhole(devs: AvfDevices) -> Optional[Tuple[int, str]]:
    for idx, name in devs.audio:
        if "blackhole" in name.lower():
            return idx, name
    return None


def build_ffmpeg_cmd(ffmpeg: str, width: int, height: int, bitrate: int, source: str,
                     screen_index: Optional[int] = None, audio_index: Optional[int] = None,
                     muxrate: int = 0, audio_epoch: Optional[float] = None) -> List[str]:
    """`audio_epoch` (screen only): audio arrives on stdin from tvcast-audio as
    f32le stereo 48 kHz whose sample 0 was captured at that mach uptime
    (CLOCK_UPTIME_RAW). avfoundation video PTS are on the same clock, so
    -copyts plus -itsoffset -epoch puts both on one timeline starting at 0.
    Otherwise `audio_index` captures audio with avfoundation (lossy: it drops
    ~1 in 8 BlackHole buffers) and None sends silence."""
    piped = audio_epoch is not None
    cmd = [ffmpeg, "-hide_banner", "-nostdin", "-nostats", "-loglevel", "info"]
    if piped:
        cmd += ["-copyts"]
    if source == "screen":
        audio_part = str(audio_index) if audio_index is not None and not piped else "none"
        if piped:
            cmd += ["-itsoffset", "-%.6f" % audio_epoch]
        cmd += ["-f", "avfoundation", "-capture_cursor", "1", "-capture_mouse_clicks", "0",
                "-framerate", str(FRAMERATE), "-pixel_format", "uyvy422",
                "-thread_queue_size", "1024", "-i", "%d:%s" % (screen_index, audio_part)]
    else:
        # lavfi sources are not real-time by themselves; -re paces them at 1x.
        cmd += ["-re", "-f", "lavfi", "-i", "testsrc2=size=%dx%d:rate=%d" % (width, height, FRAMERATE)]
    if piped:
        cmd += ["-f", "f32le", "-ar", "48000", "-ac", "2", "-channel_layout", "stereo",
                "-thread_queue_size", "4096", "-i", "pipe:0"]
        audio_map = "1:a:0"
    elif audio_index is None:
        # Always ship an AAC track: many TVs refuse or stall on video-only TS.
        cmd += ["-re", "-f", "lavfi", "-i", "anullsrc=channel_layout=stereo:sample_rate=48000"]
        audio_map = "1:a:0"
    else:
        audio_map = "0:a:0"
    vf = ("scale={w}:{h}:force_original_aspect_ratio=decrease:force_divisible_by=2,"
          "pad={w}:{h}:(ow-iw)/2:(oh-ih)/2:color=black,setsar=1,format=nv12").format(w=width, h=height)
    cmd += ["-map", "0:v:0", "-map", audio_map,
            "-vf", vf, "-fps_mode", "cfr", "-r", str(FRAMERATE),
            "-c:v", "h264_videotoolbox", "-profile:v", "high", "-level", h264_level(width, height),
            "-b:v", str(bitrate), "-maxrate", str(bitrate), "-bufsize", str(bitrate * 2),
            "-g", str(FRAMERATE), "-bf", "0", "-realtime", "1", "-allow_sw", "1", "-pix_fmt", "nv12"]
    if piped or audio_index is not None:
        # Pad/trim audio to its timestamps (avfoundation's dropped buffers;
        # the pipe has no gaps) so it stays on the video timeline.
        cmd += ["-af", "aresample=async=1"]
    cmd += ["-c:a", "aac", "-b:a", "128k", "-ac", "2", "-ar", "48000",
            "-max_muxing_queue_size", "1024",
            "-flush_packets", "1", "-muxdelay", "0", "-muxpreload", "0",
            "-mpegts_flags", "+resend_headers+pat_pmt_at_frames"]
    if muxrate:
        # Constant-rate TS (null-packet padding): the TV fills its playback
        # buffer by bytes, so a steady rate keeps a still screen from
        # stretching that buffer into many seconds of lag.
        cmd += ["-muxrate", str(muxrate)]
    cmd += ["-f", "mpegts", "pipe:1"]
    return cmd


# ---------------------------------------------------------------------------
# MPEG-TS helpers
# ---------------------------------------------------------------------------

class TsRechunker:
    """Turns arbitrary byte reads into chunks of whole 188-byte TS packets."""

    def __init__(self) -> None:
        self._buf = bytearray()
        self.resyncs = 0

    def _resync(self, pos: int) -> int:
        buf = self._buf
        i = buf.find(b"\x47", pos)
        while i != -1:
            if i + TS_PACKET >= len(buf) or buf[i + TS_PACKET] == TS_SYNC:
                return i
            i = buf.find(b"\x47", i + 1)
        return len(buf)

    def feed(self, data: bytes) -> List[bytes]:
        buf = self._buf
        buf.extend(data)
        out: List[bytes] = []
        pos = 0
        if buf and buf[0] != TS_SYNC:
            self.resyncs += 1
            pos = self._resync(0)
        out_start = pos
        while len(buf) - pos >= TS_PACKET:
            if buf[pos] == TS_SYNC:
                pos += TS_PACKET
                continue
            if pos > out_start:
                out.append(bytes(buf[out_start:pos]))
            self.resyncs += 1
            pos = self._resync(pos + 1)
            out_start = pos
        if pos > out_start:
            out.append(bytes(buf[out_start:pos]))
        del buf[:pos]
        return out


class TsAnalyzer:
    """Tracks PAT/PMT and splits chunks so a keyframe begins a new segment."""

    def __init__(self) -> None:
        self.pmt_pid: Optional[int] = None
        self.video_pid: Optional[int] = None
        self.last_pat = b""
        self.last_pmt = b""
        self.keyframes = 0

    @staticmethod
    def _payload_offset(chunk: bytes, off: int) -> Optional[int]:
        afc = (chunk[off + 3] >> 4) & 3
        p = off + 4
        if afc & 2:
            p += 1 + chunk[p]
        if not afc & 1 or p >= off + TS_PACKET:
            return None
        return p

    def _section(self, chunk: bytes, off: int) -> Optional[bytes]:
        p = self._payload_offset(chunk, off)
        if p is None:
            return None
        p += 1 + chunk[p]                       # pointer_field
        end = off + TS_PACKET
        return chunk[p:end] if p < end else None

    def _parse_pat(self, chunk: bytes, off: int) -> None:
        s = self._section(chunk, off)
        if not s or len(s) < 12 or s[0] != 0x00:
            return
        sec_len = ((s[1] & 0x0F) << 8) | s[2]
        end = min(3 + sec_len - 4, len(s))
        for i in range(8, end - 3, 4):
            prog = (s[i] << 8) | s[i + 1]
            pid = ((s[i + 2] & 0x1F) << 8) | s[i + 3]
            if prog != 0:
                self.pmt_pid = pid
                return

    def _parse_pmt(self, chunk: bytes, off: int) -> None:
        s = self._section(chunk, off)
        if not s or len(s) < 16 or s[0] != 0x02:
            return
        sec_len = ((s[1] & 0x0F) << 8) | s[2]
        end = min(3 + sec_len - 4, len(s))
        j = 12 + (((s[10] & 0x0F) << 8) | s[11])
        while j + 5 <= end:
            stype = s[j]
            pid = ((s[j + 1] & 0x1F) << 8) | s[j + 2]
            if stype in (0x1B, 0x24, 0x02, 0x10) and self.video_pid is None:
                self.video_pid = pid
            j += 5 + (((s[j + 3] & 0x0F) << 8) | s[j + 4])

    def _is_keyframe(self, chunk: bytes, off: int) -> bool:
        afc = (chunk[off + 3] >> 4) & 3
        if afc & 2 and chunk[off + 4] > 0 and chunk[off + 5] & 0x40:
            return True                          # random_access_indicator
        p = self._payload_offset(chunk, off)
        if p is None:
            return False
        payload = chunk[p:off + TS_PACKET]
        i = payload.find(b"\x00\x00\x01")
        while i != -1 and i + 3 < len(payload):
            if payload[i + 3] & 0x1F in (5, 7):  # IDR slice or SPS
                return True
            i = payload.find(b"\x00\x00\x01", i + 3)
        return False

    def split(self, chunk: bytes) -> List[Tuple[bytes, bool]]:
        segments: List[Tuple[bytes, bool]] = []
        seg_start, cur_key, last_pat_off = 0, False, -1
        for off in range(0, len(chunk), TS_PACKET):
            b1 = chunk[off + 1]
            pid = ((b1 & 0x1F) << 8) | chunk[off + 2]
            pusi = b1 & 0x40
            if pid == 0:
                if pusi:
                    self._parse_pat(chunk, off)
                    self.last_pat = chunk[off:off + TS_PACKET]
                last_pat_off = off
            elif pid == self.pmt_pid:
                if pusi:
                    self._parse_pmt(chunk, off)
                    self.last_pmt = chunk[off:off + TS_PACKET]
            elif pusi and pid == self.video_pid and self._is_keyframe(chunk, off):
                self.keyframes += 1
                # Start the key segment at the PAT/PMT emitted right before the frame.
                cut = last_pat_off if 0 <= off - last_pat_off <= 4 * TS_PACKET and last_pat_off >= seg_start else off
                if cut > seg_start:
                    segments.append((chunk[seg_start:cut], cur_key))
                seg_start, cur_key = cut, True
        if seg_start < len(chunk):
            segments.append((chunk[seg_start:], cur_key))
        return segments

    @property
    def psi(self) -> bytes:
        return self.last_pat + self.last_pmt if self.last_pat and self.last_pmt else b""


# ---------------------------------------------------------------------------
# Broadcaster: one ffmpeg, many HTTP clients
# ---------------------------------------------------------------------------

Segment = collections.namedtuple("Segment", "data is_key psi")


class _Client:
    __slots__ = ("q", "addr", "drops", "skip")

    def __init__(self, addr: str) -> None:
        self.q: "queue.Queue[Optional[bytes]]" = queue.Queue(maxsize=CLIENT_QUEUE_CHUNKS)
        self.addr = addr
        self.drops = 0
        self.skip = 0       # 1: leave out video from the next keyframe on, 2: doing so until the one after


def _without_pid(data: bytes, pid: int) -> bytes:
    """`data` (whole TS packets) minus the packets of one stream."""
    return b"".join(data[i:i + TS_PACKET] for i in range(0, len(data), TS_PACKET)
                    if ((data[i + 1] & 0x1F) << 8 | data[i + 2]) != pid)


def _put_drop_oldest(client: _Client, item: Optional[bytes]) -> None:
    while True:
        try:
            client.q.put_nowait(item)
            return
        except queue.Full:
            try:
                client.q.get_nowait()
                client.drops += 1
            except queue.Empty:
                pass


class Broadcaster:
    def __init__(self, cmd: List[str], ring_bytes: int = RING_BYTES,
                 helper_cmd: Optional[List[str]] = None) -> None:
        self.cmd = cmd
        self.helper_cmd = helper_cmd        # tvcast-audio, writing into ffmpeg's stdin
        self.ring_bytes = ring_bytes
        self.proc: Optional[subprocess.Popen] = None
        self.helper: Optional[subprocess.Popen] = None
        self.helper_error = ""              # set when tvcast-audio died; ffmpeg is then stopped
        self.helper_code = "other"          # STATUS error code for helper_error
        self.lock = threading.Lock()
        self.clients: Set[_Client] = set()
        self.ring: Deque[Segment] = collections.deque()
        self.ring_size = 0
        self.rechunker = TsRechunker()
        self.analyzer = TsAnalyzer()
        self.bytes_in = 0
        self.first_data = threading.Event()
        self.ended = threading.Event()
        self.stderr_tail: Deque[str] = collections.deque(maxlen=40)
        self.fatal_lines: List[str] = []
        self.permission_denied = False      # ffmpeg stderr looked like a denied screen capture
        self._stopping = False
        self._threads: List[threading.Thread] = []

    def start(self) -> None:
        vlog("ffmpeg command: " + " ".join(self.cmd))
        # New session: Ctrl+C in the terminal reaches only us; we stop ffmpeg
        # ourselves after telling the TV to stop. If we die, ffmpeg gets EPIPE.
        try:
            self.proc = subprocess.Popen(self.cmd, stdin=subprocess.PIPE if self.helper_cmd else subprocess.DEVNULL,
                                         stdout=subprocess.PIPE, stderr=subprocess.PIPE, bufsize=0,
                                         start_new_session=True)
        except OSError as exc:
            raise TvcastError("could not start ffmpeg (%s): %s" % (self.cmd[0], exc),
                              "ffmpeg_missing" if isinstance(exc, FileNotFoundError) else "ffmpeg_exit")
        targets = [(self._read_stdout, "ts-reader"), (self._read_stderr, "ffmpeg-stderr")]
        if self.helper_cmd:
            vlog("audio helper command: " + " ".join(self.helper_cmd))
            assert self.proc.stdin is not None
            try:
                # The helper writes straight into ffmpeg's stdin; it exits on
                # EPIPE when ffmpeg goes and polls getppid() in case we die.
                self.helper = subprocess.Popen(self.helper_cmd, stdin=subprocess.DEVNULL, stdout=self.proc.stdin,
                                               stderr=subprocess.PIPE, start_new_session=True)
            except OSError as exc:
                self.stop()
                raise TvcastError("could not start the audio helper (%s): %s" % (self.helper_cmd[0], exc))
            finally:
                self.proc.stdin.close()
            targets.append((self._read_helper_stderr, "audio-helper-stderr"))
        for target, name in targets:
            t = threading.Thread(target=target, name=name, daemon=True)
            t.start()
            self._threads.append(t)

    @property
    def returncode(self) -> Optional[int]:
        return self.proc.poll() if self.proc else None

    def _read_stdout(self) -> None:
        assert self.proc is not None and self.proc.stdout is not None
        fd = self.proc.stdout.fileno()
        try:
            while True:
                try:
                    data = os.read(fd, READ_SIZE)
                except OSError:
                    break
                if not data:
                    break
                self.bytes_in += len(data)
                for chunk in self.rechunker.feed(data):
                    self._publish(chunk)
                    self.first_data.set()
        finally:
            with self.lock:
                for c in self.clients:
                    _put_drop_oldest(c, None)
            self.ended.set()

    def _publish(self, chunk: bytes) -> None:
        for data, is_key in self.analyzer.split(chunk):
            seg = Segment(data, is_key, self.analyzer.psi if is_key else b"")
            with self.lock:
                self.ring.append(seg)
                self.ring_size += len(data)
                while self.ring_size > self.ring_bytes and len(self.ring) > 1:
                    self.ring_size -= len(self.ring.popleft().data)
                for c in self.clients:
                    if c.skip and is_key:
                        c.skip = 2 if c.skip == 1 else 0
                    if c.skip == 2 and self.analyzer.video_pid is not None:
                        rest = _without_pid(data, self.analyzer.video_pid)
                        if rest:
                            _put_drop_oldest(c, rest)
                    else:
                        _put_drop_oldest(c, data)

    def _read_stderr(self) -> None:
        assert self.proc is not None and self.proc.stderr is not None
        warned = False
        for raw in iter(self.proc.stderr.readline, b""):
            line = raw.decode("utf-8", "replace").rstrip()
            if not line:
                continue
            self.stderr_tail.append(line)
            low = line.lower()
            if any(p in low for p in FATAL_PATTERNS) and not self._stopping:
                self.fatal_lines.append(line)
                err("ffmpeg: " + line)
                if not warned and any(p in low for p in PERMISSION_PATTERNS):
                    warned = True
                    self.permission_denied = True
                    err("This usually means macOS denied screen capture. Grant Screen Recording "
                        "permission to the app running tvcast (System Settings > Privacy & Security > "
                        "Screen Recording), quit and reopen it, then retry.")
            else:
                vlog("ffmpeg: " + line)

    def _read_helper_stderr(self) -> None:
        """Logs tvcast-audio's stderr; if it dies on its own, stops ffmpeg so
        the session fails (ffmpeg would otherwise go on without audio)."""
        assert self.helper is not None and self.helper.stderr is not None
        fatal = ""
        for raw in iter(self.helper.stderr.readline, b""):
            line = raw.decode("utf-8", "replace").rstrip()
            if not line:
                continue
            if "error:" in line and not self._stopping:
                fatal = line
                err(line)
            else:
                vlog(line)
        code = self.helper.wait()
        # Exit 0 means a signal, ffmpeg closing the pipe, or our own exit:
        # never the helper's fault.
        if code == 0 or self._stopping:
            return
        self.helper_error = fatal or "%s exited unexpectedly (exit code %s)" % (AUDIO_HELPER, code)
        if code == AUDIO_HELPER_EXIT_NO_DEVICE:
            self.helper_code = "blackhole_missing"
        proc = self.proc
        if proc is not None and proc.poll() is None:
            # SIGKILL: ffmpeg defers SIGTERM while still opening its inputs and
            # would stream video without audio for a few seconds meanwhile.
            proc.kill()

    def subscribe(self, addr: str) -> _Client:
        client = _Client(addr)
        with self.lock:
            segs = list(self.ring)
            start = None
            for i in range(len(segs) - 1, -1, -1):
                if segs[i].is_key:
                    start = i
                    break
            if start is not None:
                first = segs[start]
                pid0 = len(first.data) >= 3 and ((first.data[1] & 0x1F) << 8 | first.data[2]) == 0
                if first.psi and not pid0:
                    _put_drop_oldest(client, first.psi)
                for seg in segs[start:]:
                    _put_drop_oldest(client, seg.data)
                vlog("client %s starts from keyframe backlog (%d segments)" % (addr, len(segs) - start))
            if self.ended.is_set():
                _put_drop_oldest(client, None)
            self.clients.add(client)
        return client

    def unsubscribe(self, client: _Client) -> None:
        with self.lock:
            self.clients.discard(client)

    def skip_video(self, ip: str) -> bool:
        """Leaves out one keyframe interval of video (sound goes on) for the
        clients at `ip`, so that a player that fell behind can catch up."""
        with self.lock:
            hit = [c for c in self.clients if c.addr.rsplit(":", 1)[0] == ip and not c.skip]
            for c in hit:
                c.skip = 1
        return bool(hit)

    def client_count(self) -> int:
        with self.lock:
            return len(self.clients)

    def wait_ready(self, timeout: float, stop_event: Optional[threading.Event] = None) -> bool:
        deadline = time.monotonic() + timeout
        while time.monotonic() < deadline:
            if self.first_data.wait(0.2):
                return not self.helper_error
            if self.ended.is_set() or self.returncode is not None or self.helper_error:
                return False
            if stop_event is not None and stop_event.is_set():
                return False
        return self.first_data.is_set()

    def stop(self) -> None:
        self._stopping = True
        proc = self.proc
        if proc is not None and proc.poll() is None:
            proc.terminate()
            try:
                proc.wait(3)
            except subprocess.TimeoutExpired:
                vlog("ffmpeg did not exit after SIGTERM; killing it")
                proc.kill()
                try:
                    proc.wait(2)
                except subprocess.TimeoutExpired:
                    err("ffmpeg (pid %d) could not be killed" % proc.pid)
        helper = self.helper
        if helper is not None and helper.poll() is None:
            helper.terminate()
            try:
                helper.wait(2)
            except subprocess.TimeoutExpired:
                vlog("%s did not exit after SIGTERM; killing it" % AUDIO_HELPER)
                helper.kill()
                try:
                    helper.wait(2)
                except subprocess.TimeoutExpired:
                    err("%s (pid %d) could not be killed" % (AUDIO_HELPER, helper.pid))
        for t in self._threads:
            t.join(2)
        if helper is not None and helper.stderr:
            try:
                helper.stderr.close()
            except OSError:
                pass
        if proc is not None:
            for f in (proc.stdout, proc.stderr):
                try:
                    if f:
                        f.close()
                except OSError:
                    pass


# ---------------------------------------------------------------------------
# HTTP server
# ---------------------------------------------------------------------------

@dataclasses.dataclass(frozen=True)
class ProtocolAttempt:
    label: str
    protocol_info: str
    mime: str

    @property
    def content_features(self) -> Optional[str]:
        fourth = self.protocol_info.split(":", 3)[3]
        return None if fourth == "*" else fourth


_DLNA_FLAGS = "DLNA.ORG_OP=00;DLNA.ORG_CI=0;DLNA.ORG_FLAGS=01700000000000000000000000000000"
PROTOCOL_ATTEMPTS = (
    ProtocolAttempt("a", "http-get:*:video/mpeg:" + _DLNA_FLAGS, "video/mpeg"),
    ProtocolAttempt("b", "http-get:*:video/mpeg:DLNA.ORG_PN=AVC_TS_HD_50_AC3_ISO;" + _DLNA_FLAGS, "video/mpeg"),
    ProtocolAttempt("c", "http-get:*:video/mpeg:*", "video/mpeg"),
    ProtocolAttempt("d", "http-get:*:video/mp2t:*", "video/mp2t"),
)


class StreamState:
    """Shared, mutable state between the HTTP handlers and the SOAP logic."""

    def __init__(self) -> None:
        self.lock = threading.Lock()
        self.attempt = PROTOCOL_ATTEMPTS[0]
        self.stream_gets = 0
        self.stream_heads = 0
        self.clients_seen: Set[str] = set()
        self.transport_state = ""
        self.get_times: Deque[float] = collections.deque(maxlen=1000)   # monotonic

    def set_attempt(self, attempt: ProtocolAttempt) -> None:
        with self.lock:
            self.attempt = attempt

    def get_attempt(self) -> ProtocolAttempt:
        with self.lock:
            return self.attempt

    def note_request(self, method: str, client: str) -> None:
        with self.lock:
            if method == "GET":
                self.stream_gets += 1
                self.get_times.append(time.monotonic())
            else:
                self.stream_heads += 1
            self.clients_seen.add(client)

    def gets_since(self, t: float) -> int:
        with self.lock:
            return sum(1 for g in self.get_times if g >= t)


def parse_range_start(value: Optional[str]) -> Optional[int]:
    """Return the start offset of a 'bytes=N-' style Range header, or None if absent/malformed."""
    if not value:
        return None
    m = re.match(r"\s*bytes\s*=\s*(\d+)\s*-\s*(\d*)\s*(,.*)?$", value, re.IGNORECASE)
    if not m:
        return None
    try:
        return int(m.group(1))
    except ValueError:
        return None


class StreamServer(ThreadingHTTPServer):
    daemon_threads = True
    block_on_close = False          # server_close() must not wait for streaming threads
    allow_reuse_address = True

    def __init__(self, addr: Tuple[str, int], broadcaster: Broadcaster, state: StreamState) -> None:
        self.broadcaster = broadcaster
        self.state = state
        self.stopping = threading.Event()
        super().__init__(addr, StreamHandler)


class StreamHandler(BaseHTTPRequestHandler):
    # HTTP/1.1 with "Connection: close" and NO Content-Length: the body is
    # delimited by closing the socket. A live stream has no length, and many
    # DLNA TVs (Samsung included) mishandle chunked Transfer-Encoding for
    # media, so a close-delimited body is the most compatible framing.
    protocol_version = "HTTP/1.1"
    timeout = CLIENT_SOCKET_TIMEOUT
    server: StreamServer

    def version_string(self) -> str:
        return SERVER_STRING

    def log_message(self, fmt: str, *args: Any) -> None:
        vlog("http %s - %s" % (self.client_address[0], fmt % args))

    def do_HEAD(self) -> None:
        self._handle(head=True)

    def do_GET(self) -> None:
        self._handle(head=False)

    def _handle(self, head: bool) -> None:
        self.close_connection = True
        path = urllib.parse.urlsplit(self.path).path
        client = "%s:%d" % self.client_address[:2]
        if _VERBOSE:
            hdrs = "; ".join("%s: %s" % (k, v) for k, v in self.headers.items())
            vlog("%s %s from %s Range=%r headers={%s}" % (self.command, self.path, client,
                                                          self.headers.get("Range"), hdrs))
        if path == STREAM_PATH:
            self._stream(head, client)
        elif path == "/":
            self._status(head)
        else:
            body = b"not found\n"
            self.send_response(404)
            self.send_header("Content-Type", "text/plain; charset=utf-8")
            self.send_header("Content-Length", str(len(body)))
            self.send_header("Connection", "close")
            self.end_headers()
            if not head:
                self.wfile.write(body)

    def _status(self, head: bool) -> None:
        b = self.server.broadcaster
        st = self.server.state
        attempt = st.get_attempt()
        host, port = self.server.server_address[:2]
        lines = ["tvcast %s" % VERSION,
                 "stream:         http://%s:%d%s" % (host, port, STREAM_PATH),
                 "ffmpeg running: %s" % ("yes" if b.returncode is None else "no (exit %s)" % b.returncode),
                 "bytes produced: %d" % b.bytes_in,
                 "keyframes:      %d" % b.analyzer.keyframes,
                 "clients now:    %d" % b.client_count(),
                 "stream GETs:    %d (HEADs %d)" % (st.stream_gets, st.stream_heads),
                 "protocolInfo:   (%s) %s" % (attempt.label, attempt.protocol_info)]
        body = ("\n".join(lines) + "\n").encode("utf-8")
        self.send_response(200)
        self.send_header("Content-Type", "text/plain; charset=utf-8")
        self.send_header("Content-Length", str(len(body)))
        self.send_header("Cache-Control", "no-cache")
        self.send_header("Connection", "close")
        self.end_headers()
        if not head:
            self.wfile.write(body)

    def _stream(self, head: bool, client: str) -> None:
        attempt = self.server.state.get_attempt()
        start = parse_range_start(self.headers.get("Range"))
        code = 206 if start else 200        # bytes=0- or no/malformed Range -> 200
        self.server.state.note_request(self.command, client)
        try:
            self.send_response(code)
            self.send_header("Content-Type", attempt.mime)
            if code == 206:
                self.send_header("Content-Range", "bytes %d-*/*" % start)
            else:
                # Live stream: no byte-accurate seeking is possible; Range requests
                # are tolerated (answered from the live edge) but not advertised.
                self.send_header("Accept-Ranges", "none")
            self.send_header("transferMode.dlna.org", "Streaming")
            if attempt.content_features:
                self.send_header("contentFeatures.dlna.org", attempt.content_features)
            if self.headers.get("realTimeInfo.dlna.org") is not None:
                self.send_header("realTimeInfo.dlna.org", "DLNA.ORG_TLAG=*")
            self.send_header("Cache-Control", "no-cache")
            self.send_header("Pragma", "no-cache")
            self.send_header("Connection", "close")
            self.end_headers()
        except OSError as exc:      # TV reset the connection before/while we answered
            vlog("client %s gone during headers: %s" % (client, exc))
            return
        if head:
            return
        b = self.server.broadcaster
        sub = b.subscribe(client)
        log("TV/client %s connected to the stream (%s, protocolInfo %s)" % (client, code, attempt.label))
        sent = 0
        try:
            while not self.server.stopping.is_set():
                try:
                    chunk = sub.q.get(timeout=1.0)
                except queue.Empty:
                    if b.ended.is_set():
                        break
                    continue
                if chunk is None:
                    break
                self.wfile.write(chunk)
                sent += len(chunk)
        except (BrokenPipeError, ConnectionResetError, socket.timeout, OSError) as exc:
            vlog("client %s write ended: %s" % (client, exc))
        finally:
            b.unsubscribe(sub)
            log("Client %s disconnected after %.1f MB%s" % (
                client, sent / 1e6, (", %d chunks dropped (slow client)" % sub.drops) if sub.drops else ""))


def start_http_server(bind_ip: str, port: int, broadcaster: Broadcaster,
                      state: StreamState) -> Tuple[StreamServer, threading.Thread]:
    try:
        server = StreamServer((bind_ip, port), broadcaster, state)
    except OSError as exc:
        log("Port %d on %s unavailable (%s); using a free port" % (port, bind_ip, exc.strerror or exc))
        try:
            server = StreamServer((bind_ip, 0), broadcaster, state)
        except OSError as exc2:
            raise TvcastError("cannot bind HTTP server on %s: %s" % (bind_ip, exc2))
    t = threading.Thread(target=server.serve_forever, kwargs={"poll_interval": 0.5},
                         name="http", daemon=True)
    t.start()
    return server, t


# ---------------------------------------------------------------------------
# SOAP / AVTransport
# ---------------------------------------------------------------------------

class SoapError(Exception):
    """Transport-level failure (timeout, refused, unparsable response)."""

    def __init__(self, msg: str, http_status: Optional[int] = None) -> None:
        super().__init__(msg)
        self.http_status = http_status


class SoapFault(SoapError):
    def __init__(self, code: Optional[str], description: str, http_status: Optional[int] = None) -> None:
        super().__init__("UPnP fault %s: %s" % (code or "?", description), http_status)
        self.code = code
        self.description = description


def _parse_fault(body: bytes) -> Optional[Tuple[Optional[str], str]]:
    try:
        root = ET.fromstring(body)
    except ET.ParseError:
        return None
    code = desc = None
    for el in root.iter():
        name = _local(el.tag)
        if name == "errorCode":
            code = (el.text or "").strip()
        elif name == "errorDescription":
            desc = (el.text or "").strip()
        elif name == "faultstring" and desc is None:
            desc = (el.text or "").strip()
    if code is None and desc is None:
        return None
    return code, desc or ""


def soap_call(control_url: str, service_type: str, action: str, args: List[Tuple[str, str]],
              timeout: float = 5.0, verbose: bool = False) -> Dict[str, str]:
    arg_xml = "".join("<%s>%s</%s>" % (k, xml_escape(str(v)), k) for k, v in args)
    envelope = ('<?xml version="1.0" encoding="utf-8"?>\n'
                '<s:Envelope xmlns:s="%s" s:encodingStyle="%s"><s:Body>'
                '<u:%s xmlns:u="%s">%s</u:%s></s:Body></s:Envelope>'
                % (NS_SOAP_ENV, NS_SOAP_ENC, action, service_type, arg_xml, action)).encode("utf-8")
    req = urllib.request.Request(control_url, data=envelope, method="POST", headers={
        "Content-Type": 'text/xml; charset="utf-8"',
        "SOAPACTION": '"%s#%s"' % (service_type, action),
        "User-Agent": USER_AGENT,
        "Connection": "close",
    })
    if verbose:
        vlog("SOAP -> %s %s" % (action, control_url))
    try:
        with _OPENER.open(req, timeout=timeout) as resp:
            body = resp.read()
    except urllib.error.HTTPError as exc:
        body = exc.read() or b""
        if verbose:
            vlog("SOAP <- %s HTTP %d: %s" % (action, exc.code, body.decode("utf-8", "replace")))
        fault = _parse_fault(body)
        if fault:
            raise SoapFault(fault[0], fault[1], exc.code)
        raise SoapError("HTTP %d %s" % (exc.code, exc.reason), exc.code)
    except (urllib.error.URLError, socket.timeout, OSError) as exc:
        reason = getattr(exc, "reason", exc)
        raise SoapError("%s failed: %s" % (action, reason))
    if verbose:
        vlog("SOAP <- %s: %s" % (action, body.decode("utf-8", "replace")))
    try:
        root = ET.fromstring(body)
    except ET.ParseError as exc:
        raise SoapError("unparsable %s response: %s" % (action, exc))
    fault = _parse_fault(body)
    if fault and any(_local(e.tag) == "Fault" for e in root.iter()):
        raise SoapFault(fault[0], fault[1], 200)
    result: Dict[str, str] = {}
    for el in root.iter():
        if _local(el.tag) == action + "Response":
            for c in el:
                result[_local(c.tag)] = (c.text or "").strip()
            break
    return result


def build_didl(url: str, protocol_info: str, title: str = "tvcast") -> str:
    return ('<DIDL-Lite xmlns="urn:schemas-upnp-org:metadata-1-0/DIDL-Lite/" '
            'xmlns:dc="http://purl.org/dc/elements/1.1/" '
            'xmlns:upnp="urn:schemas-upnp-org:metadata-1-0/upnp/" '
            'xmlns:sec="http://www.sec.co.kr/">'
            '<item id="0" parentID="-1" restricted="1">'
            '<dc:title>%s</dc:title>'
            '<upnp:class>object.item.videoItem</upnp:class>'
            '<res protocolInfo="%s">%s</res>'
            '</item></DIDL-Lite>' % (xml_escape(title), xml_escape(protocol_info), xml_escape(url)))


class AVTransport:
    def __init__(self, renderer: Renderer) -> None:
        self.r = renderer

    def _call(self, action: str, args: List[Tuple[str, str]], timeout: float = 5.0) -> Dict[str, str]:
        return soap_call(self.r.control_url, self.r.service_type, action, args, timeout, _VERBOSE)

    def stop(self, timeout: float = 4.0) -> None:
        try:
            self._call("Stop", [("InstanceID", "0")], timeout)
        except SoapError as exc:
            vlog("Stop ignored: %s" % exc)

    def set_uri(self, url: str, metadata: str) -> None:
        self._call("SetAVTransportURI", [("InstanceID", "0"), ("CurrentURI", url),
                                         ("CurrentURIMetaData", metadata)], 8.0)

    def play(self) -> None:
        self._call("Play", [("InstanceID", "0"), ("Speed", "1")], 8.0)

    def transport_state(self) -> str:
        return self._call("GetTransportInfo", [("InstanceID", "0")], 4.0).get("CurrentTransportState", "")


# ---------------------------------------------------------------------------
# Playback negotiation and monitoring
# ---------------------------------------------------------------------------

@dataclasses.dataclass
class NegotiationReport:
    last_state: str = ""
    faults: List[str] = dataclasses.field(default_factory=list)
    http_statuses: Set[int] = dataclasses.field(default_factory=set)
    timeouts: int = 0
    transport_errors: int = 0       # no HTTP answer at all (refused, timeout, unreachable)
    soap_successes: int = 0         # SOAP calls the TV answered without a fault

    def failure_code(self) -> str:
        """STATUS error code for a failed negotiation: 'soap' if the TV never
        answered a single SOAP call (connection refused/timeouts), else 'rejected'."""
        return "soap" if self.soap_successes == 0 and self.transport_errors else "rejected"


def _record_error(report: NegotiationReport, exc: SoapError) -> None:
    report.faults.append(str(exc))
    if exc.http_status:
        report.http_statuses.add(exc.http_status)
    if not isinstance(exc, SoapFault):
        report.timeouts += 1
        if exc.http_status is None:
            report.transport_errors += 1


def _play_with_retry(avt: AVTransport) -> None:
    try:
        avt.play()
    except SoapFault as exc:
        if exc.code != "701":             # 701 = transition not available (still loading)
            raise
        vlog("Play returned 701; retrying once in 1 s")
        time.sleep(1.0)
        avt.play()


def negotiate_playback(avt: AVTransport, state: StreamState, url: str,
                       stop_event: threading.Event,
                       report: Optional[NegotiationReport] = None,
                       ffmpeg_ended: Optional[threading.Event] = None) -> Optional[ProtocolAttempt]:
    """Try each protocolInfo until the TV plays. Returns None on failure or stop,
    or as soon as `ffmpeg_ended` is set (no stream left to negotiate);
    `report` (if given) is filled in so the caller can classify a failure."""
    if report is None:
        report = NegotiationReport()

    def ffmpeg_dead() -> bool:
        return ffmpeg_ended is not None and ffmpeg_ended.is_set()

    for attempt in PROTOCOL_ATTEMPTS:
        if stop_event.is_set() or ffmpeg_dead():
            return None
        log("Trying protocolInfo (%s) %s" % (attempt.label, attempt.protocol_info))
        status("connecting", attempt.protocol_info, attempt=attempt.label)
        state.set_attempt(attempt)
        avt.stop()
        # Only GETs that arrive after this attempt's SetAVTransportURI count;
        # a late reconnect from a previous attempt must not look like success.
        attempt_t0 = time.monotonic()
        try:
            avt.set_uri(url, build_didl(url, attempt.protocol_info))
            report.soap_successes += 1
            _play_with_retry(avt)
            report.soap_successes += 1
        except SoapError as exc:
            _record_error(report, exc)
            log("  TV rejected (%s): %s" % (attempt.label, exc))
            continue
        # Success requires PLAYING plus a stream GET for this attempt. TRANSITIONING
        # only means the TV is loading - it may still reject the format, or be
        # waiting for the user to accept the "Allow" pop-up - so it extends the wait
        # instead of counting as success. STOPPED after TRANSITIONING = rejected.
        deadline = attempt_t0 + PLAY_POLL_WINDOW
        transitioning_since: Optional[float] = None
        hinted = False
        gave_up = False
        while time.monotonic() < deadline and not stop_event.wait(1.0):
            if ffmpeg_dead():
                return None
            try:
                ts = avt.transport_state()
                report.soap_successes += 1
            except SoapError as exc:
                _record_error(report, exc)
                vlog("GetTransportInfo failed: %s" % exc)
                continue
            if ts != report.last_state:
                log("  TV state: %s" % (ts or "(empty)"))
                report.last_state = ts
                state.transport_state = ts
            if ts == "PLAYING" and state.gets_since(attempt_t0) > 0:
                log("Playback started with protocolInfo (%s) %s" % (attempt.label, attempt.protocol_info))
                status("playing", attempt.protocol_info, protocol=attempt.label)
                return attempt
            now = time.monotonic()
            if ts == "TRANSITIONING":
                if transitioning_since is None:
                    transitioning_since = now
                    deadline = max(deadline, attempt_t0 + ALLOW_WAIT_WINDOW)
                if not hinted and now - transitioning_since >= ALLOW_HINT_AFTER:
                    hinted = True
                    log("  TV is still loading. If an \"Allow\" pop-up is showing on the TV, accept it now.")
                    status("waiting_allow", 'Accept the "Allow" pop-up on your TV', attempt=attempt.label)
            elif ts in ("STOPPED", "NO_MEDIA_PRESENT") and transitioning_since is not None:
                gave_up = True
                break
        if stop_event.is_set():
            return None
        log("  no playback with (%s): %s, state=%s, stream GETs during attempt=%d"
            % (attempt.label, "TV gave up while loading" if gave_up else "timed out",
               report.last_state or "unknown", state.gets_since(attempt_t0)))
    _print_failure(report, state)
    return None


def _print_failure(report: NegotiationReport, state: StreamState) -> None:
    err("The TV did not start playing with any protocolInfo variant.")
    print("Diagnostics:")
    print("  TV fetched the stream:   %s (GET %d, HEAD %d, from %s)" % (
        "yes" if state.stream_gets else "NO", state.stream_gets, state.stream_heads,
        ", ".join(sorted(state.clients_seen)) or "nobody"))
    print("  Last transport state:    %s" % (report.last_state or "unknown"))
    if report.faults:
        print("  SOAP errors:             %s" % "; ".join(dict.fromkeys(report.faults)))
    if report.http_statuses & {401, 403} or report.timeouts or not state.stream_gets:
        print("  Hint: look at the TV for an \"Allow\" pop-up and accept it; check Settings > General >")
        print("        External Device Manager > Device Connection Manager > Device List.")
    if not state.stream_gets:
        print("  Hint: the TV never connected back - check the macOS firewall (allow Python)")
        print("        and that the Mac's IP is reachable from the TV's network.")
    else:
        print("  Hint: the TV connected but did not play - try --res 1280x720 --bitrate 4M.")


TV_STOPPED_STATES = ("STOPPED", "PAUSED_PLAYBACK", "PAUSED_RECORDING", "NO_MEDIA_PRESENT")


class DelayGuard:
    """Keeps OpenCast on old Android TVs near live. Their decoder piles up frames
    while it starts (or after a Wi-Fi stall) and then plays only ~1 % faster than
    live. OpenCast 1.2+ reports its receive-to-screen time (a 5 s average) as
    `delayMs`; when that is high, one keyframe interval of video is left out."""

    LIMIT_MS = 300
    GOOD_FOR = 60.0         # low this long before an earlier failed skip is forgotten
    PERIOD = 2.0
    SETTLE = 12.0           # until an average no longer contains frames from before the skip
    MAX_WAIT = 300.0

    def __init__(self, ip: str, port: int, broadcaster: Broadcaster, stop_event: threading.Event) -> None:
        self.ip = ip
        self.url = "http://%s:%d/api/status" % (ip, port)
        self.broadcaster = broadcaster
        self.stop_event = stop_event
        self.wait = self.SETTLE
        self.not_before = 0.0
        self.before = 0     # delay when the last skip was made, 0 when it has been judged
        self.next_skip = 0.0
        self.good_since: Optional[float] = None

        class NoRedirect(urllib.request.HTTPRedirectHandler):
            def redirect_request(self, *args: Any, **kwargs: Any) -> None:
                return None

        self.opener = urllib.request.build_opener(urllib.request.ProxyHandler({}), NoRedirect())

    def start(self) -> None:
        threading.Thread(target=self._run, name="delay-guard", daemon=True).start()

    def _run(self) -> None:
        while not self.stop_event.wait(self.PERIOD) and not self.broadcaster.ended.is_set():
            try:
                with self.opener.open(self.url, timeout=3) as resp:
                    st = json.loads(resp.read(65536).decode("utf-8", "replace"))
                if not isinstance(st, dict) or "delayMs" not in st:
                    vlog("OpenCast does not report its delay; not watching it")
                    return
                if st.get("live") and st.get("state") == "PLAYING":
                    self.check(int(st["delayMs"]), time.monotonic())
            except Exception as exc:        # odd replies must not end the guard, let alone the cast
                vlog("OpenCast status not available: %s" % exc)

    def check(self, delay: int, now: float) -> None:
        if delay <= 0 or now < self.not_before:
            return
        if delay <= self.LIMIT_MS:
            self.before = 0
            if self.good_since is None:
                self.good_since = now
            elif now - self.good_since > self.GOOD_FOR:
                self.wait = self.SETTLE
            return
        self.good_since = None
        if self.before:
            # Did not help much: this is simply how slow the player is, so ask less and less often.
            helped = delay < self.before * 0.7
            self.before = 0
            if not helped:
                self.wait = min(self.wait * 2, self.MAX_WAIT)
                self.not_before = now + self.wait
                return
        if now < self.next_skip:
            return
        if self.broadcaster.skip_video(self.ip):
            log("The TV is %d ms behind; skipping ahead" % delay)
            self.before = delay
            self.not_before = now + self.SETTLE
            self.wait = min(self.wait * 2, self.MAX_WAIT)
            self.next_skip = now + self.wait


def monitor(avt: Optional[AVTransport], broadcaster: Broadcaster, stop_event: threading.Event,
            last_state: str = "", protocol: str = "") -> int:
    """Main loop while streaming. Returns the process exit code."""
    has_played = avt is not None
    replayed = False
    failures = 0
    # Whether the last STATUS line was "playing" (vs "tv_stopped"): STATUS is
    # emitted only when the TV moves between those two.
    status_playing = avt is not None and last_state == "PLAYING"
    next_poll = time.monotonic() + MONITOR_INTERVAL
    while not stop_event.wait(0.5):
        if broadcaster.ended.is_set():
            # Brief grace period so returncode is known for the message.
            try:
                if broadcaster.proc is not None:
                    broadcaster.proc.wait(1.0)
            except subprocess.TimeoutExpired:
                pass
            if broadcaster.helper_error:
                err("audio capture stopped, ending the cast: %s" % broadcaster.helper_error)
                return 1
            code = broadcaster.returncode
            err("ffmpeg stopped unexpectedly (exit code %s). Last output:" % code)
            for line in list(broadcaster.stderr_tail)[-8:]:
                print("    " + line, file=sys.stderr)
            return 1
        if avt is None or time.monotonic() < next_poll:
            continue
        next_poll = time.monotonic() + MONITOR_INTERVAL
        try:
            ts = avt.transport_state()
            failures = 0
        except SoapError as exc:
            failures += 1
            if failures == 3:
                log("TV is not answering GetTransportInfo (%s)" % exc)
            continue
        if ts != last_state:
            log("TV state: %s -> %s" % (last_state or "?", ts or "(empty)"))
            last_state = ts
        if ts == "PLAYING" and not status_playing:
            status_playing = True
            status("playing", "", protocol=protocol)
        elif ts in TV_STOPPED_STATES and status_playing:
            status_playing = False
            status("tv_stopped", ts)
        if ts == "PLAYING":
            has_played = True
            replayed = False        # new PLAYING episode: allow one re-Play on the next STOPPED
        elif ts in ("STOPPED", "NO_MEDIA_PRESENT") and has_played:
            if not replayed:
                replayed = True
                log("TV stopped after playing; re-issuing Play once")
                try:
                    _play_with_retry(avt)
                except SoapError as exc:
                    log("Re-issued Play failed: %s" % exc)
            elif ts == "STOPPED":
                has_played = False
                log("TV stopped again; still serving the stream. Press Ctrl+C to quit.")
    return 0


# ---------------------------------------------------------------------------
# Session orchestration
# ---------------------------------------------------------------------------

def print_startup_tips(screen: bool, loopback: bool) -> None:
    if screen:
        log("Reminder: the app running tvcast (Terminal or TVCast) needs Screen Recording permission "
            "(System Settings > Privacy & Security > Screen Recording).")
    else:
        log("Test mode: synthetic pattern, Screen Recording permission is not needed.")
    if not loopback:
        log("If macOS asks whether Python may accept incoming connections, click Allow.")


def run_session(ffmpeg: str, source: str, renderer: Optional[Renderer], bind_ip: str, port: int,
                width: int, height: int, bitrate: int, screen_index: Optional[int] = None,
                audio_index: Optional[int] = None, muxrate: int = 0,
                audio_helper: Optional[str] = None, audio_device: str = "BlackHole") -> int:
    """`audio_helper` (with `audio_index`): capture `audio_device` with
    tvcast-audio piped into ffmpeg instead of ffmpeg's avfoundation audio."""
    stop_event = threading.Event()

    def on_signal(signum: int, _frame: Any) -> None:
        # Must not touch _print_lock (non-reentrant): the main thread may be
        # inside log() when the signal arrives. Logging happens in finally.
        stop_event.set()
        try:
            os.write(2, b"\n[tvcast] signal received, shutting down...\n")
        except OSError:
            pass

    signal.signal(signal.SIGINT, on_signal)
    signal.signal(signal.SIGTERM, on_signal)

    state = StreamState()
    # Keep a few seconds of stream so a new client can start at a keyframe,
    # even at 1440p/2160p bitrates (at least the old 3 MB).
    ring_bytes = max(RING_BYTES, 3 * max(bitrate, muxrate or 0) // 8)
    helper_cmd: Optional[List[str]] = None
    audio_epoch: Optional[float] = None
    if audio_helper is not None and audio_index is not None:
        # Mach uptime: the clock of avfoundation's PTS and of the helper's
        # host time (time.monotonic() is a different clock on macOS).
        audio_epoch = time.clock_gettime(time.CLOCK_UPTIME_RAW)
        helper_cmd = [audio_helper, "--device", audio_device, "--epoch", "%.6f" % audio_epoch]
    broadcaster = Broadcaster(build_ffmpeg_cmd(ffmpeg, width, height, bitrate, source, screen_index,
                                               audio_index, muxrate, audio_epoch), ring_bytes, helper_cmd)
    if muxrate:
        log("Padding the stream to a constant %.1f Mbit/s (--muxrate)" % (muxrate / 1e6))
    server: Optional[StreamServer] = None
    server_thread: Optional[threading.Thread] = None
    avt = AVTransport(renderer) if renderer else None
    report = NegotiationReport()
    protocol = ""
    # Exactly one of these ends a session that got this far: a clean stop
    # (STATUS stopped) or a failure (STATUS error). An exception propagating
    # out leaves both unset; main() reports it.
    clean = False
    failure: Optional[Tuple[str, str]] = None       # (error code, detail)
    ffmpeg_failed = ""      # ffmpeg failure; classified once its stderr reader has finished
    try:
        # The HTTP server comes up first so the stream URL is known (STATUS
        # starting); nobody is told about it until ffmpeg produces data.
        server, server_thread = start_http_server(bind_ip, port, broadcaster, state)
        host, real_port = server.server_address[:2]
        if host in ("0.0.0.0", ""):
            # Wildcard bind: advertise the address the TV can actually reach.
            host = local_ip_for(renderer.ip) if renderer else (default_local_ip() or "127.0.0.1")
        url = "http://%s:%d%s" % (host, real_port, STREAM_PATH)
        status("starting", "%dx%d %.1f Mbit/s" % (width, height, bitrate / 1e6), url=url)
        log("Starting ffmpeg (%dx%d @ %d fps, %.1f Mbit/s, H.264 level %s, %s)" % (
            width, height, FRAMERATE, bitrate / 1e6, h264_level(width, height),
            "screen capture" if source == "screen" else "test pattern"))
        broadcaster.start()
        if not broadcaster.wait_ready(15.0, stop_event):
            if stop_event.is_set():
                clean = True
                return 0
            if broadcaster.helper_error:
                err("audio capture failed before the stream started: %s" % broadcaster.helper_error)
                ffmpeg_failed = "audio capture failed"
                return 1
            err("ffmpeg produced no output (exit code %s). Last output:" % broadcaster.returncode)
            for line in list(broadcaster.stderr_tail)[-12:]:
                print("    " + line, file=sys.stderr)
            if source == "screen":
                # Without Screen Recording permission ffmpeg prints no error: it
                # logs "Configuration of video device failed" and never delivers
                # a frame. A screen capture that is silent for 15 s means that.
                broadcaster.permission_denied = True
                print("Hint: macOS is most likely blocking screen capture. Grant Screen Recording "
                      "permission (System Settings > Privacy & Security > Screen Recording) to the "
                      "app running tvcast (Terminal or TVCast) and restart that app; run "
                      "`tvcast.py screens` to check device indices.", file=sys.stderr)
            ffmpeg_failed = "ffmpeg produced no output"
            return 1
        log("Serving stream at %s" % url)
        if avt is not None:
            assert renderer is not None
            log("Casting to %s (%s)" % (renderer.friendly_name, renderer.ip))
            attempt = negotiate_playback(avt, state, url, stop_event, report, broadcaster.ended)
            if attempt is None:
                if stop_event.is_set():
                    clean = True
                    return 0
                if broadcaster.ended.is_set():
                    if broadcaster.helper_error:
                        err("audio capture stopped while connecting to the TV: %s" % broadcaster.helper_error)
                    else:
                        err("ffmpeg stopped unexpectedly while connecting to the TV (exit code %s)"
                            % broadcaster.returncode)
                    ffmpeg_failed = "ffmpeg stopped unexpectedly"
                    return 1
                code = report.failure_code()
                if code == "soap":
                    detail = "the TV did not answer SOAP requests (%s)" % (
                        report.faults[-1] if report.faults else "no response")
                else:
                    detail = "the TV did not start playing with any protocolInfo variant"
                failure = (code, detail)
                return 1
            protocol = attempt.label
            log("Mirroring. Press Ctrl+C to stop.")
            if _is_opencast(renderer):
                DelayGuard(renderer.ip, urllib.parse.urlsplit(renderer.control_url).port or 80,
                           broadcaster, stop_event).start()
        else:
            log("No TV mode: try  curl -o test.ts %s   (Ctrl+C to stop)" % url)
        exit_code = monitor(avt, broadcaster, stop_event, state.transport_state, protocol)
        if exit_code == 0:
            clean = True
        else:
            ffmpeg_failed = "ffmpeg stopped unexpectedly"
        return exit_code
    finally:
        status("stopping", "signal received" if stop_event.is_set() else
               (ffmpeg_failed or (failure[1] if failure else "")))
        if stop_event.is_set():
            log("Shutting down (signal received)...")
        if avt is not None:
            vlog("sending Stop to the TV")
            avt.stop(timeout=2.0)
        if server is not None:
            server.stopping.set()
        broadcaster.stop()
        if server is not None:
            server.shutdown()
            server.server_close()
        if server_thread is not None:
            server_thread.join(2)
        log("Stopped.")
        if ffmpeg_failed:
            failure = (_ffmpeg_failure_code(broadcaster), _ffmpeg_failure_detail(ffmpeg_failed, broadcaster))
        if failure is not None:
            status("error", failure[1], code=failure[0])
        elif clean:
            status("stopped")


def _ffmpeg_failure_code(broadcaster: Broadcaster) -> str:
    if broadcaster.helper_error:
        return broadcaster.helper_code
    return "screen_permission" if broadcaster.permission_denied else "ffmpeg_exit"


def _ffmpeg_failure_detail(prefix: str, broadcaster: Broadcaster) -> str:
    if broadcaster.helper_error:
        return "audio capture failed: " + broadcaster.helper_error
    tail = list(broadcaster.stderr_tail)
    msg = "%s (exit code %s)" % (prefix, broadcaster.returncode)
    if broadcaster.fatal_lines:
        msg += ": " + broadcaster.fatal_lines[-1]
    elif tail:
        msg += ": " + tail[-1]
    return msg


# ---------------------------------------------------------------------------
# Commands
# ---------------------------------------------------------------------------

def require_ffmpeg() -> str:
    path = find_ffmpeg()
    if not path:
        raise TvcastError("ffmpeg not found. Install it with:  brew install ffmpeg", "ffmpeg_missing")
    return path


def renderer_json(r: Renderer) -> Dict[str, str]:
    return {"name": r.friendly_name or "", "ip": r.ip or "", "model": r.model_name or "",
            "manufacturer": r.manufacturer or "", "control_url": r.control_url or "",
            "location": r.location or "", "udn": r.udn or ""}


def cmd_discover(args: argparse.Namespace) -> int:
    if args.json:
        try:
            renderers = discover(args.timeout)
        except OSError as exc:          # e.g. no network interface at all
            err("discovery failed: %s" % exc)
            renderers = []
        machine_print(json.dumps([renderer_json(r) for r in renderers], indent=2))
        return 0
    renderers = discover(args.timeout)
    if not renderers:
        print_discovery_checklist()
        return 1
    print("Found %d renderer(s):" % len(renderers))
    print_renderers(renderers)
    return 0


def screens_json(ffmpeg: Optional[str]) -> Tuple[Dict[str, Any], int]:
    """The `screens --json` object and exit code. Never raises for expected failures."""
    payload: Dict[str, Any] = {"ffmpeg": ffmpeg, "screens": [], "audio": [], "blackhole": None}
    if ffmpeg is None:
        err("ffmpeg not found. Install it with:  brew install ffmpeg")
        return payload, 0
    try:
        devs = list_avf_devices(ffmpeg)
    except (TvcastError, OSError) as exc:
        err("could not list avfoundation devices: %s" % exc)
        return payload, 1
    payload["screens"] = [{"display": n, "index": idx, "name": name}
                          for n, (idx, name) in enumerate(devs.screens)]
    payload["audio"] = [{"index": idx, "name": name} for idx, name in devs.audio]
    bh = find_blackhole(devs)
    payload["blackhole"] = {"index": bh[0], "name": bh[1]} if bh else None
    return payload, 0


def cmd_screens(args: argparse.Namespace) -> int:
    if args.json:
        payload, code = screens_json(find_ffmpeg())
        machine_print(json.dumps(payload, indent=2))
        return code
    devs = list_avf_devices(require_ffmpeg())
    print("Capture screens (use --display N):")
    if not devs.screens:
        print("  none - grant Screen Recording permission to the app running tvcast and restart it")
    for n, (idx, name) in enumerate(devs.screens):
        print("  --display %d  ->  avfoundation [%d] %s" % (n, idx, name))
    print("Audio devices:")
    if not devs.audio:
        print("  none")
    for idx, name in devs.audio:
        print("  [%d] %s%s" % (idx, name, "   <- used by --audio" if "blackhole" in name.lower() else ""))
    if find_blackhole(devs) is None:
        print("(No BlackHole device: --audio is unavailable. Install with  brew install blackhole-2ch)")
    return 0


# ---------------------------------------------------------------------------
# macOS default output device (CoreAudio via ctypes)
# ---------------------------------------------------------------------------
# BlackHole only receives sound that macOS plays *into* it, so --audio points
# the system output at BlackHole for the duration of the cast and restores the
# previous device afterwards.

class _AOAddress(ctypes.Structure):
    _fields_ = [("selector", ctypes.c_uint32), ("scope", ctypes.c_uint32),
                ("element", ctypes.c_uint32)]


def _fourcc(code: str) -> int:
    return int.from_bytes(code.encode("ascii"), "big")


class CoreAudio:
    SYSTEM_OBJECT = 1
    GLOBAL, OUTPUT = _fourcc("glob"), _fourcc("outp")
    DEVICES, DEFAULT_OUTPUT = _fourcc("dev#"), _fourcc("dOut")
    NAME, STREAMS, TRANSPORT = _fourcc("lnam"), _fourcc("stm#"), _fourcc("tran")
    AGGREGATE = _fourcc("grup")
    UTF8 = 0x08000100

    def __init__(self) -> None:
        self.ca = ctypes.CDLL(ctypes.util.find_library("CoreAudio"))
        self.cf = ctypes.CDLL(ctypes.util.find_library("CoreFoundation"))
        self.cf.CFStringGetCString.argtypes = [ctypes.c_void_p, ctypes.c_char_p, ctypes.c_long, ctypes.c_uint32]
        self.cf.CFStringGetCString.restype = ctypes.c_bool
        self.cf.CFRelease.argtypes = [ctypes.c_void_p]

    def _addr(self, selector: int, scope: int) -> _AOAddress:
        return _AOAddress(selector, scope, 0)

    def _size(self, obj: int, selector: int, scope: int) -> int:
        size = ctypes.c_uint32(0)
        st = self.ca.AudioObjectGetPropertyDataSize(ctypes.c_uint32(obj), ctypes.byref(self._addr(selector, scope)),
                                                    0, None, ctypes.byref(size))
        return size.value if st == 0 else 0

    def _get(self, obj: int, selector: int, scope: int, buf: Any) -> bool:
        size = ctypes.c_uint32(ctypes.sizeof(buf))
        return self.ca.AudioObjectGetPropertyData(ctypes.c_uint32(obj), ctypes.byref(self._addr(selector, scope)),
                                                  0, None, ctypes.byref(size), ctypes.byref(buf)) == 0

    def devices(self) -> List[int]:
        n = self._size(self.SYSTEM_OBJECT, self.DEVICES, self.GLOBAL) // 4
        arr = (ctypes.c_uint32 * n)()
        return list(arr) if n and self._get(self.SYSTEM_OBJECT, self.DEVICES, self.GLOBAL, arr) else []

    def name(self, dev: int) -> str:
        ref = ctypes.c_void_p()
        if not self._get(dev, self.NAME, self.GLOBAL, ref) or not ref.value:
            return ""
        buf = ctypes.create_string_buffer(512)
        ok = self.cf.CFStringGetCString(ref, buf, len(buf), self.UTF8)
        self.cf.CFRelease(ref)
        return buf.value.decode("utf-8", "replace") if ok else ""

    def has_output(self, dev: int) -> bool:
        return self._size(dev, self.STREAMS, self.OUTPUT) > 0

    def is_aggregate(self, dev: int) -> bool:
        t = ctypes.c_uint32(0)
        return self._get(dev, self.TRANSPORT, self.GLOBAL, t) and t.value == self.AGGREGATE

    def default_output(self) -> int:
        dev = ctypes.c_uint32(0)
        return dev.value if self._get(self.SYSTEM_OBJECT, self.DEFAULT_OUTPUT, self.GLOBAL, dev) else 0

    def set_default_output(self, dev: int) -> bool:
        val = ctypes.c_uint32(dev)
        return self.ca.AudioObjectSetPropertyData(
            ctypes.c_uint32(self.SYSTEM_OBJECT), ctypes.byref(self._addr(self.DEFAULT_OUTPUT, self.GLOBAL)),
            0, None, ctypes.sizeof(val), ctypes.byref(val)) == 0


class OutputSwitch:
    """Points the macOS default output at BlackHole; restore() undoes it."""

    def __init__(self) -> None:
        self.ca: Optional[CoreAudio] = None
        self.previous = 0
        self.blackhole = 0

    def engage(self) -> None:
        try:
            ca = CoreAudio()
            current = ca.default_output()
            current_name = ca.name(current)
            if "blackhole" in current_name.lower() or ca.is_aggregate(current):
                log("Sound output is already '%s'; leaving it as is" % current_name)
                return
            bh = next((d for d in ca.devices() if ca.has_output(d) and "blackhole" in ca.name(d).lower()), 0)
            if not bh:
                err("No BlackHole output device found; the TV will get no sound")
                return
            if not ca.set_default_output(bh):
                err("Could not switch sound output to BlackHole; select it in System Settings > Sound")
                return
            self.ca, self.previous, self.blackhole = ca, current, bh
            log("Sound output switched from '%s' to '%s' (sound plays on the TV; use the TV remote "
                "for volume). It is restored when the cast stops." % (current_name, ca.name(bh)))
        except Exception as exc:  # never let audio routing break the cast
            err("Could not switch sound output (%s); select BlackHole in System Settings > Sound" % exc)

    def restore(self) -> None:
        ca, self.ca = self.ca, None
        if ca is None or not self.previous:
            return
        try:
            if ca.default_output() != self.blackhole:
                log("Sound output was changed during the cast; not restoring it")
            elif ca.set_default_output(self.previous):
                log("Sound output restored to '%s'" % ca.name(self.previous))
            else:
                err("Could not restore sound output; select it in System Settings > Sound")
        except Exception as exc:
            err("Could not restore sound output (%s)" % exc)


def cmd_start(args: argparse.Namespace) -> int:
    ffmpeg = require_ffmpeg()
    width, height = args.res
    bitrate = resolve_bitrate(args)
    devs = list_avf_devices(ffmpeg)
    screen_idx, screen_name = resolve_screen(devs, args.display)
    audio_idx = None
    audio_helper: Optional[str] = None
    audio_name = "BlackHole"
    if args.audio:
        bh = find_blackhole(devs)
        if bh is None:
            raise TvcastError(
                "--audio needs the BlackHole virtual audio device, which was not found.\n"
                "  1. brew install blackhole-2ch   (then reboot or restart coreaudiod)\n"
                "  2. Run again with --audio: the sound output is switched to BlackHole while casting\n"
                "  Or run without --audio (a silent audio track is sent).", "blackhole_missing")
        audio_idx, audio_name = bh
        log("Audio from [%d] %s" % bh)
        audio_helper = find_audio_helper()
        if audio_helper:
            vlog("audio capture via %s" % audio_helper)
        else:
            log("Warning: %s not found (looked in $TVCAST_AUDIO_HELPER, next to tvcast.py, "
                "../MacOS and PATH); falling back to ffmpeg's avfoundation audio, which drops "
                "about 1 in 8 audio buffers (choppy sound on the TV)" % AUDIO_HELPER)
    log("Capturing %s (avfoundation device %d)" % (screen_name, screen_idx))
    print_startup_tips(screen=True, loopback=False)
    renderer = resolve_renderer(args.tv)
    bind_ip = local_ip_for(renderer.ip)
    output = OutputSwitch()
    if audio_idx is not None and not args.keep_output:
        output.engage()
    try:
        return run_session(ffmpeg, "screen", renderer, bind_ip, args.port, width, height, bitrate,
                           screen_idx, audio_idx, resolve_muxrate(args.muxrate, bitrate),
                           audio_helper, audio_name)
    finally:
        output.restore()


def cmd_test(args: argparse.Namespace) -> int:
    ffmpeg = require_ffmpeg()
    width, height = args.res
    bitrate = resolve_bitrate(args)
    muxrate = resolve_muxrate(args.muxrate, bitrate)
    if args.no_tv:
        bind_ip = args.bind or "127.0.0.1"
        print_startup_tips(screen=False, loopback=bind_ip.startswith("127."))
        return run_session(ffmpeg, "test", None, bind_ip, args.port, width, height, bitrate,
                           muxrate=muxrate)
    print_startup_tips(screen=False, loopback=False)
    renderer = resolve_renderer(args.tv)
    bind_ip = args.bind or local_ip_for(renderer.ip)
    return run_session(ffmpeg, "test", renderer, bind_ip, args.port, width, height, bitrate,
                       muxrate=muxrate)


def resolve_bitrate(args: argparse.Namespace) -> int:
    """--bitrate if given, else the default for the --res resolution."""
    if args.bitrate is not None:
        return args.bitrate
    width, height = args.res
    return default_bitrate(width, height)


def resolve_muxrate(value: Any, bitrate: int) -> int:
    """--muxrate: 'auto' = video bitrate + audio + ~25% headroom; 0/'off' disables."""
    if value == "auto":
        return int(bitrate * 1.25) + 256000
    return value


# ---------------------------------------------------------------------------
# CLI
# ---------------------------------------------------------------------------

def build_parser() -> argparse.ArgumentParser:
    common = argparse.ArgumentParser(add_help=False)
    # SUPPRESS so a subparser default never overwrites a flag given before the subcommand.
    common.add_argument("-v", "--verbose", action="store_true", default=argparse.SUPPRESS,
                        help="log HTTP requests, SOAP traffic and ffmpeg output")
    common.add_argument("--status", action="store_true", default=argparse.SUPPRESS,
                        help="machine-readable progress for start/test: stdout carries only "
                             "'STATUS {json}' lines, all logs go to stderr")
    parser = argparse.ArgumentParser(
        prog="tvcast.py", parents=[common],
        description="Mirror the macOS screen to a DLNA/UPnP TV (e.g. 2016-2017 Samsung Tizen).",
        epilog="Run 'tvcast.py COMMAND --help' for command options.")
    sub = parser.add_subparsers(dest="command", metavar="COMMAND")
    sub.required = True

    p = sub.add_parser("discover", parents=[common], help="list DLNA renderers on the network")
    p.add_argument("--timeout", type=float, default=3.5, help="seconds to listen for SSDP replies (default 3.5)")
    p.add_argument("--json", action="store_true",
                   help="print only a JSON array of renderers on stdout (logs go to stderr)")
    p.set_defaults(func=cmd_discover)

    p = sub.add_parser("screens", parents=[common], help="list capture screens and audio devices")
    p.add_argument("--json", action="store_true",
                   help="print only a JSON object on stdout (logs go to stderr)")
    p.set_defaults(func=cmd_screens)

    res_t = _argtype(parse_resolution, "resolution")
    rate_t = _argtype(parse_bitrate, "bitrate")
    muxrate_t = _argtype(parse_muxrate, "muxrate")
    ip_t = _argtype(parse_ip, "IP address")
    port_t = _argtype(parse_port, "port")

    def stream_opts(sp: argparse.ArgumentParser) -> None:
        sp.add_argument("--tv", type=ip_t, metavar="IP", help="TV IP address (default: auto-discover)")
        sp.add_argument("--res", type=res_t, default=(1920, 1080), metavar="WxH",
                        help="output resolution: 1280x720, 1920x1080 (default), 2560x1440 or "
                             "3840x2160 (any even WxH up to 3840x2160; above 1080p uses "
                             "H.264 level 5.1, which the TV must support)")
        sp.add_argument("--bitrate", type=rate_t, default=None, metavar="RATE",
                        help="video bitrate, e.g. 6M or 4000k (default by resolution: 4M up to "
                             "720p, 6M 1080p, 10M 1440p, 16M 2160p)")
        sp.add_argument("--muxrate", type=muxrate_t, default="auto", metavar="RATE",
                        help="pad the TS to a constant RATE to cut TV-side lag: 'auto' "
                             "(default, ~1.25x bitrate), e.g. 10M, or 0/off to disable")
        sp.add_argument("--port", type=port_t, default=DEFAULT_PORT,
                        help="HTTP port (default %d; falls back to a free port)" % DEFAULT_PORT)

    p = sub.add_parser("start", parents=[common], help="mirror the screen to the TV")
    stream_opts(p)
    p.add_argument("--display", type=int, default=0, metavar="N", help="capture screen number (default 0)")
    p.add_argument("--audio", action="store_true", help="send system audio via BlackHole")
    p.add_argument("--keep-output", action="store_true",
                   help="with --audio, do not switch the Mac's sound output to BlackHole "
                        "(use when you route audio yourself, e.g. a Multi-Output Device)")
    p.set_defaults(func=cmd_start)

    p = sub.add_parser("test", parents=[common], help="send a synthetic test pattern instead of the screen")
    stream_opts(p)
    p.add_argument("--no-tv", action="store_true",
                   help="no SOAP at all: just run ffmpeg + HTTP server (binds 127.0.0.1 unless --bind)")
    p.add_argument("--bind", type=ip_t, metavar="IP", help="local IP to bind the HTTP server to")
    p.set_defaults(func=cmd_test)
    return parser


def print_empty_json(command: str) -> None:
    """--json fallback when a command could not produce its result: an empty
    result of the expected shape, so stdout always parses."""
    empty: Any = ([] if command == "discover" else
                  {"ffmpeg": find_ffmpeg(), "screens": [], "audio": [], "blackhole": None})
    machine_print(json.dumps(empty, indent=2))


def main(argv: Optional[List[str]] = None) -> int:
    global _VERBOSE, _STATUS
    args = build_parser().parse_args(argv)
    _VERBOSE = bool(getattr(args, "verbose", False))
    _STATUS = bool(getattr(args, "status", False))
    json_mode = bool(getattr(args, "json", False))
    if _STATUS or json_mode:
        divert_human_output()
    # Before run_session installs its own handlers, SIGTERM behaves like Ctrl+C
    # (KeyboardInterrupt) so a GUI can cancel discovery/device listing cleanly.
    signal.signal(signal.SIGTERM, signal.default_int_handler)
    if sys.platform != "darwin" and args.command in ("start", "screens"):
        msg = "screen capture uses macOS AVFoundation; this command only works on macOS"
        err(msg)
        status("error", msg, code="other")
        return 1
    try:
        return args.func(args)
    except TvcastError as exc:
        err(str(exc))
        status("error", str(exc), code=exc.code)
        return 1
    except KeyboardInterrupt:
        if json_mode and not _machine_printed:
            print_empty_json(args.command)       # keep stdout parseable
        print()
        log("Interrupted.")
        status("stopping", "interrupted")
        status("stopped", "interrupted")
        return 130
    except Exception as exc:
        if not (_STATUS or json_mode):
            raise
        # Machine-driven: report on stderr + STATUS, never die with a bare traceback.
        traceback.print_exc(file=sys.stderr)
        err("unexpected error: %s: %s" % (type(exc).__name__, exc))
        status("error", "unexpected error: %s: %s" % (type(exc).__name__, exc), code="other")
        if json_mode and not _machine_printed:
            print_empty_json(args.command)       # keep stdout parseable
        return 1


if __name__ == "__main__":
    sys.exit(main())
