#!/usr/bin/env python3
"""Relay for Android: the filter tabs of the chat search (Chats · Media · Downloads · Links · Files · Music · Voice), e2e against
the local Mattermost.

Run from the repo root (debug APK built, emulator up, local Mattermost on :8065):

    python3 Tools/relay-e2e/test_search_tabs.py [--no-install] [--no-login] [--no-downloads]

Relay hides Telegram's Channels, Apps and Posts tabs, which moved the filters to positions whose page numbers belonged to
those tabs. With a word typed Media listed plain text messages and Links showed nothing, without Downloads Files too; with no
word Media kept loading. So each tab is checked twice, by what is on
screen and by the search the bridge was asked for (`searchGlobal kind=N`).

bob is in the app. alice makes a private channel with bob and posts one photo, one link, one text file, one song and one voice
message, all with the same word in the message or the file name; the channel is archived and the posts deleted at the end.

Relay shows an audio file as a file, never as music, so the song belongs to Files and Music stays empty.

  1. Every tab: opened, the word typed, its own item and none of the others'; the field cleared again (a typed word replaces
     the tabs by filter chips). The search the bridge got has the tab's own filter.
  2. The word stays typed: a swipe through all pages to the right and back, the same items again on every page.
  3. No word, tabs tapped back and forth: recent items of the tab's own kind, no tab keeps loading.

--no-downloads: the APK was built with DialogsActivity.includeDownloads() = false, which the app returns while a chat is open
beside the list; the filters then sit one position further left.
"""

import argparse
import os
import re
import struct
import sys
import tempfile
import time
import urllib.error
import wave

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import relaye2e as r  # noqa: E402
import test_a6_hygiene as a6  # noqa: E402
from test_a4_live import wait_until  # noqa: E402
from test_a7b_find_members import Rest, png  # noqa: E402

FILTERS = ["Media", "Links", "Files", "Music", "Voice"]
# MediaDataController.MEDIA_*: what the bridge logs for each tab's filter.
KIND = {"Media": 0, "Links": 3, "Files": 1, "Music": 4, "Voice": 2}


def tone():
    """One second of a quiet tone as WAV."""
    f = tempfile.NamedTemporaryFile(suffix=".wav", delete=False)
    with wave.open(f, "wb") as w:
        w.setnchannels(1), w.setsampwidth(2), w.setframerate(16000)
        w.writeframes(b"".join(struct.pack("<h", 3000 if (i // 20) % 2 else -3000) for i in range(16000)))
    f.close()
    with open(f.name, "rb") as g:
        data = g.read()
    os.unlink(f.name)
    return data


def tab_nodes(d, labels):
    """The search tabs on screen: label → node (the topmost node with exactly that text, under the search field)."""
    out = {}
    for n in d.dump():
        t = (n.text or n.desc).strip()
        if t in labels and t not in out and n.bounds[1] < 500:
            out[t] = n
    return out


def open_tab(d, name, labels):
    for _ in range(4):
        tabs = tab_nodes(d, labels)
        if name in tabs:
            d.tap_node(tabs[name])
            time.sleep(1.2)
            return True
        y = next(iter(tabs.values())).center[1] if tabs else 330
        shown = [labels.index(t) for t in tabs]
        left = bool(shown) and labels.index(name) < min(shown)
        d.shell("input swipe %d %d %d %d 250" % ((300, y, 850, y) if left else (850, y, 300, y)))
        time.sleep(0.8)
    return False


def page_texts(d, labels):
    return [t for t in d.screen_texts() if t.strip() not in labels]


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--serial", default=os.environ.get("RELAY_SERIAL", "emulator-5556"))
    ap.add_argument("--no-install", action="store_true")
    ap.add_argument("--no-login", action="store_true")
    ap.add_argument("--no-downloads", action="store_true")
    ap.add_argument("--user", default="bob")
    args = ap.parse_args()
    r.forbid_ios_user(args.user)
    d = r.Device(args.serial)
    check = r.Check("Search tabs")
    password = r.mm_password()
    alice, me = Rest("alice", password), Rest(args.user, password)
    word = "stabs%s" % str(int(time.time()))[-7:]
    labels = ["Chats", "Media"] + ([] if args.no_downloads else ["Downloads"]) + ["Links", "Files", "Music", "Voice"]
    team = next(t for t in alice.call("GET", "/users/me/teams") if t["name"] == "engineering")["id"]
    channel = alice.call("POST", "/channels", {"team_id": team, "name": "relay-e2e-" + word, "display_name": "Relay E2E " + word, "type": "P"})["id"]
    shots = os.path.join(r.SCREENS, "search-tabs-%s.png")
    try:
        alice.call("POST", "/channels/%s/members" % channel, {"user_id": me.me["id"]})
        photo = alice.upload(channel, word + "-photo.png", png(320, 240), "image/png")
        alice.post(channel, "", [photo])
        alice.post(channel, "%s link https://example.com/%s" % (word, word))
        alice.post(channel, "", [alice.upload(channel, word + "-notes.txt", b"plain text\n", "text/plain")])
        alice.post(channel, "", [alice.upload(channel, word + "-song.wav", tone(), "audio/x-wav")])
        voice = alice.upload(channel, word + "-voice.wav", tone(), "audio/x-wav")
        alice.call("POST", "/posts", {"channel_id": channel, "message": "", "file_ids": [voice],
                                      "props": {"relay_voice": {"v": 1, "duration": 1, "waveform": ""}}})
        # What a page must show. A link's row reads as its site's name. A photo found by its name is drawn without any text, so there Media only must not be empty.
        item = {"Media": [], "Links": ["Example"], "Files": [word + "-notes.txt", word + "-song"], "Music": ["No results"],
                "Voice": ["Relay E2E " + word + ", 0:01"]}
        own = {"Files": word + "-notes.txt", "Voice": "Relay E2E " + word + ", 0:01"}

        if not args.no_install:
            print(d.install().strip().splitlines()[-1])
        if args.no_login:
            d.force_stop(), d.launch(), time.sleep(6)
        else:
            check.ok("chat list after login", a6.fresh_login(d, check, args.user, password) is not None)
        time.sleep(3)
        field = d.find(text="Search Chats") or d.find(desc="Search Chats")
        check.ok("chat list has the search field", field is not None)
        d.tap_node(field)
        time.sleep(1.5)
        tabs = tab_nodes(d, labels)
        check.ok("search opens with its tabs", "Chats" in tabs and "Media" in tabs, str(sorted(tabs)))
        check.ok("Downloads tab " + ("hidden" if args.no_downloads else "shown"), ("Downloads" in tabs) != args.no_downloads)

        def look(name, when, settle=8):
            """The page on screen shows what belongs to the tab `name`."""
            wanted = item[name]
            if when == "tapped":  # without a word the server finds documents by extension (no audio) and no links: that page says so
                wanted = {"Media": ["Photo"], "Files": wanted[:1], "Links": ["Links from all your chats"]}.get(name, wanted)

            empty = name == "Music" or name == "Links" and when == "tapped"

            def has(texts):
                # "Messages" heads the list of plain message results: the Chats page, or the bots' page Media used to show.
                if "Messages" in [x.strip() for x in texts] or not empty and any("no results" in x.lower() for x in texts):
                    return False
                return all(any(w.lower() in x.lower() for x in texts) for w in wanted)
            texts = wait_until(lambda: (lambda t: t if has(t) else None)(page_texts(d, labels)), timeout=settle) or page_texts(d, labels)
            d.screenshot(shots % ("%s-%s" % (when, name)))
            shown = " | ".join(x.replace("\n", " ")[:60] for x in texts)
            check.ok("%s: %s shows its items" % (when, name), has(texts), shown)
            others = [t for t, w in own.items() if t != name and any(w in x for x in texts)]
            check.ok("%s: %s shows nothing of the other tabs" % (when, name), not others, str(others))

        def clear():
            d.key("KEYCODE_MOVE_END")
            for _ in range(len(word)):
                d.key("KEYCODE_DEL")
            time.sleep(1.5)

        for name in FILTERS:
            if not check.ok("query: %s tab opens" % name, open_tab(d, name, labels)):
                continue
            d.logcat_clear()
            d.type_text(word)
            time.sleep(2.5)
            look(name, "query")
            kinds = {int(k): int(n) for k, n in re.findall(r"searchGlobal kind=(-?\d+) .*?-> (\d+) msgs", d.logcat("searchGlobal kind="))}
            check.ok("query: %s asked the server for its own kind" % name, KIND[name] in kinds, "kind → results: %s" % kinds)
            clear()

        check.ok("swipe: Chats tab opens", open_tab(d, "Chats", labels))
        d.type_text(word)
        time.sleep(2.5)
        pages = labels[1:]
        for step, name in enumerate(pages + pages[-2::-1]):
            right = step >= len(pages)  # on the way back
            d.shell("input swipe %d 900 %d 900 200" % ((100, 980) if right else (980, 100)))
            time.sleep(1)
            if name != "Downloads":  # between two tabs of the filters; it has nothing to find
                look(name, "swipe-back" if right else "swipe")
        clear()

        for name in ("Media", "Voice", "Links", "Files", "Links", "Music", "Media", "Files"):
            if check.ok("tapped: %s tab opens" % name, open_tab(d, name, labels)):
                time.sleep(1.5)
                look(name, "tapped")
        crashes = d.crashes()
        check.ok("no crash", not crashes, "\n".join(crashes[:5]))
    finally:
        try:
            posts = alice.call("GET", "/channels/%s/posts?per_page=60" % channel)
            for pid in posts["order"]:
                if posts["posts"][pid]["user_id"] == alice.me["id"] and not posts["posts"][pid].get("type"):
                    alice.call("DELETE", "/posts/" + pid)
            alice.call("DELETE", "/channels/" + channel)
        except urllib.error.HTTPError as e:
            print("cleanup:", e)
        print(check.summary())
    sys.exit(0 if check.passed else 1)


if __name__ == "__main__":
    main()
