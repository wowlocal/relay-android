#!/usr/bin/env python3
"""Background tabs e2e on an emulator (iOS docs/relay-background-tabs.md; the iOS twin is
tools/relay_background_tabs_smoke.py): an app whose relay.json declares background: ["audio"] opens a tab that plays a
quiet tone, keeps playing after its screen closes, with the media notification and Relay's media session; pause/play
from the media session (the notification's path) and from the app; a tab without audio stays silent; limits and the
declaration; the notification's Stop closes the tab. Signs in as mmdev's `hiddentab-android` and drives the dev bot
`agent-browser` (as hidden_tab_e2e.py). Never prints tokens or the password.

    RELAY_SERIAL=127.0.0.1:15583 [RELAY_APK=app.apk | INSTALLED=1] [SITE_PORT=8897] [SHOTS=dir] \\
        python3 Tools/relay-background-tabs/bgtabs_e2e.py
"""
import base64, importlib.util, json, math, os, re, struct, sys, threading, time, uuid
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

WT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
sys.path.insert(0, os.path.join(WT, "Tools", "relay-e2e"))
import relaye2e as r  # noqa: E402

spec = importlib.util.spec_from_file_location("smoke", os.path.join(WT, "Tools", "relay-agent-browser-smoke.py"))
smoke = importlib.util.module_from_spec(spec)
spec.loader.exec_module(smoke)

SERIAL = os.environ["RELAY_SERIAL"]
MM = "http://127.0.0.1:8065"
USER = "g4ipups43infinikrf1n4pw44r"
CHANNEL = "kcw5ermwyf8qpezu771usjiooc"
PORT = int(os.environ.get("SITE_PORT", "8897"))
SITE = "http://127.0.0.1:%d" % PORT
PKG = "org.relaychat.android.debug"
SHOTS = os.environ.get("SHOTS", os.path.join(os.path.expanduser("~/relay-builds"), "bgtabs-android-shots"))
os.makedirs(SHOTS, exist_ok=True)


def tone_wav(seconds=4.0, rate=22050, freq=440.0, amplitude=60):
    n = int(seconds * rate)
    frames = b"".join(struct.pack("<h", int(amplitude * math.sin(2 * math.pi * freq * i / rate))) for i in range(n))
    return b"RIFF" + struct.pack("<I", 36 + len(frames)) + b"WAVEfmt " + struct.pack("<IHHIIHH", 16, 1, 1, rate, rate * 2, 2, 16) + b"data" + struct.pack("<I", len(frames)) + frames


PAGE = """<!doctype html><html><head><meta charset="utf-8"><meta name="viewport" content="width=device-width">
<title>Background Tab Player</title></head><body><h1>Player</h1><audio id="a" loop src="/tone.wav"></audio>
<script>
const a = document.getElementById('a');
a.addEventListener('playing', () => {
  if (navigator.mediaSession) {
    navigator.mediaSession.metadata = new MediaMetadata({title: 'Smoke Tone', artist: 'Relay', album: 'Tests'});
    navigator.mediaSession.setActionHandler('play', () => a.play());
    navigator.mediaSession.setActionHandler('pause', () => a.pause());
  }
});
</script></body></html>"""

APP = """<!doctype html><html><head><meta charset="utf-8"><meta name="viewport" content="width=device-width, initial-scale=1">
<title>Background Tab Probe</title></head><body style="padding-top:120px"><h1>Background Tab Probe</h1>
<button id="go" style="font-size:28px;padding:18px 40px">Listen</button>
<script>
window.__events = []; if (window.relay && relay.background) relay.background.on((e) => window.__events.push(e));
// The person's tap: runs what the test set in window.__pending (opening an audio tab needs a real tap).
document.getElementById('go').addEventListener('click', () => {
  const f = window.__pending; window.__pending = null; window.__result = null;
  if (f) f().then((out) => { window.__result = {ok: true, out: out}; }, (e) => { window.__result = {ok: false, code: e.code, message: e.message}; });
});
</script></body></html>"""


class Handler(BaseHTTPRequestHandler):
    WAV = tone_wav()

    def do_GET(self):
        if self.path.startswith("/tone.wav"):
            body, kind = Handler.WAV, "audio/wav"
        elif self.path.startswith("/audio"):
            body, kind = PAGE.encode(), "text/html; charset=utf-8"
        else:
            self.send_response(404)
            self.end_headers()
            return
        self.send_response(200)
        self.send_header("Content-Type", kind)
        self.send_header("Content-Length", str(len(body)))
        self.end_headers()
        self.wfile.write(body)

    def log_message(self, *args):
        pass


def token():
    with open(os.path.expanduser("~/.hermes/profiles/relaybrowser/.env")) as f:
        for line in f:
            if line.strip().startswith("MATTERMOST_TOKEN="):
                return line.split("=", 1)[1].strip().strip('"').strip("'")
    raise SystemExit("no MATTERMOST_TOKEN")


TOKEN = token()
d = r.Device(SERIAL)
results = []


def check(name, ok, detail=None):
    results.append((name, bool(ok)))
    print(("PASS " if ok else "FAIL ") + name + ("" if ok or detail is None else "  " + json.dumps(detail, ensure_ascii=False, default=str)[:700]), flush=True)


def remote(action, op, wait=30, **extras):
    rid = uuid.uuid4().hex[:10]
    cmd = ["am", "broadcast", "-a", action, "-p", PKG, "--es", "op", op, "--es", "rid", rid]
    for k, v in extras.items():
        cmd += ["--es", k, "'%s'" % str(v).replace("'", "'\\''")]
    d.adb("shell", " ".join(cmd))
    end = time.time() + wait
    while time.time() < end:
        raw = d.adb("shell", "run-as %s cat files/relay-agent-%s.json" % (PKG, rid), check=False)
        if raw.startswith("{"):
            d.adb("shell", "run-as %s rm -f files/relay-agent-%s.json" % (PKG, rid), check=False)
            return json.loads(raw)
        time.sleep(0.3)
    return {"ok": False, "error": "no answer (%s %s)" % (action, op)}


def apps(op, wait=30, **kw):
    return remote("org.relaychat.DEBUG_APPS", op, wait, **kw)


def api(method, path, body=None):
    for _ in range(4):
        status, out = smoke.http(MM, TOKEN, method, smoke.PLUGIN + path, body, timeout=60)
        if status != 0:
            return status, out
        time.sleep(1.5)
    return status, out


def app_js(app_id, code, timeout_s=60):
    out = apps("js", wait=timeout_s + 20, app=app_id, code=code, timeout=str(timeout_s * 1000))
    if not out.get("ok"):
        return {"__error": out.get("error")}
    return (out.get("extra") or {}).get("value")


def call(app_id, expr, timeout_s=60):
    code = ("try { const out = await %s; return {ok: true, out: out === undefined ? null : out}; }"
            " catch (e) { return {ok: false, code: e.code, message: e.message}; }") % expr
    v = app_js(app_id, code, timeout_s)
    return v if isinstance(v, dict) else {"ok": False, "raw": v}


def tapped_call(app_id, expr, wait_s=40):
    """`expr` run by the app page's Listen button, tapped for real (adb input), so it carries the person's gesture."""
    app_js(app_id, "window.__result = null; window.__pending = () => %s; return 1" % expr)
    node = d.wait_for(text="Listen", timeout=10)
    if not node:
        return {"ok": False, "code": "no_button"}
    d.tap_node(node)
    end = time.time() + wait_s
    while time.time() < end:
        v = app_js(app_id, "return window.__result")
        if isinstance(v, dict) and "ok" in v:
            return v
        time.sleep(1.0)
    return {"ok": False, "code": "no_result"}


def open_app(app_id):
    """The app's page with the bridge answering. The debug `open` answers no screen when it takes the app's card up to
    full screen, so success is the bridge answering in that app's page."""
    apps("tab", wait=20)
    out = {}
    for _ in range(5):
        out = apps("open", wait=40, app=app_id)
        for _ in range(6):
            if app_js(app_id, "return typeof relay.background", 10) == "object":
                return {"ok": True}
            time.sleep(1.0)
        apps("pull", wait=30)
        time.sleep(3)
    return out


def status(app_id, name):
    v = call(app_id, "relay.background.status(%s)" % json.dumps(name))
    return v.get("out") if v.get("ok") else None


def wait_state(app_id, name, want, seconds=15):
    end, s = time.time() + seconds, None
    while time.time() < end:
        s = status(app_id, name)
        if s and s.get("state") == want:
            return s
        time.sleep(1.0)
    return s


def session_state():
    """Relay's own media sessions in `dumpsys media_session` (Telegram's player has one too): (active, state, metadata)
    of the one that plays or is paused, else of the last one."""
    lines = d.shell("dumpsys media_session", check=False).splitlines()
    found = []
    for i, line in enumerate(lines):
        if line.strip() == "package=" + PKG:
            block = lines[i:i + 14]
            active = next((l.split("=", 1)[1].strip() for l in block if l.strip().startswith("active=")), None)
            st = next((re.search(r"state=(\w+)", l.split("PlaybackState {", 1)[1]).group(1) for l in block if "PlaybackState {" in l), None)
            meta = next((l.split("metadata:", 1)[1].strip() for l in block if "metadata:" in l), None)
            found.append((active, st, meta))
    for f in found:
        if f[1] in ("PLAYING", "PAUSED"):
            return f
    return found[-1] if found else (None, None, None)


def notification_text():
    out = d.shell("dumpsys notification --noredact", check=False)
    keep = [line.strip() for line in out.splitlines() if PKG in line or "android.title" in line or "android.text" in line or "bgtabs" in line.lower()]
    return "\n".join(keep)


def tap_notification_action(label):
    """Taps `label` (text or content description) in the notification shade or, on Android 13+, the media player
    in Quick Settings (where the session's custom actions are)."""
    node = None
    for how in ("expand-notifications", "expand-settings"):
        d.shell("cmd statusbar " + how, check=False)
        time.sleep(2.0)
        nodes = d.dump()
        node = d.find(text=label, nodes=nodes) or d.find(desc=label, nodes=nodes)
        if node:
            break
        d.screenshot(os.path.join(SHOTS, "shade-%s.png" % how))
        print("  (no %r in %s: %s)" % (label, how, sorted({n.desc for n in nodes if n.desc} | {n.text for n in nodes if n.text})[:60]))
    if node:
        d.tap_node(node)
    time.sleep(1.0)
    d.shell("cmd statusbar collapse", check=False)
    return node is not None


def main():
    server = ThreadingHTTPServer(("127.0.0.1", PORT), Handler)
    threading.Thread(target=server.serve_forever, daemon=True).start()
    if os.environ.get("INSTALLED") != "1":
        print(d.install(os.environ["RELAY_APK"]).strip().splitlines()[-1])
    d.shell("pm clear %s" % PKG, check=False)
    d.shell("pm grant %s android.permission.POST_NOTIFICATIONS" % PKG, check=False)
    for port in (8065, PORT):
        d.adb("reverse", "tcp:%d" % port, "tcp:%d" % port)
    d.logcat_clear()
    d.launch()
    time.sleep(5)
    d.broadcast("org.relaychat.DEBUG_LOGIN", server=MM, user="hiddentab-android", password=r.mm_password())
    ok = d.wait_log(r"DEBUG_LOGIN (ok|failed)[^\n]*", timeout=60, tags=["RelayDebug"])
    check("login as hiddentab-android", ok and "ok" in ok.group(0), ok.group(0) if ok else None)
    time.sleep(8)

    def push(slug, name, files):
        status_, listed = api("GET", "/v1/apps?user_id=" + USER)
        app = next((x for x in (listed.get("apps") or []) if x.get("slug") == slug), None)
        if not app:
            status_, app = api("POST", "/v1/apps", {"user_id": USER, "channel_id": CHANNEL, "slug": slug, "name": name, "icon": "🎵", "color": "#e0457b"})
        status_, pushed = api("POST", "/v1/apps/%s/versions" % app["id"], {"files": {k: base64.b64encode(v.encode()).decode() for k, v in files.items()}, "message": "bgtabs e2e"})
        check("push " + app["id"], status_ == 200, pushed)
        return app["id"]

    app_id = push("bgtabs-e2e", "Background Probe", {"index.html": APP, "relay.json": json.dumps({"background": ["audio"]})})
    other = push("bgtabs-e2e-undeclared", "Background Undeclared", {"index.html": APP})
    apps("pull", wait=30)
    time.sleep(3)
    opened = open_app(app_id)
    check("app opened", opened.get("ok"), opened.get("error"))
    time.sleep(2)

    # 1. open + play.
    play = "() => { const a = document.getElementById('a'); return a.play().then(() => true, (e) => e.name); }"
    v = call(app_id, "relay.background.open('player', %s, {capabilities: ['audio'], label: 'Smoke Player', waitFor: 'audio', fn: %s})" % (json.dumps(SITE + "/audio"), play))
    check("1-. without the person's tap: needs_tap", not v.get("ok") and v.get("code") == "needs_tap", v)
    v = tapped_call(app_id, "relay.background.open('player', %s, {capabilities: ['audio'], label: 'Smoke Player', waitFor: 'audio', fn: %s})" % (json.dumps(SITE + "/audio"), play))
    check("1a. open with audio answers ok, fn played", v.get("ok") and (v.get("out") or {}).get("tab", {}).get("name") == "player" and (v.get("out") or {}).get("value") is True, v)
    s = wait_state(app_id, "player", "playing")
    check("1b. the tab plays (state, media title)", s and s.get("state") == "playing" and (s.get("media") or {}).get("title") == "Smoke Tone", s)
    time.sleep(2)
    sess = session_state()
    check("1c. Relay's media session is active and playing", sess[0] == "true" and sess[1] in ("PLAYING", "3"), sess)
    note = notification_text()
    check("1d. the media notification shows the track", "Smoke Tone" in note or "Smoke Player" in note, note[-600:])

    # 2. the app's screen closes: still playing.
    apps("close", app=app_id)
    time.sleep(5)
    sess = session_state()
    check("2a. app closed: the media session still plays", sess[1] in ("PLAYING", "3"), sess)
    d.screenshot(os.path.join(SHOTS, "01-closed-playing.png"))
    d.shell("cmd statusbar expand-notifications", check=False)
    time.sleep(1.5)
    d.screenshot(os.path.join(SHOTS, "02-notification.png"))
    d.shell("cmd statusbar collapse", check=False)
    open_app(app_id)
    time.sleep(2)
    s = status(app_id, "player")
    check("2b. the app reattaches by name: still playing", s and s.get("state") == "playing", s)

    # 3. pause/play from the media session (the notification's and the lock screen's path) and from the app.
    d.shell("cmd media_session dispatch pause", check=False)
    s = wait_state(app_id, "player", "paused", 10)
    check("3a. pause from the media session", s and s.get("state") == "paused", s)
    d.shell("cmd media_session dispatch play", check=False)
    s = wait_state(app_id, "player", "playing", 10)
    check("3b. play from the media session", s and s.get("state") == "playing", s)
    v = call(app_id, "relay.background.media('player', 'pause')")
    s = wait_state(app_id, "player", "paused", 10)
    check("3c. pause from the app (relay.background.media)", v.get("ok") and s and s.get("state") == "paused", {"call": v, "status": s})
    v = call(app_id, "relay.background.media('player', 'play')")
    s = wait_state(app_id, "player", "playing", 10)
    check("3d. play from the app", v.get("ok") and s and s.get("state") == "playing", {"call": v, "status": s})

    # 4. a tab without audio stays silent.
    v = call(app_id, "relay.background.open('quiet', %s, {waitFor: 'audio', fn: %s})" % (json.dumps(SITE + "/audio"), play))
    time.sleep(2)
    paused = call(app_id, "relay.background.eval('quiet', () => document.getElementById('a').paused)")
    ctx = call(app_id, "relay.background.eval('quiet', () => { try { new AudioContext(); return 'made'; } catch (e) { return e.name; } })")
    check("4. a tab without audio is silent (play refused, AudioContext refused)", v.get("ok") and (v.get("out") or {}).get("value") != True
          and paused.get("out") is True and ctx.get("out") == "NotAllowedError", {"open": v, "paused": paused, "ctx": ctx})

    # 5. limits and the declaration.
    v = call(app_id, "relay.background.open('third', %s)" % json.dumps(SITE + "/audio"))
    check("5a. a third tab of one app: limit", not v.get("ok") and v.get("code") == "limit", v)
    open_app(other)
    v = call(other, "relay.background.open('player', %s, {capabilities: ['audio']})" % json.dumps(SITE + "/audio"))
    check("5b. audio without relay.json background: not_declared", not v.get("ok") and v.get("code") == "not_declared", v)
    apps("close", app=other)

    # 6. Stop from the notification closes the audio tab; the app hears closed/person.
    open_app(app_id)
    time.sleep(2)
    app_js(app_id, "window.__events = []; return 1")
    tapped = tap_notification_action("Stop")
    time.sleep(2)
    s = status(app_id, "player")
    events = app_js(app_id, "return window.__events.filter((e) => e.kind === 'closed').map((e) => e.name + ':' + e.reason)")
    check("6a. Stop in the notification closes the tab; the app hears closed/person", tapped and s is None and isinstance(events, list) and "player:person" in events,
          {"tapped": tapped, "status": s, "events": events})
    sess = session_state()
    check("6b. the media session is no longer playing", sess[1] not in ("PLAYING", "3"), sess)
    v = call(app_id, "relay.background.close()")
    check("6c. close() closes the rest", v.get("ok"), v)
    apps("close", app=app_id)
    d.screenshot(os.path.join(SHOTS, "03-after-stop.png"))
    # Relay's own process only (uiautomator's dump process can die on its own; it is not the app).
    crashes = [line for line in d.crashes() if "UiAutomation" not in line]
    check("no crash", not crashes, crashes)

    server.shutdown()
    passed = sum(1 for _, ok in results if ok)
    print("RESULT %d/%d passed" % (passed, len(results)))
    sys.exit(0 if passed == len(results) else 1)


if __name__ == "__main__":
    main()
