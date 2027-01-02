"""Rewords the web page for a TV build: tv_portal.py <index.html> <TV name>. Called by build.sh."""
import re
import sys

path, name = sys.argv[1:3]
page = open(path, encoding="utf-8").read()


def section(title, body):
    """Replaces one "How to cast from..." entry; fails loudly if the page changed."""
    global page
    pattern = r"  <details><summary>%s</summary><div>.*?</div></details>\n" % re.escape(title)
    new = "" if body is None else "  <details><summary>%s</summary><div>\n%s  </div></details>\n" % (title, body)
    page, n = re.subn(pattern, lambda m: new, page, flags=re.S)
    if n != 1:
        sys.exit("tv_portal.py: section %r not found once" % title)


section("Android", "    <p>Easiest: use this page to send a file or a link.</p>\n"
        "    <p>To mirror the screen: open this page on the phone and use <b>Share this phone's screen</b>.</p>\n"
        "    <p>Apps like BubbleUPnP or Web Video Caster can cast to <b>Projector (OpenCast)</b>.</p>\n")
section("YouTube", None)
section("Windows", "    <p>To mirror the screen: open this page on the PC in Chrome or Edge, and click "
        "<b>Share this computer's screen</b>.</p>\n"
        "    <p>For a video file: right-click it, choose <b>Cast to device</b>, then "
        "<b>Projector (OpenCast)</b>.</p>\n")
page = page.replace("music, photo or YouTube link", "music or photo link").replace(", or a YouTube link.", ".")
page = page.replace("Projector (OpenCast)", "@NAME@ (OpenCast)").replace("projector", "TV")
if "Projector" in page:
    sys.exit("tv_portal.py: leftover projector wording")
page = page.replace("@NAME@", name)
open(path, "w", encoding="utf-8").write(page)
