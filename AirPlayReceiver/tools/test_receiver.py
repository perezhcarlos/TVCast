#!/usr/bin/env python3
"""Checks a running receiver with fake_sender.py: picture, sound, and sessions that end badly.

    tools/test_receiver.py HOST [--clips 1080p30,phone] [--offset N] [--adb SERIAL] [--only NAME,...]

Shows test pictures on the screen and beeps for about three minutes.
"""
import argparse, json, os, socket, subprocess, sys, time, urllib.request

HERE = os.path.dirname(os.path.abspath(__file__))
a = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
a.add_argument("host")
a.add_argument("--clips", default="1080p30,phone", help="two clips of different size")
a.add_argument("--offset", type=int, default=0)
a.add_argument("--adb", help="also press Back on this device during a session")
a.add_argument("--only", default="")
o = a.parse_args()
big, small = o.clips.split(",")
failed = []


def status():
    with urllib.request.urlopen(f"http://{o.host}:{8091 + o.offset}/api/status", timeout=5) as r:
        return json.load(r)


def send(*args):
    return subprocess.Popen([sys.executable, os.path.join(HERE, "fake_sender.py"), o.host, "--port", str(PORT), "--offset", str(o.offset), *args],
                            stdout=subprocess.PIPE, stderr=subprocess.STDOUT, text=True)


def wait_for(what, seconds):
    end = time.time() + seconds
    while time.time() < end:
        try:
            s = status()
            if what(s):
                return s
        except OSError:
            pass
        time.sleep(0.25)
    return None


def check(name, ok, note=""):
    print(("ok    " if ok else "FAIL  ") + name + ("  " + str(note) if note else ""), flush=True)
    if not ok:
        failed.append(name)


def idle(name, seconds=5):
    check(name + ": back to idle", wait_for(lambda s: s.get("mirroring") == 0 and s.get("announcing"), seconds))


def brief(s):
    return {k: s.get(k) for k in ("frames", "shown", "skipped", "fps", "delayMs", "delayMaxMs", "screenMinusStampMs",
                                  "audioPackets", "audioDropped", "audioResyncs", "audioErrorMs", "audioNeedsMs")}


def t_normal():
    before = status()
    p = send("--clip", big, "--seconds", "14")
    time.sleep(12)
    s = status()
    out = p.communicate()[0]
    check("normal: the sender finished", p.returncode == 0, "" if p.returncode == 0 else out)
    fps = 60 if big.endswith("p60") else 30
    check("normal: full frame rate", s.get("fps", 0) >= fps * 0.93, brief(s))
    check("normal: picture under 200 ms", 0 < s.get("screenMinusStampMs", 0) < 200)
    check("normal: every picture could be read", s["badVideo"] == before["badVideo"] and s["keyframes"] == 1)
    got = s["audioPackets"] - before["audioPackets"]
    check("normal: all sound arrived", got > 900, got)
    check("normal: sound in step", abs(s["audioErrorMs"]) < 40 and s["audioResyncs"] - before["audioResyncs"] <= 2)
    idle("normal")


def t_still():
    p = send("--clip", big, "--seconds", "6", "--still", "1", "--audio", "none")
    s = wait_for(lambda s: s.get("shown", 0) == 1, 4)
    check("still: a single picture is shown at once", s, brief(s or status()))
    p.communicate()
    idle("still")


def t_size():
    p = send("--clip", f"{big},{small},{big}", "--seconds", "4")
    time.sleep(10)
    s = status()
    out = p.communicate()[0]
    check("size: picture goes on after the size changed", p.returncode == 0 and s.get("keyframes") == 3 and s.get("fps", 0) > 24,
          brief(s) if p.returncode == 0 else out)
    idle("size")


def t_loss():
    before = status()
    p = send("--clip", big, "--seconds", "10", "--loss", "0.35")
    time.sleep(9)
    s = status()
    out = p.communicate()[0]
    got = s["audioPackets"] - before["audioPackets"]
    check("loss: sound goes on with 35% of packets lost", got > 720, (got, out.strip().splitlines()[-1]))
    idle("loss")


def t_takeover():
    first = send("--clip", big, "--seconds", "12")
    check("takeover: first sender mirrors", wait_for(lambda s: s.get("shown", 0) > 30, 6))
    second = send("--clip", small, "--seconds", "6")
    time.sleep(4)
    s = status()
    out = second.communicate()[0]
    check("takeover: a second sender gets the screen", second.returncode == 0 and s.get("fps", 0) > 24,
          brief(s) if second.returncode == 0 else out)
    first.communicate()
    idle("takeover")


def t_vanish():
    p = send("--clip", big, "--seconds", "3", "--vanish")
    check("vanish: it mirrored first", wait_for(lambda s: s.get("mirroring"), 5))
    time.sleep(3)
    t = time.time()
    s = wait_for(lambda s: s.get("mirroring") == 0 and s.get("announcing"), 45)
    check("vanish: the screen is given back", s, "after %d s" % (time.time() - t))
    p.kill()
    p.communicate()
    p = send("--clip", big, "--seconds", "3")
    p.communicate()
    check("vanish: the next session works", p.returncode == 0)
    idle("vanish")


def t_cut():
    for i in (1, 2):
        p = send("--clip", big, "--seconds", "2", "--cut")
        out = p.communicate()[0]
        check(f"cut: the picture was cut ({i})", "cut in the middle" in out)
        p = send("--clip", big, "--seconds", "4")
        ok = wait_for(lambda s: s.get("shown", 0) > 60, 6)
        out = p.communicate()[0]
        check(f"cut: a session works after a broken one ({i})", ok and p.returncode == 0, "" if p.returncode == 0 else out[-200:])
    idle("cut")


def t_stall():
    """A client that sends one byte and waits must not block the others."""
    c = socket.create_connection((o.host, PORT + o.offset), 5)
    c.sendall(b"G")
    time.sleep(0.5)
    p = send("--clip", big, "--seconds", "3")
    ok = wait_for(lambda s: s.get("shown", 0) > 30, 12)
    c.close()
    p.communicate()
    check("stall: a stalled client does not block a sender", ok and p.returncode == 0)
    idle("stall")


def t_look():
    """A device that only asks for /info must not end somebody's session."""
    p = send("--clip", big, "--seconds", "6")
    check("look: somebody is mirroring", wait_for(lambda s: s.get("shown", 0) > 30, 6))
    c = socket.create_connection((o.host, PORT + o.offset), 5)
    c.sendall(b"GET /info RTSP/1.0\r\nCSeq: 0\r\n\r\n")
    answer = c.recv(100)
    p.communicate()
    c.close()
    check("look: a device that only looks gets an answer and ends nothing", b" 200 " in answer and p.returncode == 0)
    idle("look")


def t_song():
    """One picture, then only sound: it has to be heard."""
    before = status()
    p = send("--clip", big, "--seconds", "6", "--still", "1")
    time.sleep(5)
    s = status()
    p.communicate()
    check("song: sound plays over a picture that does not change", s["audioPlayed"] - before["audioPlayed"] > 250,
          s["audioPlayed"] - before["audioPlayed"])
    idle("song")


def t_back():
    if not o.adb:
        print("skip  back: needs --adb")
        return
    p = send("--clip", big, "--seconds", "12")
    wait_for(lambda s: s.get("shown", 0) > 30, 6)
    pressed = subprocess.run(["adb", "-s", o.adb, "shell", "input keyevent 4 && echo pressed"], capture_output=True, text=True)
    check("back: adb delivered the key", "pressed" in pressed.stdout, pressed.stderr.strip())
    idle("back", 4)
    check("back: the sender is told", p.wait(15) != 0)
    p = send("--clip", big, "--seconds", "3")
    p.communicate()
    check("back: the next session works", p.returncode == 0)
    idle("back")


tests = {n[2:]: f for n, f in list(globals().items()) if n.startswith("t_")}
only = [x for x in o.only.split(",") if x]
if set(only) - set(tests):
    sys.exit("unknown test; there are: " + ", ".join(tests))
start = status()
PORT = start["port"]
print(start["name"], "version", start["version"], "on Android", start["android"])
for n, f in tests.items():
    if not only or n in only:
        f()
print("FAILED: " + ", ".join(failed) if failed else "all passed")
sys.exit(1 if failed else 0)
