#!/usr/bin/env python3
"""Checks the way in for everything that is not made by Apple: the WebSocket /mirror on https port 8443.

    tools/make_media.sh
    tools/test_browser.py HOST [--clip 1080p30] [--only NAME,...]

Shows test pictures on the screen and beeps for about two minutes.
"""
import argparse, base64, json, os, random, socket, ssl, struct, sys, threading, time, urllib.request
from fake_sender import MEDIA, SIZES, Sender, access_units, eld_packets

a = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
a.add_argument("host")
a.add_argument("--clip", default="1080p30")
a.add_argument("--only", default="")
o = a.parse_args()
sps, pps, units = access_units(os.path.join(MEDIA, o.clip + ".h264"))
fps = SIZES[o.clip][2]
pcm = open(os.path.join(MEDIA, "beep.pcm"), "rb").read()
CODE = b"\0\0\0\1"
failed = []


def status():
    with urllib.request.urlopen(f"http://{o.host}:8091/api/status", timeout=5) as r:
        return json.load(r)


def check(name, ok, note=""):
    print(("ok    " if ok else "FAIL  ") + name + ("  " + str(note) if note != "" else ""), flush=True)
    if not ok:
        failed.append(name)


def wait_for(what, seconds):
    end = time.time() + seconds
    while time.time() < end:
        try:
            if what(status()):
                return True
        except OSError:
            pass
        time.sleep(0.25)
    return False


def settles(seconds=10):
    """How long it takes until the picture moves at full speed for a second and a half, or None."""
    t0 = time.monotonic()
    while time.monotonic() - t0 < seconds:
        one, t = status().get("shown", 0), time.monotonic()
        time.sleep(1.5)
        if (status().get("shown", 0) - one) / (time.monotonic() - t) >= fps * 0.85:
            return round(time.monotonic() - t0, 1)
    return None


def idle(name):
    check(name + ": back to idle", wait_for(lambda s: s["mirroring"] == 0 and s["announcing"], 10))


class Browser:
    """Sends like the page does. TLS runs in memory, so that one thread can wait for data while another sends."""
    def __init__(self):
        c = ssl.SSLContext(ssl.PROTOCOL_TLS_CLIENT)
        c.check_hostname, c.verify_mode = False, ssl.CERT_NONE     # the screen makes its own certificate
        self.raw = socket.create_connection((o.host, 8443), 5)
        self.raw.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        self.raw.settimeout(20)
        self.come, self.go = ssl.MemoryBIO(), ssl.MemoryBIO()
        self.tls = c.wrap_bio(self.come, self.go, server_hostname=o.host)
        self.lock = threading.Lock()
        self.on, self.end = True, None
        self.wait(self.tls.do_handshake)
        self.write((f"GET /mirror HTTP/1.1\r\nHost: {o.host}:8443\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n"
                    f"Origin: https://{o.host}:8443\r\nSec-WebSocket-Version: 13\r\nSec-WebSocket-Key: "
                    + base64.b64encode(os.urandom(16)).decode() + "\r\n\r\n").encode())
        head = b""
        while not head.endswith(b"\r\n\r\n"):
            head += self.wait(lambda: self.tls.read(1))
        if b" 101 " not in head:
            raise RuntimeError(head)
        self.raw.settimeout(None)                                  # the screen says nothing while all is well
        threading.Thread(target=self.read, daemon=True).start()

    def wait(self, what):
        """Does a TLS step, fetching from the network whatever it still needs."""
        while True:
            with self.lock:
                try:
                    return what()
                except ssl.SSLWantReadError:
                    pass
                finally:
                    d = self.go.read()
                    if d:
                        self.raw.sendall(d)
            d = self.raw.recv(65536)                                # the lock is free meanwhile
            with self.lock:
                self.come.write(d) if d else self.come.write_eof()

    def write(self, d):
        with self.lock:
            self.tls.write(d)
            self.raw.sendall(self.go.read())

    def read(self):
        """Waits for the close frame, which says why the session ended."""
        try:
            d = self.wait(lambda: self.tls.read(200))
            self.end = d[4:].decode() if d[:1] == b"\x88" else "connection closed"
        except (OSError, ssl.SSLError) as e:
            self.end = self.end or f"connection lost: {e}"
        self.on = False

    def send(self, kind, t, data=b""):
        m = struct.pack(">BQ", kind, int(t * 1e6)) + data
        n = len(m)
        head = b"\x82" + (bytes([128 | n]) if n < 126 else b"\xfe" + struct.pack(">H", n) if n < 65536 else b"\xff" + struct.pack(">Q", n))
        try:
            mask = os.urandom(4)
            x = int.from_bytes(m, "big") ^ int.from_bytes((mask * (n // 4 + 1))[:n], "big")
            self.write(head + mask + x.to_bytes(n, "big"))
        except (OSError, ssl.SSLError) as e:
            self.end = self.end or f"cannot send: {e}"
            self.on = False

    def picture(self, i):
        u, d, at = units[i], b"", 0
        while at < len(u):
            n = struct.unpack_from(">I", u, at)[0]
            d += CODE + u[at + 4:at + 4 + n]
            at += 4 + n
        self.send(1, time.monotonic(), (CODE + sps + CODE + pps if i == 0 else b"") + d)

    def play(self, seconds, still=0, sound=True):
        """Pictures (only the first `still` when given) and 4 KB pieces of sound, each at its time."""
        t0, v, k = time.monotonic(), 0, 0
        while self.on and time.monotonic() - t0 < seconds:
            t = time.monotonic() - t0
            if v < (still or len(units)) and t >= v / fps:
                self.picture(v)
                v += 1
            elif sound and t >= k * 1024 / 44100:
                self.send(2, t0 + k * 1024 / 44100, pcm[k * 4096 % len(pcm):][:4096])
                k += 1
            else:
                time.sleep(0.002)

    def background(self, *args, **kw):
        t = threading.Thread(target=self.play, args=args, kwargs=kw, daemon=True)
        t.start()
        return t

    def close(self):
        self.on = False
        self.raw.close()


def airplay(port, picture):
    s = Sender(o.host, port, skew=random.uniform(1000, 100000))
    s.connect()
    if picture:
        s.start_video()
    s.start_audio()
    threading.Thread(target=s.play_audio, args=(eld_packets(os.path.join(MEDIA, "beep.eld")), s.now() + 0.05), daemon=True).start()
    return s


def t_normal():
    b = Browser()
    b.background(8)
    time.sleep(6)
    s = status()
    check("normal: the picture moves", s["fps"] >= fps * 0.85 and s["skipped"] <= 5, {k: s.get(k) for k in ("fps", "shown", "skipped", "delayMs")})
    check("normal: sound plays", s["audioPlayed"] > 150, s["audioPlayed"])
    b.close()
    idle("normal")


def t_song():
    """Music over a picture that does not change, for longer than a silent sender is given."""
    b = Browser()
    b.play(32, still=1)
    check("song: 32 s of sound over one picture goes on", b.on and status()["mirroring"] == 1, b.end or "")
    b.close()
    idle("song")


def t_last():
    """The last one to start wins, also when they start close together."""
    for gap in (2.0, 0.5, 0.1, 0.0):
        first = Browser()
        first.background(20)
        time.sleep(gap)
        second = Browser()
        second.background(20)
        r = settles()
        check(f"last: after {gap} s only the second one shows", second.on and not first.on and r is not None,
              (first.end, second.end, r))
        first.close()
        second.close()
        idle(f"last {gap}")


def t_airplay():
    """Takeovers in both directions, several times: the decoder must survive each."""
    for i in range(4):
        b = Browser()
        b.background(20)
        time.sleep(1.5 + i * 0.13)
        s = airplay(status()["port"], True)
        (w, h, _), t0 = SIZES[o.clip], s.now()
        for k in range(fps * 3):
            time.sleep(max(0, t0 + k / fps - s.now()))
            if k == 0:
                s.send_codec(sps, pps, w, h, t0)
            s.send_picture(units[k], t0 + k / fps, k == 0)
        st = status()
        check(f"airplay {i}: takes the screen from the browser", not b.on and st.get("shown", 0) > fps * 2 and st["mirroring"] == 1,
              (b.end, st.get("shown")))
        c = Browser()
        c.background(20)
        r = settles()
        check(f"airplay {i}: the browser takes it back", c.on and r is not None, (c.end, r))
        for x in (b, c, s):
            x.close()
        idle(f"airplay {i}")


def t_music():
    """AirPlay music goes on while a browser has the screen: its sound must stay out."""
    s = airplay(status()["port"], False)
    time.sleep(2)
    before = status()["audioPackets"]
    check("music: AirPlay sound without a picture arrives", before > 0, before)
    b = Browser()
    b.background(20, sound=False)
    time.sleep(1)
    one = status()
    time.sleep(3)
    two = status()
    check("music: none of it gets into the browser's session", two["audioPackets"] == one["audioPackets"] and b.on and two["mirroring"] == 1,
          two["audioPackets"] - one["audioPackets"])
    b.close()
    time.sleep(3)
    check("music: it is heard again afterwards", status()["audioPackets"] > two["audioPackets"])
    s.close()
    idle("music")


def t_flood():
    """Sound in huge messages must be refused, not stored."""
    b = Browser()
    b.picture(0)
    b.send(2, time.monotonic(), bytes(3 * 1024 * 1024))
    time.sleep(2)
    check("flood: refused", not b.on, b.end or "")
    b.close()
    idle("flood")


tests = {n[2:]: f for n, f in list(globals().items()) if n.startswith("t_")}
only = [x for x in o.only.split(",") if x]
if set(only) - set(tests):
    sys.exit("unknown test; there are: " + ", ".join(tests))
start = status()
print(start["name"], "version", start["version"], "on Android", start["android"])
for n, f in tests.items():
    if not only or n in only:
        f()
print("FAILED: " + ", ".join(failed) if failed else "all passed")
sys.exit(1 if failed else 0)
