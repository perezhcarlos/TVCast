#!/usr/bin/env python3
"""A small AirPlay mirroring sender, to test the receiver without a Mac or an iPhone.

    tools/make_media.sh
    tools/fake_sender.py HOST [--clip 1080p30] [--audio eld|none] [--seconds 20]

It does what an Apple sender does: pairing, FairPlay key, encrypted H.264 with one keyframe,
encrypted AAC-ELD sent three times, and clock answers. Needs the "cryptography" package.
"""
import argparse, ctypes, hashlib, os, plistlib, random, socket, struct, threading, time
from cryptography.hazmat.primitives.asymmetric.ed25519 import Ed25519PrivateKey, Ed25519PublicKey
from cryptography.hazmat.primitives.asymmetric.x25519 import X25519PrivateKey, X25519PublicKey
from cryptography.hazmat.primitives.ciphers import Cipher, algorithms, modes
from cryptography.hazmat.primitives.serialization import Encoding, PublicFormat

MEDIA = os.path.join(os.path.dirname(os.path.abspath(__file__)), "..", "build", "test")
EPOCH = 2208988800
RATE, SPF = 44100, 480


def raw(key):
    return key.public_key().public_bytes(Encoding.Raw, PublicFormat.Raw)


def ntp(t, epoch=0):
    return struct.pack(">II", int(t) + epoch, int((t % 1) * 2 ** 32))


def ctr(key, iv):
    return Cipher(algorithms.AES(key), modes.CTR(iv)).encryptor()


def sha(*parts):
    return hashlib.sha512(b"".join(parts)).digest()


def access_units(path):
    """[(sps, pps)], [length-prefixed picture]"""
    data = open(path, "rb").read()
    nals, at = [], data.find(b"\0\0\1")
    while at >= 0:
        end = data.find(b"\0\0\1", at + 3)
        nals.append(data[at + 3:end if end >= 0 else len(data)].rstrip(b"\0"))
        at = end
    sps = next(n for n in nals if n[0] & 31 == 7)
    pps = next(n for n in nals if n[0] & 31 == 8)
    units = []
    for n in nals:
        if n[0] & 31 not in (1, 5):
            continue
        if n[1] & 0x80:                                 # first_mb_in_slice == 0: a new picture
            units.append(b"")
        units[-1] += struct.pack(">I", len(n)) + n
    return sps, pps, units


def eld_packets(path):
    data, out, at = open(path, "rb").read(), [], 0
    while at < len(data):
        n = struct.unpack_from(">H", data, at)[0]
        out.append(data[at + 2:at + 2 + n])
        at += 2 + n
    return out


class Sender:
    def __init__(self, host, port, skew=0.0, offset=0):
        self.host, self.skew, self.cseq, self.offset = host, skew, 0, offset
        self.sock = socket.create_connection((host, port + offset), 5)
        self.sock.settimeout(15)
        self.file = self.sock.makefile("rb")
        self.lock = threading.Lock()
        self.alive = True
        self.clock_answers = 0
        self.timing = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        self.timing.bind(("", 0))
        threading.Thread(target=self.answer_clock, daemon=True).start()

    def now(self):
        return time.monotonic() + self.skew

    def answer_clock(self):
        while self.alive:
            try:
                d, who = self.timing.recvfrom(128)
            except OSError:
                return
            t = ntp(self.now(), EPOCH)
            self.timing.sendto(b"\x80\xd3\0\x07\0\0\0\0" + d[24:32] + t + ntp(self.now(), EPOCH), who)
            self.clock_answers += 1

    def request(self, method, url, body=b"", kind="application/octet-stream"):
        with self.lock:
            self.cseq += 1
            head = (f"{method} {url} RTSP/1.0\r\nCSeq: {self.cseq}\r\nUser-Agent: AirPlay/550.10\r\n"
                    f"DACP-ID: 1234ABCD\r\nActive-Remote: 1234\r\n")
            if body:
                head += f"Content-Type: {kind}\r\nContent-Length: {len(body)}\r\n"
            self.sock.sendall(head.encode() + b"\r\n" + body)
            status = self.file.readline().decode()
            if " 200 " not in status:
                raise RuntimeError(f"{method} {url}: {status!r}")
            size = 0
            while True:
                line = self.file.readline().decode().strip()
                if not line:
                    break
                if line.lower().startswith("content-length:"):
                    size = int(line.split(":")[1])
            return self.file.read(size)

    def plist(self, method, url, obj):
        d = self.request(method, url, plistlib.dumps(obj, fmt=plistlib.FMT_BINARY), "application/x-apple-binary-plist")
        return plistlib.loads(d) if d else {}

    def connect(self):
        info = plistlib.loads(self.request("GET", "/info"))
        ed, x = Ed25519PrivateKey.generate(), X25519PrivateKey.generate()
        server_ed = self.request("POST", "/pair-setup", raw(ed))
        d = self.request("POST", "/pair-verify", b"\1\0\0\0" + raw(x) + raw(ed))
        server_x, sig = d[:32], d[32:]
        secret = x.exchange(X25519PublicKey.from_public_bytes(server_x))
        c = ctr(sha(b"Pair-Verify-AES-Key", secret)[:16], sha(b"Pair-Verify-AES-IV", secret)[:16])
        Ed25519PublicKey.from_public_bytes(server_ed).verify(c.update(sig), server_x + raw(x))
        self.request("POST", "/pair-verify", b"\0\0\0\0" + c.update(ed.sign(raw(x) + server_x)))

        if len(self.request("POST", "/fp-setup", b"FPLY\3\1\1\0\0\0\0\4\2\0\1\xbb")) != 142:
            raise RuntimeError("fp-setup 1")
        msg = b"FPLY\3\1\3\0\0\0\0\x98\1\x8f\x1a\x9c" + os.urandom(148)
        if self.request("POST", "/fp-setup", msg)[12:] != msg[144:]:
            raise RuntimeError("fp-setup 2")
        ekey, key = os.urandom(72), ctypes.create_string_buffer(16)
        lib = ctypes.CDLL(os.path.join(MEDIA, "libplayfair.dylib"))
        lib.playfair_decrypt(ctypes.create_string_buffer(msg, 164), ctypes.create_string_buffer(ekey, 72), key)
        self.key, self.iv = sha(key.raw, secret)[:16], os.urandom(16)
        self.plist("SETUP", "rtsp://x/1", {
            "ekey": ekey, "eiv": self.iv, "deviceID": "02:00:00:00:00:01", "name": "Fake sender",
            "model": "MacBookPro18,1", "timingProtocol": "NTP", "timingPort": self.timing.getsockname()[1]})
        return info

    def start_video(self):
        sid = random.getrandbits(62)
        r = self.plist("SETUP", "rtsp://x/1", {"streams": [{"type": 110, "streamConnectionID": sid}]})
        k = sha(b"AirPlayStreamKey%d" % sid, self.key)[:16]
        self.cipher = ctr(k, sha(b"AirPlayStreamIV%d" % sid, self.key)[:16])
        self.video = socket.create_connection((self.host, r["streams"][0]["dataPort"] + self.offset), 5)
        self.video.setsockopt(socket.IPPROTO_TCP, socket.TCP_NODELAY, 1)
        self.video.settimeout(20)

    def send_codec(self, sps, pps, w, h, t, asleep=False):
        body = (bytes([1, sps[1], sps[2], sps[3], 0xff, 0xe1]) + struct.pack(">H", len(sps)) + sps
                + b"\1" + struct.pack(">H", len(pps)) + pps)
        head = struct.pack("<I", len(body)) + (b"\1\0\x56\1" if asleep else b"\1\0\x16\1") + ntp(t)[::-1]
        head += struct.pack("<ff", w, h) + bytes(16) + struct.pack("<ffffff", w, h, 0, 0, w, h)
        self.video.sendall(head.ljust(128, b"\0") + body)

    def send_picture(self, unit, t, key=False):
        head = struct.pack("<I", len(unit)) + (b"\0\x10\0\0" if key else b"\0\0\0\0") + ntp(t)[::-1]
        self.video.sendall(head.ljust(128, b"\0") + self.cipher.update(unit))

    def send_report(self):
        body = plistlib.dumps({"txUsageAvg": 1.0}, fmt=plistlib.FMT_BINARY)
        self.video.sendall((struct.pack("<I", len(body)) + b"\5\0\0\0").ljust(128, b"\0") + body)

    def start_audio(self):
        self.ctl = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        self.ctl.bind(("", 0))
        r = self.plist("SETUP", "rtsp://x/1", {"streams": [{
            "type": 96, "ct": 8, "spf": SPF, "sr": RATE, "audioFormat": 0x1000000, "isMedia": True,
            "usingScreen": True, "controlPort": self.ctl.getsockname()[1]}]})["streams"][0]
        self.ports = r["dataPort"] + self.offset, r["controlPort"] + self.offset
        self.request("RECORD", "rtsp://x/1")
        self.request("SET_PARAMETER", "rtsp://x/1", b"volume: 0.000000\r\n", "text/parameters")

    def answer_resends(self):
        while self.alive:
            try:
                d, who = self.ctl.recvfrom(64)
            except OSError:
                return
            if len(d) < 8 or d[1] != 0xd5:
                continue
            first, count = struct.unpack(">HH", d[4:8])
            self.resends += count
            for q in self.sent[first:first + count]:
                if random.random() >= self.loss:
                    self.ctl.sendto(b"\x80\xd6" + q[2:4] + q, who)

    def play_audio(self, packets, t0, loss=0.0):
        """Packet i is for time t0 + i*SPF/RATE; sent when its last sample exists. Sent 3 times."""
        s = socket.socket(socket.AF_INET, socket.SOCK_DGRAM)
        base, next_sync = 1000000, 0.0
        sent = self.sent = []
        self.loss, self.resends = loss, 0
        threading.Thread(target=self.answer_resends, daemon=True).start()
        for i, p in enumerate(packets):
            if not self.alive:
                return
            at = t0 + (i + 1) * SPF / RATE
            time.sleep(max(0, at - self.now()))
            if self.now() >= next_sync:
                t = self.now()
                rtp = base + int((t - t0) * RATE)
                self.ctl.sendto(b"\x80\xd4\0\4" + struct.pack(">I", rtp) + ntp(t, EPOCH)
                                + struct.pack(">I", rtp + 7497), (self.host, self.ports[1]))
                next_sync = t + 1
            n = len(p) // 16 * 16
            e = Cipher(algorithms.AES(self.key), modes.CBC(self.iv)).encryptor().update(p[:n]) + p[n:]
            sent.append(b"\x80\x60" + struct.pack(">HI", i & 0xffff, base + i * SPF) + bytes(4) + e)
            for q in sent[-3:]:
                if random.random() >= loss:
                    s.sendto(q, (self.host, self.ports[0]))

    def teardown(self):
        self.plist("TEARDOWN", "rtsp://x/1", {"streams": [{"type": 110}]})
        try:
            self.plist("TEARDOWN", "rtsp://x/1", {})
        except (OSError, RuntimeError):
            pass

    def close(self):
        self.alive = False
        for s in (self.sock, getattr(self, "video", None), getattr(self, "ctl", None), self.timing):
            if s:
                s.close()


SIZES = {"1080p30": (1920, 1080, 30), "1080p60": (1920, 1080, 60), "720p30": (1280, 720, 30), "phone": (498, 1080, 30),
         "base720": (1280, 720, 30), "basephone": (332, 720, 30)}


def main():
    a = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    a.add_argument("host")
    a.add_argument("--port", type=int, default=7100)
    a.add_argument("--offset", type=int, default=0, help="added to every port (an emulator behind forwarded ports)")
    a.add_argument("--clip", default="1080p30", help="comma-separated: the picture size changes in the middle of the session")
    a.add_argument("--audio", choices=("eld", "none"), default="eld")
    a.add_argument("--seconds", type=float, default=20, help="per clip")
    a.add_argument("--still", type=int, default=0, help="send only this many pictures, then wait")
    a.add_argument("--loss", type=float, default=0, help="part of the sound packets to lose")
    a.add_argument("--vanish", action="store_true", help="stop without a word, sockets open, and wait 60 s")
    a.add_argument("--cut", action="store_true", help="reset the picture connection in the middle of a picture, then leave")
    o = a.parse_args()
    clips = [(SIZES[c], access_units(os.path.join(MEDIA, c + ".h264"))) for c in o.clip.split(",")]
    s = Sender(o.host, o.port, skew=random.uniform(1000, 100000), offset=o.offset)
    t = time.monotonic()
    info = s.connect()
    print("paired with", info.get("name"), info.get("displays", [{}])[0].get("widthPixels"), flush=True)
    s.start_video()
    if o.audio == "eld":
        s.start_audio()
    else:
        s.request("RECORD", "rtsp://x/1")
    print("set up in %d ms" % ((time.monotonic() - t) * 1000), flush=True)
    start, behind, feedback = s.now() + 0.05, 0, 0
    if o.audio == "eld":
        threading.Thread(target=s.play_audio, args=(eld_packets(os.path.join(MEDIA, "beep.eld")), start, o.loss), daemon=True).start()
    t0 = start
    for (w, h, fps), (sps, pps, units) in clips:
        for i in range(int(o.seconds * fps)):
            at = t0 + i / fps
            time.sleep(max(0, at - s.now()))
            if i < (o.still or len(units)):
                if i == 0:
                    s.send_codec(sps, pps, w, h, at)
                s.send_picture(units[i], at, i == 0)
                behind = max(behind, s.now() - at)
            if at >= feedback:
                s.send_report()
                s.request("POST", "/feedback")
                feedback = at + 2
        t0 += o.seconds
    print("sent; worst lag of the sender %d ms, clock answers %d, sound packets resent %d"
          % (behind * 1000, s.clock_answers, getattr(s, "resends", 0)), flush=True)
    if o.cut:
        s.video.sendall(struct.pack("<I", 50000).ljust(128, b"\0") + bytes(1000))
        time.sleep(0.3)                                 # the receiver now waits for the other 49000 bytes
        s.video.setsockopt(socket.SOL_SOCKET, socket.SO_LINGER, struct.pack("ii", 1, 0))
        s.video.close()
        print("cut in the middle of a picture", flush=True)
        time.sleep(1)
    elif o.vanish:
        s.alive = False
        time.sleep(60)
    else:
        s.teardown()
    s.close()


if __name__ == "__main__":
    main()
