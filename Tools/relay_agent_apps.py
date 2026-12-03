"""Phase 4 (bot apps) mode of Tools/relay-agent-browser-smoke.py: `--apps` (docs/relay/AGENT-BROWSER.md §5 B4, §12),
a port of iOS tools/relay-agent-browser-smoke.py `apps_cases` plus Android's own cases. No model: the bot side is
the plugin's REST API as the bot (`POST /v1/apps` for bob in the DM, versions, data, rollback, rename, delete) and the
agent commands (contract v2); the device side is adb (the DEBUG_APPS / DEBUG_AGENT broadcast remotes, screencap) with
real touches (`adb shell input tap|swipe|text`) wherever a person acts: the Apps tab's tiles, the capsule, its menu,
the confirmations, the Browser tile and its address field.

Cases: create (201, id from the slug); push v1; app_report while closed; the tab badge (New) and the tile; app_open
(no prompt); click / console / eval (approval app) / screenshot on the app; the capsule's menu (real taps); a push
while open (reloaded within the wait, the localStorage count kept, push→report latency); data PUT → the page's
relay:data listener; rollback → a new version with the old files; rename → same id and storage; Reset Data (real taps:
⋯, Reset Data, the confirmation) → counts 0 (localStorage and IndexedDB); storage per app (two apps); persistence
across `am force-stop` + relaunch (IndexedDB); offline (`adb reverse --remove tcp:8065`, always restored): the tab says
so and the app opens from the cache; the Browser tile with a real tap (the address field focused, an address typed
with `adb shell input text`, it loads, the agent's snapshot on it, about:blank not in the history); delete (a real touch
and hold on the tile, Delete, the confirmation) → gone; a deleted id never given out again; the six tab labels.
"""
import base64, json, os, re, subprocess, time, uuid

PLUGIN = "/plugins/org.relaychat.browser"
APPS_ACTION = "org.relaychat.DEBUG_APPS"

COUNTER_HTML = """<!doctype html><html><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1, viewport-fit=cover"><title>Smoke counter</title>
<style>:root{color-scheme:light dark}body{font:18px system-ui,sans-serif;padding:70px 20px;text-align:center}
@media (prefers-color-scheme: dark){body{background:#111;color:#eee}}button{font-size:22px;padding:14px 28px}</style>
</head><body><h1 id="label">LABEL</h1><p>Count: <b id="count">0</b></p><p>Saved: <b id="idb">0</b></p>
<button id="plus">Add one</button><p id="data">no data</p><p id="scheme"></p><div style="height:2400px"></div><p>end</p>
<script src="app.js"></script></body></html>"""

# localStorage (the iOS case) and an IndexedDB counter (survives a force-stop: §4.0).
COUNTER_JS = """const show = () => { document.getElementById('count').textContent = localStorage.getItem('count') || '0'; };
const db = () => new Promise((resolve, reject) => { const q = indexedDB.open('smoke', 1); q.onupgradeneeded = () => q.result.createObjectStore('kv'); q.onsuccess = () => resolve(q.result); q.onerror = () => reject(q.error); });
window.idbGet = async () => { const d = await db(); return new Promise((resolve) => { const r = d.transaction('kv').objectStore('kv').get('count'); r.onsuccess = () => { d.close(); resolve(r.result || 0); }; r.onerror = () => { d.close(); resolve(-1); }; }); };
window.idbPut = async (n) => { const d = await db(); return new Promise((resolve) => { const t = d.transaction('kv', 'readwrite'); t.objectStore('kv').put(n, 'count'); t.oncomplete = () => { d.close(); resolve(n); }; t.onerror = () => { d.close(); resolve(-1); }; }); };
const showIdb = async () => { document.getElementById('idb').textContent = String(await idbGet()); };
document.getElementById('plus').addEventListener('click', async () => {
  localStorage.setItem('count', String((+localStorage.getItem('count') || 0) + 1)); show(); console.log('count', localStorage.getItem('count'));
  await idbPut((await idbGet()) + 1); showIdb();
});
const showData = async () => { const d = await relay.data('greeting'); if (d) document.getElementById('data').textContent = 'data: ' + d.value.text + ' (' + relay.age(d.updatedAt) + ')'; };
document.getElementById('scheme').textContent = matchMedia('(prefers-color-scheme: dark)').matches ? 'scheme: dark' : 'scheme: light';
relay.onData(showData); showData(); show(); showIdb(); console.log('counter ready');
"""


SW_JS = "self.addEventListener('fetch', () => {});"


def files(label):
    return {"index.html": base64.b64encode(COUNTER_HTML.replace("LABEL", label).encode()).decode(),
            "app.js": base64.b64encode(COUNTER_JS.encode()).decode(),
            "sw.js": base64.b64encode(SW_JS.encode()).decode()}


def visible(res):
    """The page's visible text in an observation (or the whole observation)."""
    obs = res.get("observation") or ""
    for line in obs.splitlines():
        if line.startswith("VISIBLE TEXT:"):
            return line
    return obs


def apps_remote(d, op, wait=30, **extras):
    """One DEBUG_APPS op; its answer {ok, op, error?, extra}."""
    rid = uuid.uuid4().hex[:10]
    cmd = ["am", "broadcast", "-a", APPS_ACTION, "-p", d_package(d), "--es", "op", op, "--es", "rid", rid]
    for key, value in extras.items():
        cmd += ["--es", key, "'%s'" % str(value).replace("'", "'\\''")]
    with d.lock:
        d.adb("shell", " ".join(cmd))
    end = time.time() + wait
    while time.time() < end:
        raw = d.adb("shell", "run-as %s cat files/relay-agent-%s.json" % (d_package(d), rid))
        if raw.startswith("{"):
            d.adb("shell", "run-as %s rm -f files/relay-agent-%s.json" % (d_package(d), rid))
            try:
                return json.loads(raw)
            except ValueError:
                return {"ok": False, "error": "bad answer: " + raw[:200]}
        time.sleep(0.25)
    return {"ok": False, "error": "no answer from DEBUG_APPS (op %s)" % op}


def d_package(d):
    return "org.relaychat.android.debug"


class Apps:
    """The apps side of a run: the plugin as the bot, the DEBUG_APPS remote, real taps."""

    def __init__(self, r):
        self.r, self.d, self.a = r, r.d, r.a

    def api(self, method, path, body=None):
        return self.r.http(method, PLUGIN + "/v1/apps" + path, body, timeout=60)

    def remote(self, op, wait=30, **extras):
        return apps_remote(self.d, op, wait, **extras)

    def state(self):
        return self.remote("state").get("extra") or {}

    def js(self, app_id, code, timeout="10000"):
        r = self.remote("js", app=app_id, code=code, timeout=timeout)
        extra = r.get("extra") or {}
        return extra.get("value") if r.get("ok") else {"__error": r.get("error")}

    def wait(self, predicate, seconds=10.0):
        end, st = time.time() + seconds, {}
        while time.time() < end:
            st = self.state()
            if predicate(st):
                return st
            time.sleep(0.3)
        return st

    def ui(self):
        return self.remote("ui").get("extra") or {}

    def tiles(self):
        return (self.remote("tiles").get("extra") or {}).get("tiles") or []

    def tile(self, item):
        return next((t for t in self.tiles() if t.get("item") == item), None)

    def tap_menu_item(self, text, seconds=4.0):
        """A real tap on the open menu's item `text` (the popup's TextViews with their rects)."""
        end = time.time() + seconds
        while time.time() < end:
            items = self.ui().get("menu") or []
            hit = next((i for i in items if i.get("text") == text), None)
            if hit:
                self.d.tap(hit["cx"], hit["cy"])
                return True
            time.sleep(0.3)
        return False

    def tap_confirm(self, seconds=4.0):
        """A real tap on the confirmation's action button."""
        end = time.time() + seconds
        while time.time() < end:
            conf = self.ui().get("confirm") or {}
            if conf.get("positive"):
                time.sleep(0.4)  # the dialog's appear animation
                conf = self.ui().get("confirm") or conf
                self.d.tap(conf["positive"]["cx"], conf["positive"]["cy"])
                return conf
            time.sleep(0.3)
        return None

    def create(self, slug, name, icon, color):
        return self.api("POST", "", {"user_id": self.a.user, "channel_id": self.a.channel, "slug": slug, "name": name, "icon": icon, "color": color})

    def push(self, app_id, label, message):
        return self.api("POST", f"/{app_id}/versions", {"files": files(label), "message": message})


def background(fn):
    """Runs fn on a thread; join() returns its value."""
    import threading
    box = {}
    thread = threading.Thread(target=lambda: box.setdefault("value", fn()), daemon=True)
    thread.start()

    class Handle:
        def alive(self):
            return thread.is_alive()

        def join(self, timeout=None):
            thread.join(timeout)
            return box.get("value") or {}
    return Handle()


def restore_reverse(d):
    d.adb("reverse", "tcp:8065", "tcp:8065")


def apps(r):
    """--apps: bot apps end to end through the plugin and the device, no model."""
    a, d = r.a, r.d
    x = Apps(r)
    t_all = time.time()
    latencies = {}
    created = []

    def cleanup():
        for app_id in created:
            x.api("DELETE", f"/{app_id}")

    st = x.state()
    if not st:
        r.check("the DEBUG_APPS remote answers", False, "no state")
        return r.finish("apps")
    r.check("the DEBUG_APPS remote answers (multi-profile: %s)" % st.get("multiProfile"), "apps" in st, st.get("profile"))

    # The tab bar: six tabs, Apps before Settings; labels at this width (375 dp).
    x.remote("tab")
    time.sleep(1.5)
    st = x.state()
    labels = sorted(st.get("tabLabels") or [], key=lambda l: l.get("x", 0))
    order = [l.get("label") for l in labels]
    r.check("six tabs, Apps before Settings (%s)" % " · ".join(order), order[:6] == ["Chats", "Threads", "Mentions", "Apps", "Settings", "Profile"], labels)
    r.check("no tab label is cut at 375 dp", labels and not any(l.get("truncated") for l in labels), [l for l in labels if l.get("truncated")])

    status, app = x.create("smoke-counter", "Smoke Counter", "🔢", "#ff9500")
    r.check("create an app (201, id from the slug)", status == 201 and app.get("id", "").startswith("smoke-counter"), {"status": status, "app": app})
    if status != 201:
        return r.finish("apps")
    app_id = app["id"]
    created.append(app_id)
    status, pushed = x.push(app_id, "Counter v1", "v1")
    r.check("push v1", status == 200 and pushed["version"]["id"] == "v1", pushed)
    res = r.step("app_report", {"app": app_id, "version": "v1", "wait_ms": 3000}, timeout=20)
    r.check("app_report while closed: not open, v1 cached on the device", res.get("ok") and res.get("open") is False and res.get("cached_version") == "v1", res)

    # The tab: badge New on the tile and the tab.
    st = x.wait(lambda s: any(t.get("id") == app_id and t.get("badge") == "New" for t in s.get("apps", [])), 8)
    tile = x.tile("app:" + app_id)
    r.check("the tile shows the app with its New badge", tile and tile.get("badge") == "New" and "Smoke Counter" in tile.get("label", ""), tile)
    r.check("the tab's badge counts New and Updated apps (≥ 1)", (st.get("tabBadge") or "0") not in ("", "0") and st.get("badgeCount", 0) >= 1,
            {"tabBadge": st.get("tabBadge"), "badgeCount": st.get("badgeCount")})
    r.shot("apps-01-tab-badge.png", "The Apps tab (light): the Browser tile first, “Smoke Counter” with its NEW badge; the tab's badge counts New/Updated apps", "tab")

    # app_open (no prompt) and the browser tools on the app.
    res = r.step("app_open", {"app": app_id}, timeout=40)
    st = x.state()
    agent = r.d.state()
    r.check("app_open shows v1 with no prompt (approval-free)", res.get("ok") and res.get("version") == "v1" and "Counter v1" in visible(res) and not agent.get("consentVisible"), {k: res.get(k) for k in ("ok", "error", "version", "outcome")})
    r.check("…on the main stack (top RelayAppScreen, the agent's top page is the app)", st.get("top") == "RelayAppScreen" and st.get("openApp") == app_id and st.get("topPage") == "app:" + app_id,
            {k: st.get(k) for k in ("top", "openApp", "topPage")})
    r.check("opening the app cleared its badge", not any(t.get("id") == app_id and t.get("badge") for t in st.get("apps", [])), [t for t in st.get("apps", []) if t.get("id") == app_id])
    scheme = x.js(app_id, "return [location.origin, matchMedia('(prefers-color-scheme: dark)').matches, document.referrer, window.isSecureContext]")
    r.check("the app's origin is https://<id>.relayapp.invalid (or <id>--<tag>), a secure context; prefers-color-scheme follows Relay (light)",
            isinstance(scheme, list) and re.match(r"^https://%s(--[a-z0-9]+)?\.relayapp\.invalid$" % re.escape(app_id), scheme[0] or "") and scheme[1] is (st.get("dark") is True) and scheme[3] is True,
            {"js": scheme, "relayDark": st.get("dark")})
    plus = r.smoke.find(res.get("observation"), "add one")
    res = r.step("click", {"index": plus})
    res = r.step("click", {"index": r.smoke.find(res.get("observation"), "add one")})
    r.check("the agent's click on the app's button: count 2", res.get("ok") and "Count: 2" in visible(res), visible(res)[:200])
    st = r.d.state()
    r.check("no bar over the app (the bot's own app)", not st.get("barView") and not st.get("bar"), st.get("barView"))
    res = r.step("console", {})
    r.check("console has the app's lines", res.get("ok") and any("count 2" in line for line in res.get("console", [])), res.get("console"))
    res = r.step("eval", {"code": "return localStorage.getItem('count')", "purpose": "read the counter", "app": app_id})
    st = r.d.state()
    r.check("eval on the own app runs without a sheet (approval app)", res.get("ok") and res.get("value") == "2" and res.get("approval") == "app" and not st.get("evalPromptVisible"),
            {k: res.get(k) for k in ("ok", "value", "approval", "error")})
    res = r.step("screenshot", {})
    r.check("screenshot of the app", res.get("ok") and res.get("image_saved"), res.get("error"))
    res = r.step("hand_over", {"reason": "type it yourself"})
    r.check("hand_over on the own app answers not_supported", res.get("error") == "not_supported", res.get("error"))
    r.shot("apps-02-app-screen.png", "The app screen: the app full screen with the capsule (⋯ | ✕) in the top-right corner", "app_open")

    # The capsule's menu (real tap on ⋯): title with version and data age; dismissed with Back.
    ui = x.ui()
    if ui.get("more"):
        d.tap(ui["more"]["cx"], ui["more"]["cy"])
        time.sleep(1.2)
    ui = x.ui()
    texts = [i.get("text") for i in ui.get("menu") or []]
    r.check("⋯ (a real tap) opens the menu: title (name · version), Ask <bot>, Reload, Reset Data, Delete App",
            any(t and t.startswith("Smoke Counter · v1") for t in texts) and "Reload" in texts and "Reset Data" in texts and "Delete App" in texts and any(t and t.startswith("Ask ") for t in texts), texts)
    r.shot("apps-03-capsule-menu.png", "The capsule's ⋯ menu: the app's name and version as its title, Ask <bot>, Reload, Reset Data, Delete App", "menu")
    d.adb("shell", "input keyevent KEYCODE_BACK")
    time.sleep(0.8)

    # A push while open: reloaded within the wait, the count kept.
    started = time.time()
    status, pushed = x.push(app_id, "Counter v2", "v2 label")
    pushed_at = time.time()
    res = r.step("app_report", {"app": app_id, "version": "v2", "wait_ms": 3000}, timeout=20)
    seconds = time.time() - started
    latencies["push_to_report_s"] = round(seconds, 3)
    latencies["push_http_s"] = round(pushed_at - started, 3)
    latencies["update_to_loaded_ms"] = res.get("update_to_loaded_ms")
    latencies["load_ms"] = res.get("load_ms")
    r.check(f"push v2 while open: reloaded v2 in {seconds:.2f}s (push to report), no errors", res.get("ok") and res.get("reloaded") and res.get("version") == "v2" and not res.get("errors") and seconds < 3.0,
            {k: res.get(k) for k in ("ok", "reloaded", "version", "errors", "load_ms", "update_to_loaded_ms", "error")})
    r.check(f"push → report within 0.5 s (spec exit; iOS 0.19–0.20 s): {seconds:.3f} s", seconds <= 0.5, latencies)
    log = (x.state().get("log") or [])[-12:]
    latencies["sync_log"] = log
    res = r.step("snapshot", {})
    r.check("v2 shows, the count (localStorage) is kept", "Counter v2" in visible(res) and "Count: 2" in visible(res), visible(res)[:200])
    r.shot("apps-04-live-reload.png", "A push while open: the app reloaded on v2 (the label) and kept its count (localStorage) — %.2f s push → report" % seconds, "push")

    status, _ = x.api("PUT", f"/{app_id}/data/greeting", {"text": "hello from the bot"})
    time.sleep(1.5)
    shown = x.js(app_id, "return document.getElementById('data').textContent")
    r.check("data put reaches the open page (its relay:data listener shows it)", status == 200 and isinstance(shown, str) and "hello from the bot" in shown, shown)
    res = r.step("snapshot", {})
    r.check("…and the agent's snapshot sees it", "hello from the bot" in visible(res), visible(res)[:200])

    status, rolled = x.api("POST", f"/{app_id}/rollback", {"version": "v1"})
    res = r.step("app_report", {"app": app_id, "version": "v3", "wait_ms": 3000}, timeout=20)
    res2 = r.step("snapshot", {})
    r.check("rollback to v1 makes v3 with v1's files (reloaded, count kept)", status == 200 and rolled["version"]["id"] == "v3" and rolled["version"]["from"] == "v1"
            and res.get("reloaded") and "Counter v1" in visible(res2) and "Count: 2" in visible(res2), {"rolled": rolled.get("version"), "report": {k: res.get(k) for k in ("reloaded", "version")}})
    origin_before = x.js(app_id, "return location.origin")
    status, renamed = x.api("PATCH", f"/{app_id}", {"name": "Renamed Counter", "icon": "🧮"})
    time.sleep(1.0)
    res = r.step("eval", {"code": "return [location.origin, localStorage.getItem('count')]", "purpose": "origin and count after rename", "app": app_id})
    r.check("rename keeps the id (origin) and the data", status == 200 and renamed["id"] == app_id and renamed["name"] == "Renamed Counter"
            and res.get("value") == [origin_before, "2"], {"value": res.get("value"), "origin_before": origin_before})
    idb_before = x.js(app_id, "return await idbGet()")

    # The bridge and the router (the page's own view, through the apps remote's js).
    info = x.js(app_id, "const r = await fetch('/__relay/info.json'); return [await r.json(), r.headers.get('Referrer-Policy'), r.headers.get('Cache-Control')]")
    r.check("/__relay/info.json names the app and the version shown; responses are no-store and Referrer-Policy no-referrer",
            isinstance(info, list) and info[0].get("app") == app_id and info[0].get("version") == "v3" and info[1] == "no-referrer" and info[2] == "no-store", info)
    # Phases 5 and 6 replaced the not_supported stubs: the native channel answers each helper (refusals that need no
    # network here; Tools/relay_agent_native.py covers them in full).
    stub = x.js(app_id, "const out = []; for (const f of [() => relay.fetch('ftp://example.com/'), () => relay.browse('ftp://example.com/', () => 1), () => relay.agent.tell('')]) { try { await f(); out.push('resolved'); } catch (e) { out.push(e.name + ':' + e.code); } } return out")
    r.check("relay.fetch / relay.browse / relay.agent answer over the native channel (their own refusals: invalid_url, invalid_url, bad_args)",
            stub == ["TypeError:invalid_url", "RelayBrowseError:invalid_url", "RelayAgentError:bad_args"], stub)
    sw = x.js(app_id, "try { await navigator.serviceWorker.register('/sw.js'); return 'registered'; } catch (e) { return 'refused: ' + e.name; }")
    st = x.state()
    r.check("a service worker cannot register (the apps profile's worker client answers 404)", isinstance(sw, str) and sw.startswith("refused") and st.get("blockedWorkers", 0) >= 1,
            {"register": sw, "blockedWorkers": st.get("blockedWorkers")})
    # Scroll restore across a reload (the menu's Reload, real taps).
    x.js(app_id, "window.scrollTo(0, 900); return window.scrollY")
    ui = x.ui()
    d.tap(ui["more"]["cx"], ui["more"]["cy"])
    time.sleep(1.2)
    reloaded = x.tap_menu_item("Reload")
    time.sleep(2.5)
    y = x.js(app_id, "await new Promise((r) => setTimeout(r, 200)); return [window.scrollY, performance.getEntriesByType('navigation')[0].type]")
    r.check("Reload (⋯, a real tap) keeps the scroll position (session storage)", reloaded and isinstance(y, list) and y[1] == "reload" and abs(y[0] - 900) < 5, y)
    x.js(app_id, "window.scrollTo(0, 0); return 0")
    # Navigation: another app's origin is refused; a website opens in Relay's browser, the app stays.
    x.js(app_id, "location.href = 'https://smoke-other.relayapp.invalid/'; return 1")
    time.sleep(1.0)
    still = x.js(app_id, "return location.host")
    lines = r.step("console", {}, quiet=True).get("console") or []
    r.check("a navigation to another app is refused (the page stays; the console says so)", isinstance(still, str) and still.startswith(app_id) and any("another app refused" in l for l in lines), {"host": still, "console": lines[-3:]})
    x.js(app_id, "location.href = 'http://127.0.0.1:8893/article.html'; return 1")
    time.sleep(3.0)
    st = x.state()
    url = r.d.js("return location.href")
    r.check("a link to a website opens in Relay's browser over the app", st.get("top") == "BrowserScreen" and isinstance(url, str) and "article.html" in url, {"top": st.get("top"), "url": url})
    r.shot("apps-04b-link-in-browser.png", "A link from the app to a website opens in Relay's browser over the app", "link")
    r.d.remote("close-browser")
    time.sleep(1.5)
    st = x.state()
    r.check("…closing the browser shows the app again", st.get("top") == "RelayAppScreen" and st.get("openApp") == app_id, {k: st.get(k) for k in ("top", "openApp")})

    # Reset Data with real taps: ⋯, Reset Data, the confirmation.
    ui = x.ui()
    d.tap(ui["more"]["cx"], ui["more"]["cy"])
    time.sleep(1.2)
    tapped = x.tap_menu_item("Reset Data")
    time.sleep(0.8)
    conf = x.tap_confirm()
    r.check("Reset Data: ⋯ → Reset Data → the confirmation (“Reset Renamed Counter?”), all real taps",
            tapped and conf and any("Reset Renamed Counter?" in (t.get("text") or "") for t in conf.get("texts", [])), conf and [t.get("text") for t in conf.get("texts", [])])
    time.sleep(2.5)
    counts = x.js(app_id, "return [localStorage.getItem('count'), await idbGet(), document.getElementById('count').textContent]")
    r.check("Reset Data clears the app's storage: localStorage and IndexedDB (counts 0; IndexedDB was %s)" % idb_before,
            isinstance(counts, list) and counts[0] is None and counts[1] == 0 and counts[2] == "0", counts)
    r.shot("apps-05-reset.png", "After Reset Data (real taps on ⋯, Reset Data, the confirmation): count 0, saved 0", "reset")

    # Storage per app: a second app starts empty and does not touch the first.
    status, other = x.create("smoke-other", "Smoke Other", "🧪", "#5856d6")
    other_id = other.get("id")
    if other_id:
        created.append(other_id)
    x.push(other_id, "Other v1", "v1")
    # Count 3 in the first app (agent clicks), then open the second.
    for _ in range(3):
        res = r.step("click", {"index": r.smoke.find(r.step("snapshot", {}, quiet=True).get("observation"), "add one")}, quiet=True)
    first = x.js(app_id, "return [localStorage.getItem('count'), await idbGet()]")
    res = r.step("app_open", {"app": other_id}, timeout=40)
    second = x.js(other_id, "return [localStorage.getItem('count'), await idbGet(), location.origin]")
    res = r.step("click", {"index": r.smoke.find(res.get("observation"), "add one")})
    second2 = x.js(other_id, "return [localStorage.getItem('count'), await idbGet()]")
    broken = {"index.html": base64.b64encode(b"<!doctype html><meta charset=utf-8><title>Broken</title><h1>Broken</h1><script src='missing.js'></script>"
                                             b"<script>Promise.reject(new Error('nobody waits')); undefinedThing();</script>").decode()}
    status, _ = x.api("POST", f"/{other_id}/versions", {"files": broken, "message": "broken"})
    res = r.step("app_report", {"app": other_id, "version": "v2", "wait_ms": 3000}, timeout=20)
    errs = res.get("errors") or []
    r.check("a load report carries the page's errors: a failed load, an uncaught error, an unhandled rejection",
            res.get("reloaded") and any("failed to load /missing.js" in e for e in errs) and any(e.startswith("uncaught:") and "undefinedThing" in e for e in errs)
            and any(e.startswith("unhandledrejection:") and "nobody waits" in e for e in errs), errs)
    x.remote("close", app=other_id)
    time.sleep(1.0)
    first2 = x.js(app_id, "return [localStorage.getItem('count'), await idbGet()]")
    r.check("storage is per app: a second app starts empty, its writes do not reach the first",
            first == ["3", 3] and second[:2] == [None, 0] and second2 == ["1", 1] and first2 == ["3", 3],
            {"first": first, "second": second, "second_after": second2, "first_after": first2})

    # Persistence across a force-stop (IndexedDB; §4.0: localStorage of the last 1-2 s can be lost).
    time.sleep(1.5)
    d.force_stop()
    time.sleep(1.0)
    d.launch()
    time.sleep(7.0)
    x.remote("open", app=app_id, load_ms="10000")
    time.sleep(1.0)
    after = x.js(app_id, "return [localStorage.getItem('count'), await idbGet()]")
    r.check("persistence across am force-stop + relaunch: IndexedDB count 3 (localStorage %s)" % (after[0] if isinstance(after, list) else after),
            isinstance(after, list) and after[1] == 3, after)
    x.remote("close")
    time.sleep(1.0)

    # Offline: the plugin cannot be reached (adb reverse removed, always restored).
    x.remote("tab")
    time.sleep(1.0)
    try:
        # Removing the reverse leaves an open connection working: the app starts again without one (a relaunch
        # offline), so its launch pull and every later one fail.
        d.adb("reverse", "--remove", "tcp:8065")
        d.force_stop()
        time.sleep(1.0)
        d.launch()
        time.sleep(6.0)
        x.remote("tab")
        time.sleep(1.0)
        pulled = x.remote("pull", wait=40)
        time.sleep(0.8)
        st = x.state()
        r.check("offline: the pull fails and the tab says “Offline · apps open from this device”", not pulled.get("ok") and st.get("offline") and st.get("offlineShown"),
                {"pull": pulled.get("ok"), "offline": st.get("offline"), "shown": st.get("offlineShown")})
        r.shot("apps-06-offline.png", "Offline (the server unreachable): the tab says “Offline · apps open from this device”", "offline")
        opened = x.remote("open", app=app_id, load_ms="10000")
        rep = (opened.get("extra") or {}).get("report") or {}
        text = x.js(app_id, "return document.getElementById('label').textContent + ' / ' + document.getElementById('count').textContent")
        r.check("offline: the app opens from the cache (v3 loads, its storage there)", rep.get("reloaded") and rep.get("version") == "v3" and isinstance(text, str) and text.endswith("/ 3"),
                {"report": {k: rep.get(k) for k in ("reloaded", "version")}, "text": text})
        r.shot("apps-07-offline-open.png", "Offline: the app opens from the device's cache", "offline")
        x.remote("close")
    finally:
        restore_reverse(d)
    time.sleep(1.0)
    pulled = None
    for _ in range(20):
        pulled = x.remote("pull", wait=40)
        if pulled.get("ok"):
            break
        time.sleep(1.5)
    # The WebSocket comes back on its own schedule after the relaunch: commands need it (and bob online at the plugin).
    live, status = "", ""
    end = time.time() + 90
    while time.time() < end:
        live = (r.d.remote("live").get("extra") or {}).get("live", "")
        _, st_ = r.http("GET", f"/api/v4/users/{a.user}/status")
        status = st_.get("status", "")
        if "online=true" in live and status == "online":
            break
        time.sleep(1.0)
    r.check("…the WebSocket is back and the person online at the server", "online=true" in live and status == "online", {"live": live, "status": status})
    reverse = d.adb("reverse", "--list")
    r.check("back online: adb reverse tcp:8065 restored, the pull succeeds, the status goes", "tcp:8065" in reverse and pulled.get("ok") and not x.state().get("offlineShown"), reverse.strip())

    # The Browser tile with a real tap.
    x.remote("tab")
    time.sleep(1.2)
    tile = x.tile("browser")
    first_tile = (x.tiles() or [{}])[0].get("item")
    r.check("the Browser tile is the first tile of the grid", first_tile == "browser", first_tile)
    if tile:
        d.tap(tile["frame"]["cx"], tile["frame"]["cy"])
    time.sleep(2.5)
    st = x.state()
    r.check("the Browser tile (a real tap) opens Relay's browser on a blank page with the address field focused",
            st.get("top") == "BrowserScreen" and st.get("addressFocused"), {k: st.get(k) for k in ("top", "addressFocused")})
    r.shot("apps-08-browser-tile.png", "The Browser tile: Relay's browser on a blank page, the address field focused with Telegram's lists (Recently Visited, Bookmarks)", "browser-tile")
    d.adb("shell", "input text '127.0.0.1:8893/index.html'")
    time.sleep(0.5)
    d.adb("shell", "input keyevent KEYCODE_ENTER")
    time.sleep(4.0)
    url = r.d.js("return location.href")
    r.check("an address typed into it (adb shell input text) loads", isinstance(url, str) and "8893/index.html" in url, url)
    r.shot("apps-09-browser-tile-loaded.png", "The typed address loaded in Relay's browser", "browser-tile")
    pending = background(lambda: r.step("snapshot", {}, timeout=60))
    end = time.time() + 30
    while time.time() < end and pending.alive():
        s2 = r.d.state()
        if s2.get("consentVisible"):
            r.d.remote("allow")
        time.sleep(0.5)
    pending_res = pending.join(60)
    if getattr(r.a, "offscreen", False):
        # Offscreen (AGENT-OFFSCREEN.md §4.1 rule 5): the person's own browser is never the bot's; with no page of its
        # own the bot gets no_browser naming the person's live address (it can open it, or read it with page_text).
        said = " ".join(str(pending_res.get(k) or "") for k in ("detail", "outcome", "error"))
        r.check("offscreen: the agent's snapshot does not act on the person's tile browser: no_browser naming its address",
                pending_res.get("error") == "no_browser" and "8893/index.html" in said, said[:300])
        r.d.remote("close-browser")  # the person closes their browser
        time.sleep(1.5)
    else:
        r.check("the agent's snapshot works on the tile's browser", pending_res.get("ok") and "8893" in (pending_res.get("url") or ""), {k: pending_res.get(k) for k in ("ok", "url", "error")})
    st = x.state()
    r.check("about:blank is not in the browser's history (Recently Visited)", not st.get("historyHasBlank"), st.get("historyHasBlank"))
    r.step("close", {})
    time.sleep(1.5)

    # Delete with a real touch and hold on the tile: Delete, the confirmation.
    x.remote("tab")
    time.sleep(1.2)
    tile = x.tile("app:" + app_id)
    if tile:
        d.long_press(tile["frame"]["cx"], tile["frame"]["cy"], 900)
        time.sleep(1.2)
    ui = x.ui()
    texts = [i.get("text") for i in ui.get("menu") or []]
    r.check("touch and hold on the tile: “Renamed Counter · by <bot> · v3”, Ask <bot>, Reset Data, Delete",
            any(t and t.startswith("Renamed Counter · by ") for t in texts) and "Delete" in texts and "Reset Data" in texts, texts)
    r.shot("apps-10-tile-menu.png", "Touch and hold on a tile: the menu with “by <bot>” in its title, Ask <bot>, Reset Data, Delete", "menu")
    tapped = x.tap_menu_item("Delete")
    time.sleep(0.8)
    conf = x.tap_confirm()
    time.sleep(2.5)
    status, listed = x.api("GET", f"?user_id={a.user}")
    st = x.state()
    r.check("delete (real taps: Delete, the confirmation) removes it from the list, here and on the server", tapped and conf and status == 200
            and all(y["id"] != app_id for y in listed.get("apps", [])) and all(y.get("id") != app_id for y in st.get("apps", [])),
            {"tapped": tapped, "server": [y["id"] for y in listed.get("apps", [])], "device": [y.get("id") for y in st.get("apps", [])]})
    status, again = x.create(app_id, "Again", "🔁", "#34c759")
    r.check("a deleted app's id is never given out again", status == 201 and again.get("id") != app_id, again.get("id"))
    if again.get("id"):
        created.append(again["id"])
    cleanup()
    time.sleep(1.0)
    x.remote("pull")

    # Dark: the tab and an app follow Relay's theme.
    d.adb("shell", "am broadcast -a org.relaychat.DEBUG_TABS -p org.relaychat.android.debug --es op theme --es dark 1")
    time.sleep(2.0)
    status, dark_app = x.create("smoke-dark", "Dark Check", "🌙", "#1c1c1e")
    dark_id = dark_app.get("id")
    x.push(dark_id, "Dark v1", "v1")
    time.sleep(1.5)
    x.remote("tab")
    time.sleep(1.5)
    r.shot("apps-11-tab-dark.png", "The Apps tab in Relay's dark theme", "tab")
    x.remote("open", app=dark_id, load_ms="10000")
    time.sleep(1.0)
    dark = x.js(dark_id, "return matchMedia('(prefers-color-scheme: dark)').matches")
    r.check("in Relay's dark theme the app sees prefers-color-scheme: dark", dark is True, dark)
    r.shot("apps-12-app-dark.png", "An app in Relay's dark theme (prefers-color-scheme: dark), the capsule dark", "app")
    x.remote("close")
    x.api("DELETE", f"/{dark_id}")
    d.adb("shell", "am broadcast -a org.relaychat.DEBUG_TABS -p org.relaychat.android.debug --es op theme --es dark 0")
    time.sleep(2.0)
    x.remote("pull")
    x.remote("tab")
    time.sleep(1.0)
    r.shot("apps-13-tab-light.png", "The Apps tab in Relay's light theme", "tab")

    latencies["total_s"] = round(time.time() - t_all, 1)
    json.dump(latencies, open(os.path.join(a.shots, "apps-latency.json"), "w"), indent=1, ensure_ascii=False)
    print("latencies:", json.dumps(latencies)[:600])
    return r.finish("apps")
