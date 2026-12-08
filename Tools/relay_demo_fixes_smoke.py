#!/usr/bin/env python3
"""Relay for Android: the demo-recording fixes of 2026-12-08, on a device against the local Mattermost.

    RELAY_BROWSER_MM_URL=http://127.0.0.1:8065 RELAY_BROWSER_MM_TOKEN_FILE=<bot token file> \\
    tools/relay_demo_fixes_smoke.py --serial 127.0.0.1:15583 --person bob --channel <an ordinary channel id> [--shots DIR]
        [--skip tiles,topics,commands] [--lab-push ~/Developer/relay-calls-integration/ios-nav/tools/relay-lab-push.py]

The person is signed in on the device (the Android runs use alice or bob); the bot (the token) has a DM with them that
is a bot forum (topics). Steps, each PASS/FAIL, screenshots to --shots:
  tiles     A test app (slug relay-demo-stale, one M widget: a full-bleed colour) is pushed as the bot. Its picture is
            checked by the screen's pixel at the tile's centre: on the Apps tab; in the Apps drawer, where a new version
            pushed while the drawer is open replaces the picture within seconds; back on the Apps tab; then in the
            launcher's peek after a version pushed while the Apps tab is not on screen. The app is deleted at the end.
  topics    The bot's DM opened plainly lands on the topic the person was last in (a real tap on a topic tab, leave,
            open again), and stays on "New Chat" when that was where they were.
  commands  In the bot's DM "/approve" (unknown to the server) is sent as a message without the "Unknown command"
            question, as a reply in the topic it was typed in; "/echo" (a real Mattermost command) still runs; in
            --channel "/approve" still asks. The person's own test posts are deleted.
"""
import argparse
import json
import os
import shutil
import subprocess
import sys
import tempfile
import time
import urllib.error
import urllib.request
import uuid

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, os.path.join(HERE, "relay-e2e"))
sys.path.insert(0, HERE)
import relaye2e  # noqa: E402
import relay_nav_smoke as navsmoke  # noqa: E402

PACKAGE = relaye2e.PACKAGE
SLUG = "relay-demo-stale"
COLORS = {"A": (0xd7, 0x00, 0x15), "B": (0x00, 0x7a, 0x33), "C": (0x00, 0x40, 0xdd), "D": (0xff, 0x95, 0x00)}
DEFAULT_LAB_PUSH = os.path.expanduser("~/Developer/relay-calls-integration/ios-nav/tools/relay-lab-push.py")


class Rest:
    def __init__(self, base, token):
        self.base, self.token = base.rstrip("/"), token

    def call(self, method, path, body=None):
        req = urllib.request.Request(self.base + path, data=json.dumps(body).encode() if body is not None else None, method=method,
                                     headers={"Authorization": "Bearer " + self.token, "Content-Type": "application/json"})
        try:
            with urllib.request.urlopen(req, timeout=30) as r:
                raw = r.read()
                return r.status, (json.loads(raw) if raw else {})
        except urllib.error.HTTPError as e:
            return e.code, {}


def wait_for(fn, timeout, step=0.7):
    end = time.time() + timeout
    while time.time() < end:
        v = fn()
        if v:
            return v
        time.sleep(step)
    return None


def pixel(d, x, y):
    """The screen's colour at (x, y) (raw screencap: a 12 or 16 byte header, then RGBA rows)."""
    raw = d.adb("exec-out", "screencap", binary=True, timeout=60)
    w = int.from_bytes(raw[0:4], "little")
    h = int.from_bytes(raw[4:8], "little")
    header = len(raw) - w * h * 4
    if not (0 <= x < w and 0 <= y < h) or header not in (12, 16):
        return None
    i = header + (y * w + x) * 4
    return tuple(raw[i:i + 3])


def near(rgb, want, tol=48):
    return rgb is not None and all(abs(a - b) <= tol for a, b in zip(rgb, want))


def write_fixture(folder, version):
    os.makedirs(folder, exist_ok=True)
    r, g, b = COLORS[version]
    files = {
        "lab.json": json.dumps({"name": "Stale Check", "icon": "🧪", "color": "#5856d6"}),
        "relay.json": json.dumps({"widgets": [{"id": "ver", "name": "Version", "entry": "ver.html", "sizes": ["s", "m"], "default": "m"}]}),
        "index.html": "<!doctype html><html><body style='font:20px system-ui;padding:20px'><h1>Stale Check %s</h1></body></html>" % version,
        "ver.html": ("<!doctype html><html><head><style>body{margin:0;height:100vh;display:flex;align-items:center;"
                     "justify-content:center;background:#%02x%02x%02x;color:#fff;font:700 34px system-ui}</style></head>"
                     "<body><div>VERSION %s</div><script>relay.widget.ready();</script></body></html>") % (r, g, b, version),
    }
    for name, text in files.items():
        with open(os.path.join(folder, name), "w") as f:
            f.write(text)


def push(lab_push, base, token, person_id, folder):
    env = dict(os.environ, RELAY_BROWSER_MM_URL=base, RELAY_BROWSER_MM_TOKEN=token)
    res = subprocess.run([sys.executable, lab_push, "--user", person_id, folder], capture_output=True, text=True, env=env, timeout=120)
    return res.returncode == 0, (res.stdout + res.stderr).strip().splitlines()[:1]


def run_tiles(nav, check, a, bot, base, token, person_id):
    d = nav.d
    work = tempfile.mkdtemp(prefix="relay-demo-stale-")
    folder = os.path.join(work, SLUG)
    app_id = None

    def tab_tile():
        st = nav.remote_action("org.relaychat.DEBUG_APPS", "state").get("extra") or {}
        for t in ((st.get("widgets") or {}).get("tiles") or []):
            if str(t.get("item", "")).startswith("widget:%s/ver" % (app_id or SLUG)):
                return t.get("frame")
        return None

    def drawer_tile():
        dr = (nav.remote("drawer-state").get("extra") or {}).get("drawer") or {}
        for t in dr.get("tiles") or []:
            if t.get("key") == "widget:%s/ver" % (app_id or SLUG):
                return t.get("rect")
        return None

    def center_of(frame):
        """A point of the widget's background (its centre has the "VERSION x" text): 15 % in, 20 % down."""
        if isinstance(frame, list):
            return frame[0] + frame[2] * 15 // 100, frame[1] + frame[3] * 20 // 100
        return frame["x"] + frame["w"] * 15 // 100, frame["y"] + frame["h"] * 20 // 100

    try:
        d.hide_keyboard()
        write_fixture(folder, "A")
        ok, out = push(a.lab_push, base, token, person_id, folder)
        check.ok("tiles: version A pushed", ok, str(out))
        # "<app id>: version vN (…)": ids are never given out twice (relay-demo-stale-2 after a deleted one).
        app_id = out[0].split(":")[0].strip() if out else SLUG
        nav.home()
        nav.remote("tab", name="apps")

        def tab_shows(version):
            f = tab_tile()  # read again each time: the new app's widget moves the others as the layout settles
            return f if f and near(pixel(d, *center_of(f)), COLORS[version]) else None

        frame = wait_for(lambda: tab_shows("A"), 25)
        f = tab_tile()
        check.ok("tiles: the Apps tab shows A", frame, "%s %s" % (f, pixel(d, *center_of(f)) if f else None))
        nav.shot("31-tab-A", "Apps tab: the test widget at version A", "tiles")

        # The drawer open while the bot pushes B: its picture follows within seconds.
        nav.remote("tab", name="chats")
        time.sleep(1.0)
        nav.remote("drawer-open")
        rect = wait_for(drawer_tile, 15)
        got = wait_for(lambda: (lambda p: p if near(p, COLORS["A"]) else None)(pixel(d, *center_of(drawer_tile() or rect))) if rect else None, 10)
        check.ok("tiles: the drawer shows A", got, "%s %s" % (rect, pixel(d, *center_of(drawer_tile() or rect)) if rect else None))
        write_fixture(folder, "B")
        t0 = time.time()
        push(a.lab_push, base, token, person_id, folder)
        got = wait_for(lambda: (lambda p: p if near(p, COLORS["B"]) else None)(pixel(d, *center_of(drawer_tile() or rect))), 15)
        check.ok("tiles: a version pushed while the drawer is open replaces its picture (%.1f s)" % (time.time() - t0), got,
                 str(pixel(d, *center_of(drawer_tile() or rect))))
        nav.shot("32-drawer-B", "Apps drawer: the picture follows the push to version B", "tiles")
        nav.remote("drawer-close")
        time.sleep(1.5)
        nav.remote("tab", name="apps")
        got = wait_for(lambda: tab_shows("B"), 6)
        check.ok("tiles: back on the Apps tab, B", got)
        # Opened once, so it is recent: the launcher's first peek.
        frame = tab_tile()
        if frame:
            d.tap(*center_of(frame))
            time.sleep(2.5)
            nav.back()
            time.sleep(1.5)

        # A version pushed while the Apps tab is not on screen reaches the launcher's peek.
        nav.remote("tab", name="chats")
        time.sleep(1.0)
        write_fixture(folder, "C")
        t0 = time.time()
        push(a.lab_push, base, token, person_id, folder)

        def peek():
            r = nav.remote("launcher", **{"do": "show"})
            items = ((r.get("extra") or {}).get("launcher") or {}).get("items") or []
            it = next((i for i in items if i.get("kind") == "widget" and i.get("app") == app_id), None)
            p = pixel(d, *center_of(it["rect"])) if it else None
            nav.remote("launcher", **{"do": "dismiss"}) if not near(p, COLORS["C"]) else None
            return it if near(p, COLORS["C"]) else None

        time.sleep(4)
        got = wait_for(peek, 20, 2.0)
        check.ok("tiles: the launcher's peek shows C, pushed while the Apps tab was not on screen (%.1f s)" % (time.time() - t0), got,
                 "the widget is a peek only once it is recent or among the tab's first widgets")
        nav.shot("33-launcher-C", "Launcher peek: version C, pushed while the Apps tab was not on screen", "tiles")
        nav.remote("launcher", **{"do": "dismiss"})
    finally:
        if app_id:
            bot.call("DELETE", "/plugins/org.relaychat.browser/v1/apps/" + app_id)
        shutil.rmtree(work, ignore_errors=True)


def tab_nodes(d):
    nodes = d.dump()
    new = next((n for n in nodes if n.text == "New Chat" and n.cls.endswith("TextView")), None)
    if not new:
        return None, []
    row = [n for n in nodes if n.cls.endswith("TextView") and n.bounds[1] == new.bounds[1] and n is not new and n.text]
    return new, sorted(row, key=lambda n: n.bounds[0])


def open_dm(nav, dm):
    nav.d.shell("am broadcast -a org.relaychat.DEBUG_OPEN_CHAT -p %s --es channel %s" % (PACKAGE, dm), check=False)
    time.sleep(3.5)


def leave_chat(nav):
    back = nav.d.find(desc="Go back")
    if back:
        nav.d.tap_node(back)
    else:
        nav.back()
    time.sleep(1.5)


def run_topics(nav, check, dm, dialog_hint=""):
    d = nav.d
    nav.home()
    open_dm(nav, dm)
    new, tabs = tab_nodes(d)
    tabs = [t for t in tabs if not t.text.startswith("relay-demo")]  # not one a run of this smoke left
    if not check.ok("topics: the bot's DM shows its topic bar", new and tabs, str([t.text for t in tabs][:4])):
        return None
    d.logcat_clear()
    d.tap_node(tabs[0])
    m = d.wait_log(r"last topic of (\d+): (\d+) \(tab\)", 10, tags=["RelayBotTopics"])
    check.ok("topics: a real tap on a topic tab is remembered", m and m.group(2) != "0", m.group(0) if m else "")
    topic = m.group(2) if m else None
    leave_chat(nav)
    d.logcat_clear()
    open_dm(nav, dm)
    m2 = d.wait_log(r"reopened (\d+) on its last topic (\d+)", 8, tags=["RelayBotTopics"])
    check.ok("topics: opened again plainly, the DM is on that topic", m2 and m2.group(2) == topic, m2.group(0) if m2 else "")
    nav.shot("41-topics-reopened", "The bot's DM opened again: on the topic the person was last in", "topics")
    new, tabs = tab_nodes(d)
    if new:
        d.tap_node(new)
        time.sleep(1.5)
    leave_chat(nav)
    d.logcat_clear()
    open_dm(nav, dm)
    time.sleep(1.0)
    log = d.logcat("RelayBotTopics")
    check.ok("topics: last on New Chat, it opens on New Chat", "reopened" not in log, log[-300:])
    nav.shot("42-topics-newchat", "Last on New Chat: it stays on New Chat", "topics")
    leave_chat(nav)
    return topic


def send_text(d, text):
    field = next((n for n in d.dump() if n.cls.endswith("EditText") and n.text != "Search Chats"), None)
    if not field:
        return False
    if field.text and field.text != "Message":
        d.clear_field(field)  # a draft left there
    d.tap_node(field)
    time.sleep(0.5)
    d.type_text(text)
    time.sleep(0.8)
    send = d.find(desc="Send")
    if not send:
        return False
    # The button is drawn at the view's right end (its centre is the attach button's place).
    d.tap(send.bounds[2] - 48, (send.bounds[1] + send.bounds[3]) // 2)
    return True


def run_commands(nav, check, a, person, me, dm):
    d = nav.d
    mine = []

    def find_post(message, since):
        s, page = person.call("GET", "/api/v4/channels/%s/posts?per_page=30" % dm)
        for p in (page.get("posts") or {}).values():
            if p.get("message") == message and p.get("user_id") == me["id"] and p.get("create_at", 0) >= since and not p.get("delete_at"):
                return p
        return None

    nav.home()
    open_dm(nav, dm)
    new, tabs = tab_nodes(d)
    tabs = [t for t in tabs if not t.text.startswith("relay-demo")]  # not one a run of this smoke left
    if tabs:
        d.tap_node(tabs[0])
        time.sleep(2.0)
    since = int(time.time() * 1000) - 5000
    check.ok("commands: /approve typed in a topic", send_text(d, "/approve"))
    time.sleep(2.5)
    asked = d.find(text="Unknown command")
    check.ok("commands: no \"Unknown command\" question in a bot's DM", not asked)
    nav.shot("51-approve-in-topic", "/approve in a topic of the bot's DM: sent as a message", "commands")
    if asked:
        cancel = d.find(text="Cancel")
        if cancel:
            d.tap_node(cancel)
    p = wait_for(lambda: find_post("/approve", since), 10)
    check.ok("commands: /approve went out as a message, a reply in that topic", p and p.get("root_id"), json.dumps({k: (p or {}).get(k) for k in ("id", "root_id")}))
    if p:
        mine.append(p["id"])
    # A real Mattermost command still runs (its answer in the same thread).
    probe = "relay-demo-echo-" + uuid.uuid4().hex[:6]
    check.ok("commands: /echo typed in the topic", send_text(d, "/echo " + probe))
    e = wait_for(lambda: find_post(probe, since), 10)
    check.ok("commands: /echo (a real Mattermost command) still runs, in the topic", e and p and e.get("root_id") == p.get("root_id"),
             json.dumps({k: (e or {}).get(k) for k in ("id", "root_id")}))
    if e:
        mine.append(e["id"])
    # From "New Chat": top-level, as every slash command (never a topic of its own while it has no replies).
    new, tabs = tab_nodes(d)
    if new:
        d.tap_node(new)
        time.sleep(1.5)
    since2 = int(time.time() * 1000) - 2000
    send_text(d, "/approve")
    time.sleep(2.5)
    check.ok("commands: no question from New Chat either", not d.find(text="Unknown command"))
    t = wait_for(lambda: find_post("/approve", since2), 10)
    check.ok("commands: from New Chat /approve goes out top-level", t and not t.get("root_id"), json.dumps({k: (t or {}).get(k) for k in ("id", "root_id")}))
    if t:
        mine.append(t["id"])
    d.hide_keyboard()
    leave_chat(nav)
    if a.channel:
        nav.open_chat(a.channel)
        send_text(d, "/approve")
        asked = d.wait_for(text="Unknown command", timeout=8)
        check.ok("commands: elsewhere (--channel) /approve still asks", asked)
        nav.shot("52-approve-in-channel", "/approve in an ordinary channel: the question stays", "commands")
        cancel = d.find(text="Cancel")
        if cancel:
            d.tap_node(cancel)
            time.sleep(1.0)
        field = next((n for n in d.dump() if n.cls.endswith("EditText") and n.text and n.text != "Search Chats"), None)
        if field:
            d.clear_field(field)
        d.hide_keyboard()
        leave_chat(nav)
    for pid in mine:
        person.call("DELETE", "/api/v4/posts/" + pid)


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__.split("\n")[0])
    ap.add_argument("--serial", default=os.environ.get("RELAY_SERIAL", "emulator-5554"))
    ap.add_argument("--person", default="bob")
    ap.add_argument("--channel", default="", help="an ordinary channel (id) for the 'commands elsewhere' check")
    ap.add_argument("--shots", default="")
    ap.add_argument("--skip", default="")
    ap.add_argument("--lab-push", dest="lab_push", default=DEFAULT_LAB_PUSH)
    a = ap.parse_args(argv)
    relaye2e.forbid_ios_user(a.person)
    skip = set(x for x in a.skip.split(",") if x)
    base = os.environ.get("RELAY_BROWSER_MM_URL", "http://127.0.0.1:8065")
    token = os.environ.get("RELAY_BROWSER_MM_TOKEN") or open(os.environ["RELAY_BROWSER_MM_TOKEN_FILE"]).read().strip()
    if a.shots:
        os.makedirs(a.shots, exist_ok=True)
    person, me = navsmoke.Rest.login(base, a.person, relaye2e.mm_password())
    bot = Rest(base, token)
    s, bot_me = bot.call("GET", "/api/v4/users/me")
    s, dm = bot.call("POST", "/api/v4/channels/direct", [bot_me["id"], me["id"]])
    nav = navsmoke.Nav(a.serial, a.shots)
    check = relaye2e.Check("demo-fixes")
    nav.check = check
    try:
        if "tiles" not in skip:
            run_tiles(nav, check, a, bot, base, token, me["id"])
        if "topics" not in skip:
            run_topics(nav, check, dm["id"])
        if "commands" not in skip:
            run_commands(nav, check, a, person, me, dm["id"])
    finally:
        nav.home()
        if a.shots:
            with open(os.path.join(a.shots, "index.json"), "w") as f:
                json.dump(sorted(nav.index, key=lambda e: e["file"]), f, indent=1)
    print(check.summary())
    return 0 if check.passed else 1


if __name__ == "__main__":
    sys.exit(main())
