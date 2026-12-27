#!/usr/bin/env python3
"""Relay for Android: small everyday things that were broken in 1.4.11, e2e against the local Mattermost.

Run from the repo root (debug APK built, emulator up, local Mattermost on :8065):

    python3 Tools/relay-e2e/test_small_fixes.py [--no-install] [step …]

alice is in the app. Steps (all by default, in this order):

  pins            the favourite chats of a new session stay pinned (three fresh logins)
  data_usage      Settings > Data Usage: no negative size
  username        Profile > Username changes the Mattermost username (and back)
  stickers        a request for stickers without a cached list gets an (empty) list, not "not modified"
  music           a song is in Music of the chat's shared media, not in Files
  themes          Settings > Chat Settings: colour theme previews
  emoji           emoji search finds emoji by Mattermost's names
"""

import argparse
import os
import re
import sys
import time

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import relaye2e as r  # noqa: E402
import test_a3_read as a3  # noqa: E402
import test_a6_hygiene as a6  # noqa: E402
from test_a4_live import open_chat, wait_until  # noqa: E402
from test_a7b_find_members import Rest, png  # noqa: E402

STEPS = {}


def step(f):
    STEPS[f.__name__] = f
    return f


def tap(d, *names, low=0, high=9999, wait=2.0, scroll=0):
    """Taps the first node whose whole text or description matches one of the patterns, scrolling down if needed."""
    for attempt in range(scroll + 1):
        for n in d.dump():
            if low <= n.bounds[1] <= high and any(re.fullmatch(p, t.strip(), re.S) for p in names for t in (n.text, n.desc) if t):
                d.tap_node(n)
                time.sleep(wait)
                return n
        if attempt < scroll:
            d.shell("input swipe 540 1700 540 900 400")
            time.sleep(1.2)
    return None


def settings(d, *rows):
    d.force_stop()
    d.launch()
    time.sleep(5)
    return tap(d, "Settings") is not None and all(tap(d, row, high=2100, scroll=7) for row in rows)


@step
def pins(d, check, password):
    """The first directory read of a new session was taken for a switch of collapsed threads, which reloaded every chat and
    dropped the pins that had just arrived (every second login)."""
    alice = Rest("alice", password)
    wanted = [p for p in alice.call("GET", "/users/me/preferences") if p["category"] in ("favorite_channel", "favorite_direct_channel") and p["value"] == "true"]
    for i in range(3):
        a6.fresh_login(d, check, "alice", password)
        time.sleep(6)
        switched = "collapsed threads switched" in d.logcat("RelayBridge", "RelayLive")
        pinned = [v["title"] for v in a3.dump_dialogs(d)[0].values() if v["pinned"]]
        check.ok("login %d: favourites are pinned" % (i + 1), wanted and len(pinned) == len(wanted), "%s of %d" % (pinned, len(wanted)))
        check.ok("login %d: no reload of every chat" % (i + 1), not switched)


@step
def data_usage(d, check, password):
    """File bytes were subtracted from a total that never counted them, so Messages went below zero."""
    alice, bob = Rest("alice", password), Rest("bob", password)
    dm = alice.call("POST", "/channels/direct", [alice.me["id"], bob.me["id"]])["id"]
    post = bob.post(dm, "", [bob.upload(dm, "notes.bin", os.urandom(400000), "application/octet-stream"), bob.upload(dm, "photo.png", png(1600, 1200), "image/png")])
    try:
        d.force_stop()
        d.launch()
        time.sleep(5)
        open_chat(d, dm, wait=8)  # the photo loads by itself
        check.ok("Data Usage opens", settings(d, "Data and Storage.*", "Data [Uu]sage.*"))
        time.sleep(2)
        texts = d.screen_texts()
        sizes = [t for t in texts if re.search(r"\d\s*(B|KB|MB|GB)\b", t)]
        messages = next((sizes_after for i, t in enumerate(texts) if t.startswith("Messages") for sizes_after in [" ".join(texts[i:i + 3])]), "")
        check.ok("no size is negative", sizes and not any(re.search(r"[-−–]\s*\d", t) for t in sizes), str(sizes)[:300])
        check.ok("Messages has a size", re.search(r"[1-9]", messages) is not None, messages)
    finally:
        bob.call("DELETE", "/posts/" + post["id"])


@step
def username(d, check, password):
    """The screen was offered but refused to open."""
    alice = Rest("alice", password)
    new = "alice.e2e-" + str(int(time.time()) % 10000)

    def field():
        return next((n for n in d.dump() if n.cls.endswith("EditText")), None)
    try:
        d.force_stop()
        d.launch()
        time.sleep(5)
        check.ok("Profile opens", tap(d, "Profile", low=2000) is not None)
        row = next((n for n in d.dump() if "@alice" in (n.text + n.desc) and n.bounds[1] > 300), None)
        if not check.ok("profile shows the username", row is not None, str(d.screen_texts()[:12])):
            return
        x, y = row.center
        d.shell("input swipe %d %d %d %d 900" % (x, y, x, y))
        time.sleep(1.5)
        tap(d, "Change Username")
        f = field()
        if not check.ok("Username screen opens", f is not None and f.text == "alice", str(d.screen_texts()[:12])):
            return
        texts = " ".join(d.screen_texts())
        check.ok("no Telegram texts", not re.search(r"Telegram|t\.me|phone number", texts), texts[:200])
        d.clear_field(f, 12)
        d.type_text("1x")
        time.sleep(1.5)
        check.ok("a name against the rules is refused", d.find(text="must start with a letter", contains=True) is not None)
        d.clear_field(field(), 12)
        d.type_text("bob")
        check.ok("a taken name is refused", d.wait_for(text="already taken", contains=True, timeout=8) is not None)
        d.clear_field(field(), 12)
        d.type_text(new)
        check.ok("a free name is available", d.wait_for(text="is available", contains=True, timeout=8) is not None)
        tap(d, "Save", wait=4)
        check.ok("the server has the new name", alice.call("GET", "/users/me")["username"] == new)
        check.ok("the profile shows it", d.wait_for(text="@" + new, contains=True, timeout=8) is not None, str(d.screen_texts()[:12]))
    finally:
        alice.call("PUT", "/users/me/patch", {"username": "alice"})


@step
def stickers(d, check, password):
    """Change Your Color > Apply asks for preview stickers and casts the answer: it crashed the app."""
    check.ok("Change Your Color opens", settings(d, "Chat Settings.*", "Change Your Color.*"))
    w, h = a6.screen_size(d)
    d.tap(w // 2, int(h * 0.938))  # "Apply Style": the button has no text in the dump
    time.sleep(4)
    check.ok("a sheet opens over the screen", d.find(text="My Gifts") is None, str(d.screen_texts())[:300])
    check.ok("the app did not crash", not d.crashes(), d.adb("logcat", "-d", "-b", "crash", check=False)[:600])


@step
def music(d, check, password):
    """Audio files were converted without Telegram's audio attribute."""
    from test_search_tabs import tone
    alice, bob = Rest("alice", password), Rest("bob", password)
    dm = alice.call("POST", "/channels/direct", [alice.me["id"], bob.me["id"]])["id"]
    name = "relay-e2e-song-%d" % (int(time.time()) % 100000)
    post = bob.post(dm, "", [bob.upload(dm, name + ".wav", tone(), "audio/x-wav")])
    try:
        d.force_stop()
        d.launch()
        time.sleep(5)
        open_chat(d, dm, wait=4)
        check.ok("the chat shows the song", wait_until(lambda: any(name in t for t in d.screen_texts()), timeout=10), str(d.screen_texts()[-6:]))
        d.tap(520, 210)
        time.sleep(3)
        for tab, there in (("Music", True), ("Files", False)):
            opened = tap(d, tab, wait=3)
            shown = any(name in t for t in d.screen_texts())
            # a chat without files has no Files tab
            check.ok("shared media: the song is %sin %s" % ("" if there else "not ", tab), (opened and shown) if there else not (opened and shown), str(d.screen_texts()[-8:])[:300])
    finally:
        bob.call("DELETE", "/posts/" + post["id"])


@step
def themes(d, check, password):
    """The list waited for Telegram's themes from the server; the built-in ones do not need them."""
    check.ok("Chat Settings open", settings(d, "Chat Settings.*"))
    texts = d.screen_texts()
    check.ok("the built-in themes have previews", "\U0001f3e0" in texts and "\U0001f3a8" in texts, str(texts)[:300])


@step
def emoji(d, check, password):
    """The search words come from the server, and Relay sent none."""
    alice, bob = Rest("alice", password), Rest("bob", password)
    d.force_stop()
    d.launch()
    time.sleep(5)
    open_chat(d, alice.call("POST", "/channels/direct", [alice.me["id"], bob.me["id"]])["id"], wait=4)
    tap(d, "Emoji")
    tap(d, "Search.*", low=1000)
    d.type_text("cat")
    time.sleep(2)
    d.key("KEYCODE_BACK")  # the keyboard covers the results
    # The emoji are drawn without a text; their header is there only when something was found.
    check.ok("'cat' finds emoji", d.wait_for(text="Search Result", timeout=8) is not None, str(d.screen_texts()[:12]))


def main():
    parser = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    parser.add_argument("--no-install", action="store_true")
    parser.add_argument("steps", nargs="*")
    args = parser.parse_args()
    d = r.Device()
    check = r.Check("small fixes")
    password = r.mm_password()
    if not args.no_install:
        print(d.install().strip().splitlines()[-1])
    check.ok("chat list after login", a6.fresh_login(d, check, "alice", password) is not None)
    for name in args.steps or STEPS:
        STEPS[name](d, check, password)
    crashes = d.crashes()
    check.ok("no crash", not crashes, d.adb("logcat", "-d", "-b", "crash", check=False)[-1500:] if crashes else "")
    print(check.summary())
    sys.exit(0 if check.passed else 1)


if __name__ == "__main__":
    main()
