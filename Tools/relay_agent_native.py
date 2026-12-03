"""Phases 5 and 6 of Tools/relay-agent-browser-smoke.py (docs/relay/AGENT-BROWSER.md §5 B5, B6, §13):

`--native-helpers` (port of iOS tools/relay-agent-browser-smoke.py `native_cases`, no model): the Browser tile (a real
tap, an address typed with `adb shell input text`, the agent's snapshot on it); relay.fetch signed out (401; plain
fetch fails without CORS), a sign-in in Relay's browser with real taps and typing on session-server.py's form, then
relay.fetch 200 with the counter cookie written back; bodies (JSON, form, multipart + a header, PUT), redirects
follow / manual / error, errors (bad scheme, unknown host), abort, HEAD, the browser's user agent; relay.browse of a
page built by JavaScript in both worlds (Android: both run in the page world and say so, §4.1), args, waitFor selector
and function, a thrown error, wait_timeout, keep + close, the hidden page's frame rate (session-server.py /throttle);
a page that needs a sign-in: interactive false → needs_person [login], shown with the bar → a real sign-in + a real
tap on Done → the value, Stop (a real tap) → cancelled; the real internet (github.com/users/wowlocal/contributions
parsed and compared with the Mac's own fetch, api.github.com JSON); 8 MB binary (SHA-256), 3 MB JSON, a PNG drawn
from a Blob, a 2 MB browse value; no hidden pages left.

`--agent` (port of iOS `agent_cases`, the relaybrowser profile's live Hermes worker): status online; tools() (MCP +
read-only built-ins, nothing else); tools(name) schema; call get_me (in the relaybrowser profile's scope) and
search_repositories (the count against `gh` on the Mac); web_search; refusals (terminal, client_browser_open,
unknown); ask with a JSON schema over relay.fetch data (grounded); ask … into (relay:data; written while the app is
closed); maxAge from the cache; a tell while the device is offline (kept in the outbox, sent when back), three in a
burst → one injected turn (state.db, read-only); a tell held in the outbox (agent-hold) across `am force-stop` +
relaunch, delivered after it; presence: a REST wake settles at launch; Hermes's own wake (a browser command while Relay
is force-stopped → client_unavailable + wake_registered; relaunch → settled → the injected wake turn); §8.1: Relay in
the background + a WebSocket reconnect posts no presence (the wake stays waiting, PresencePolicy counts a skip, no
wake turn) and coming to the front does. The `app_worker: false` case is NOT run here (it edits the Hermes profile:
the lead runs it in a quiet window).
"""
import base64, hashlib, json, os, re, subprocess, sqlite3, threading, time, urllib.request, uuid

PLUGIN = "/plugins/org.relaychat.browser"
SITE = "http://127.0.0.1:8894"
PACKAGE = "org.relaychat.android.debug"

NATIVE_HTML = """<!doctype html><html><head><meta charset="utf-8">
<meta name="viewport" content="width=device-width, initial-scale=1, viewport-fit=cover"><title>Native Helpers</title>
<style>
:root{color-scheme:light dark;--bg:#f2f2f7;--card:#fff;--ink:#111;--dim:#6b6b70;--ok:#1f9d55;--bad:#d64545}
@media (prefers-color-scheme:dark){:root{--bg:#000;--card:#1c1c1e;--ink:#f2f2f7;--dim:#98989f}}
body{margin:0;background:var(--bg);color:var(--ink);font:15px system-ui,sans-serif;padding:calc(env(safe-area-inset-top) + 8px) 14px 40px}
h1{font-size:22px;margin:8px 110px 12px 2px}
.card{background:var(--card);border-radius:14px;padding:12px 14px;margin:0 0 10px}
.card h3{margin:0 0 6px;font-size:15px;display:flex;gap:8px;align-items:center}
.dot{width:9px;height:9px;border-radius:5px;background:var(--ok);flex:none}.bad .dot{background:var(--bad)}
.big{font-size:34px;font-weight:700;margin:4px 0}
pre{margin:0;white-space:pre-wrap;word-break:break-word;font:12px ui-monospace,monospace;color:var(--dim);max-height:220px;overflow:auto}
img{width:64px;height:64px;border-radius:8px;image-rendering:pixelated}
</style></head><body><h1>Native Helpers</h1><div id="log"></div>
<script>
window.render = (title, data, ok = true, big) => {
  const card = document.createElement('div');
  card.className = 'card' + (ok ? '' : ' bad');
  const h = document.createElement('h3'); h.innerHTML = '<span class="dot"></span>'; h.append(title); card.append(h);
  if (big !== undefined) { const b = document.createElement('div'); b.className = 'big'; b.textContent = big; card.append(b); }
  if (data instanceof Node) card.append(data);
  else if (data !== undefined) { const p = document.createElement('pre'); p.textContent = typeof data === 'string' ? data : JSON.stringify(data, null, 1); card.append(p); }
  document.getElementById('log').prepend(card);
  return card;
};
window.clearLog = () => { document.getElementById('log').innerHTML = ''; };
console.log('native helpers app', typeof relay.fetch, typeof relay.browse);
</script></body></html>"""

AGENT_HTML = NATIVE_HTML.replace("<title>Native Helpers</title>", "<title>Agent Bridge</title>").replace(
    "<h1>Native Helpers</h1>", "<h1>Agent Bridge</h1>").replace(
    "console.log('native helpers app', typeof relay.fetch, typeof relay.browse);",
    "window.dataEvents = []; relay.onData((d) => { window.dataEvents.push(d); render('relay:data', d.keys.join(', ')); });\n"
    "console.log('agent bridge app', typeof relay.agent, typeof RelayAgentError);")


def background(fn):
    """Runs fn on a thread; join() returns its value."""
    box = {}
    thread = threading.Thread(target=lambda: box.setdefault("value", fn()), daemon=True)
    thread.start()

    class Handle:
        def alive(self):
            return thread.is_alive()

        def join(self, timeout=None):
            thread.join(timeout)
            return box.get("value")
    return Handle()


def apps_mod():
    import importlib.util
    spec = importlib.util.spec_from_file_location("relay_agent_apps", os.path.join(os.path.dirname(os.path.abspath(__file__)), "relay_agent_apps.py"))
    m = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(m)
    return m


def plugin_version():
    try:
        out = subprocess.run(["docker", "exec", "mmdev-mattermost-1", "/mattermost/bin/mmctl", "--local", "plugin", "list"],
                             capture_output=True, text=True, timeout=30).stdout
        m = re.search(r"org\.relaychat\.browser: [^,]*, Version: ([\w.\-]+)", out)
        return m.group(1) if m else "unknown"
    except Exception as e:
        return "unknown (%s)" % e


class Helpers:
    """The app side shared by both modes: the plugin as the bot, the DEBUG_APPS remote, the open app's js."""

    def __init__(self, r, name, slug, icon, color, html):
        self.r, self.d, self.a = r, r.d, r.a
        self.apps = apps_mod()
        self.name, self.slug, self.icon, self.color, self.html = name, slug, icon, color, html
        self.app_id = None
        self.times = {}

    def remote(self, op, wait=30, **extras):
        return self.apps.apps_remote(self.d, op, wait, **extras)

    def state(self):
        return self.remote("state").get("extra") or {}

    def api(self, method, path, body=None, timeout=60):
        return self.r.http(method, PLUGIN + path, body, timeout=timeout)

    def ensure_app(self):
        status, listed = self.api("GET", "/v1/apps?user_id=" + self.a.user)
        app = next((x for x in listed.get("apps", []) if x.get("name") == self.name), None)
        if not app:
            status, app = self.api("POST", "/v1/apps", {"user_id": self.a.user, "channel_id": self.a.channel, "slug": self.slug,
                                                        "name": self.name, "icon": self.icon, "color": self.color})
        self.app_id = app["id"]
        status, pushed = self.api("POST", f"/v1/apps/{self.app_id}/versions",
                                  {"files": {"index.html": base64.b64encode(self.html.encode()).decode()}, "message": self.slug + " smoke"})
        self.r.check("push the " + self.name + " app (" + self.app_id + ")", status == 200, pushed.get("version") if isinstance(pushed, dict) else pushed)
        return self.app_id

    def open(self, seconds=40):
        r = self.remote("open", wait=seconds, app=self.app_id)
        time.sleep(0.8)
        return r

    def close(self):
        return self.remote("close", app=self.app_id)

    def js(self, code, timeout_s=120):
        """The body of an async function in the open app's page world: its value, or {'__error': …}."""
        t0 = time.time()
        r = self.remote("js", wait=timeout_s + 15, app=self.app_id, code=code, timeout=str(timeout_s * 1000))
        self.times.setdefault("js", []).append(round(time.time() - t0, 2))
        if not r.get("ok"):
            return {"__error": r.get("error")}
        return (r.get("extra") or {}).get("value")


def last_login():
    try:
        return json.loads(urllib.request.urlopen(SITE + "/__last_login", timeout=5).read())
    except Exception:
        return {}


def browser_rects(d, selectors):
    """Screen px centres of elements of the shown browser's page (the WebView's place + CSS px × devicePixelRatio)."""
    rect = d.remote("screen-rect").get("extra") or {}
    code = ("const out = {dpr: devicePixelRatio, ih: innerHeight}; for (const s of " + json.dumps(selectors) + ") {"
            " const e = document.querySelector(s); if (!e) continue; e.scrollIntoView({block: 'center'}); }"
            " for (const s of " + json.dumps(selectors) + ") { const e = document.querySelector(s); if (!e) continue;"
            " const b = e.getBoundingClientRect(); out[s] = [b.left + b.width / 2, b.top + b.height / 2]; } return out")
    v = d.js(code)
    if not isinstance(v, dict) or not rect:
        return None
    out = {"_ih": v.get("ih"), "_dpr": v.get("dpr")}
    for s in selectors:
        if s in v:
            out[s] = (int(rect["x"] + v[s][0] * v["dpr"]), int(rect["y"] + v[s][1] * v["dpr"]), v[s][1] < v["ih"])
    return out


def login_in_browser(r, attempts_log, bar=None, typed=None):
    """session-server.py's sign-in form in Relay's browser (the page on top), with real taps and typing: the password
    field, `input text relay`, then a tap on Sign in (or the keyboard's Enter when the button is hidden by the keyboard
    or under `bar()`'s rect, the person page's bar). The field is emptied first (a retry). The site says how each attempt
    went (/__last_login); at most three. Returns the attempts used (0: none signed in)."""
    d = r.d
    for attempt in range(1, 4):
        seq = last_login().get("seq", 0)
        d.js("const p = document.querySelector('#password'); if (p) p.value = ''; return 1")
        rects = browser_rects(d, ["#password", "#signin"])
        if not rects or "#password" not in rects:
            time.sleep(1.0)
            continue
        x, y, _ = rects["#password"]
        d.tap(x, y)
        time.sleep(1.0)
        d.adb("shell", "input text relay")
        time.sleep(0.8)
        if typed and attempt == 1:
            typed()
        rects = browser_rects(d, ["#signin"]) or {}
        b = bar() if bar else None
        go = rects.get("#signin")
        hidden = not go or not go[2] or (b and b.get("y", 10 ** 6) - 10 <= go[1])
        if not hidden:
            d.tap(go[0], go[1])
            how = "tap"
        else:
            d.adb("shell", "input keyevent KEYCODE_ENTER")
            how = "enter"
        outcome = {}
        for _ in range(24):
            time.sleep(0.25)
            outcome = last_login()
            if outcome.get("seq", 0) > seq:
                break
        time.sleep(1.5)
        if outcome.get("seq", 0) > seq and outcome.get("ok"):
            attempts_log.append({"attempt": attempt, "submit": how})
            return attempt
        print("  sign-in attempt %d (%s): %s" % (attempt, how, "wrong password (%d characters)" % outcome.get("password_length", 0)
                                                 if outcome.get("seq", 0) > seq else "the form was not sent"))
    attempts_log.append({"attempt": 0})
    return 0


def browse_tile_and_type(r, h, address):
    """The Apps tab, a real tap on the Browser tile, the address typed with `adb shell input text` and Enter."""
    d = r.d
    x = h.apps.Apps(r)
    x.remote("tab")
    time.sleep(1.2)
    tile = x.tile("browser")
    if tile:
        d.tap(tile["frame"]["cx"], tile["frame"]["cy"])
    time.sleep(2.5)
    st = h.state()
    d.adb("shell", "input text '%s'" % address)
    time.sleep(0.5)
    d.adb("shell", "input keyevent KEYCODE_ENTER")
    return tile, st


def ensure_site(r):
    try:
        urllib.request.urlopen(SITE + "/__last_login", timeout=3).read()
        return None
    except Exception:
        script = os.path.expanduser("~/Developer/relay-calls-integration/ios-device/tools/relay-agent-browser-testpage/session-server.py")
        proc = subprocess.Popen(["python3", script, "--port", "8894"], stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
        time.sleep(1.0)
        print("started", script)
        return proc


def native_helpers(r):
    a, d = r.a, r.d
    h = Helpers(r, "Native Helpers", "native-helpers", "🔌", "#34c759", NATIVE_HTML)
    server = ensure_site(r)
    pv = plugin_version()
    print("plugin org.relaychat.browser", pv)
    r.check("server plugin version recorded: " + pv, True)
    sign_ins = []
    measured = {}
    app_id = h.ensure_app()
    d.remote("close-browser")

    # 1. The Browser tile: a real tap, github.com typed, the agent's snapshot on it.
    tile, st = browse_tile_and_type(r, h, "github.com")
    r.check("the Browser tile (a real tap) opens Relay's browser with the address field focused",
            tile is not None and st.get("top") == "BrowserScreen" and st.get("addressFocused"), {k: st.get(k) for k in ("top", "addressFocused")})
    time.sleep(6.0)
    r.shot("native-01-browser-tile-github.png", "The Browser tile (real tap), github.com typed with adb input text + Enter: loaded in Relay's browser", "browser-tile")
    browser_ua = d.js("return navigator.userAgent")
    pending = background(lambda: r.step("snapshot", {}, timeout=60))
    end = time.time() + 30
    while time.time() < end and pending.alive():
        if d.state().get("consentVisible"):
            d.remote("allow")
        time.sleep(0.5)
    res = pending.join(60) or {}
    if getattr(r.a, "offscreen", False):
        # Offscreen (AGENT-OFFSCREEN.md §4.1 rule 5): the person's own browser is never the bot's: no_browser, naming
        # the person's live address; the person closes their browser.
        said = " ".join(str(res.get(k) or "") for k in ("detail", "outcome", "error"))
        r.check("offscreen: the agent's snapshot does not act on the person's tile browser (github.com): no_browser naming its address",
                res.get("error") == "no_browser" and "github.com" in said, said[:300])
        r.shot("native-02-browser-tile-agent.png", "Offscreen: the bot's snapshot left the person's own browser alone (no_browser)", "browser-tile")
        d.remote("close-browser")
        time.sleep(1.5)
    else:
        r.check("the agent's snapshot works on the tile's browser (github.com)", res.get("ok") and "github.com" in (res.get("url") or ""), {k: res.get(k) for k in ("ok", "url", "error")})
        r.shot("native-02-browser-tile-agent.png", "The bot's snapshot on the tile's browser: the agent bar on it as on any browser", "browser-tile")
        r.step("close", {})
        time.sleep(1.0)

    # 2. Signed out, then a sign-in in Relay's browser, then relay.fetch.
    res = h.open()
    r.check("open the app", res.get("ok"), res.get("error"))
    v = h.js("clearLog(); const out = await relay.fetch('" + SITE + "/logout'); const r = await relay.fetch('" + SITE + "/api/me');"
             " let plain; try { plain = 'status ' + (await fetch('" + SITE + "/api/me')).status } catch (e) { plain = e.name + ': ' + e.message }"
             " const body = await r.json(); render('Before sign-in: relay.fetch /api/me', {status: r.status, body, plainFetch: plain}, false, r.status + ' ' + body.error);"
             " return {logout: out.status, status: r.status, body, plain, isResponse: r instanceof Response}")
    r.check("signed out: relay.fetch gets 401 from the no-CORS JSON (a real Response); plain fetch fails (CORS)",
            isinstance(v, dict) and v.get("status") == 401 and v.get("isResponse") and "Failed to fetch" in (v.get("plain") or ""), v)
    r.shot("native-03-before-signin.png", "Before the sign-in: relay.fetch of the cookie-protected JSON answers 401; plain fetch() fails (no CORS)", "fetch")
    h.close()
    time.sleep(0.8)
    browse_tile_and_type(r, h, "127.0.0.1:8894/login?return_to=/account")
    time.sleep(3.0)
    r.shot("native-04-browser-login.png", "Relay's browser (the Browser tile, address typed) on the test site's sign-in page", "signin")
    attempts = login_in_browser(r, sign_ins)
    r.check("the sign-in in Relay's browser with real taps and typing went through (attempts: %d)" % attempts, attempts > 0, last_login())
    time.sleep(1.0)
    r.shot("native-05-browser-signed-in.png", "Signed in with real taps and typing (adb input) in Relay's browser: the account page", "signin")
    d.remote("close-browser")
    time.sleep(1.2)
    h.open()
    v = h.js("const r = await relay.fetch('" + SITE + "/api/me'); const body = await r.json(); const again = await (await relay.fetch('" + SITE + "/api/me')).json();"
             " render('After sign-in: relay.fetch /api/me', {status: r.status, url: r.url, body, seenNext: again.seen, cookiesSaved: r.relay.cookiesSaved}, r.ok, 'Hello ' + body.user + ' · balance ' + body.balance);"
             " return {status: r.status, body, again, saved: r.relay.cookiesSaved}")
    r.check("after the sign-in in Relay's browser the app reads the JSON with relay.fetch (the HttpOnly session cookie)",
            isinstance(v, dict) and v.get("status") == 200 and (v.get("body") or {}).get("user") == "carol", v)
    r.check("Set-Cookie answers are written back (the counter cookie comes back incremented)",
            isinstance(v, dict) and (v.get("again") or {}).get("seen") == (v.get("body") or {}).get("seen", -9) + 1 and v.get("saved", 0) >= 1, v)
    r.shot("native-06-fetch-after-signin.png", "After the sign-in: relay.fetch reads the cookie-protected, no-CORS JSON", "fetch")

    # 3. relay.fetch details.
    v = h.js("const S = '" + SITE + "'; const j = await (await relay.fetch(S + '/echo', {method: 'POST', body: {a: 1, b: 'ü'}})).json();"
             " const f = await (await relay.fetch(S + '/echo', {method: 'POST', body: new URLSearchParams({x: '1 2'})})).json();"
             " const fd = new FormData(); fd.append('k', 'v'); fd.append('file', new Blob([new Uint8Array([1, 2, 3])]), 'f.bin');"
             " const m = await (await relay.fetch(S + '/echo', {method: 'PUT', body: fd, headers: {'X-Test': 'yes'}})).json();"
             " const ta = await (await relay.fetch(S + '/echo', {method: 'POST', body: new Uint8Array([9, 8, 7])})).json();"
             " const ck = await (await relay.fetch(S + '/echo', {headers: {Cookie: 'mine=1'}})).json();"
             " const rd = await relay.fetch(S + '/redirect?n=3'); const man = await relay.fetch(S + '/redirect?n=1', {redirect: 'manual'});"
             " let err; try { await relay.fetch(S + '/redirect?n=1', {redirect: 'error'}) } catch (e) { err = [e.name, e.code] }"
             " let bad; try { await relay.fetch('ftp://example.com/') } catch (e) { bad = [e.name, e.code] }"
             " let dns; try { await relay.fetch('https://no-such-host.invalid/') } catch (e) { dns = [e.name, e.code] }"
             " let tmo; try { await relay.fetch(S + '/big?mb=60', {timeout: 1000}) } catch (e) { tmo = [e.name, e.code] }"
             " const ac = new AbortController(); setTimeout(() => ac.abort(), 150); let aborted; try { await relay.fetch(S + '/big?mb=60', {signal: ac.signal}) } catch (e) { aborted = e.name }"
             " const head = await relay.fetch(S + '/api/me', {method: 'HEAD'});"
             " const omit = await (await relay.fetch(S + '/echo', {credentials: 'omit'})).json();"
             " const out = {json: [j.headers['Content-Type'], j.body], ua: j.headers['User-Agent'], accept: [j.headers['Accept'], j.headers['Accept-Language'], j.headers['Origin'] || null],"
             " form: [f.headers['Content-Type'], f.body], multipart: [m.method, m.headers['Content-Type'].split(';')[0], m.body_bytes, m.headers['X-Test']],"
             " typed: [ta.body_base64, ta.headers['Content-Type'] || null], ownCookie: ck.cookies, omit: omit.cookies,"
             " redirect: [rd.status, rd.url, rd.redirected, rd.relay.redirects.length], manual: [man.status, man.headers.get('location')], err, bad, dns, tmo, aborted, head: [head.status, (await head.text()).length]};"
             " render('relay.fetch: bodies, redirects, errors, abort', out, true); return out", timeout_s=90)
    ok = isinstance(v, dict) and "json" in v
    r.check("JSON body (an object → application/json)", ok and v["json"] == ["application/json", '{"a":1,"b":"ü"}'], v)
    r.check("form body (URLSearchParams)", ok and v["form"][0].startswith("application/x-www-form-urlencoded") and v["form"][1] == "x=1+2", v and v.get("form"))
    r.check("multipart body (FormData) with a custom header, PUT", ok and v["multipart"][:2] == ["PUT", "multipart/form-data"] and v["multipart"][3] == "yes" and v["multipart"][2] > 100, v and v.get("multipart"))
    r.check("a typed array body arrives as its bytes", ok and v["typed"][0] == base64.b64encode(bytes([9, 8, 7])).decode(), v and v.get("typed"))
    r.check("the page's own Cookie header is added to the browser's", ok and (v.get("ownCookie") or {}).get("mine") == "1" and "relay_session" in (v.get("ownCookie") or {}), v and v.get("ownCookie"))
    r.check("credentials: 'omit' sends no cookies", ok and not v.get("omit"), v and v.get("omit"))
    r.check("the browser's user agent (Telegram's transform: Android, K, no '; wv', no Version/), the same as the browser's navigator.userAgent",
            ok and v["ua"] == browser_ua and "; wv" not in v["ua"] and "; K)" in v["ua"] and "Version/" not in v["ua"], {"fetch": v and v.get("ua"), "browser": browser_ua})
    r.check("Accept */* and Accept-Language from the device; no Origin", ok and v["accept"][0] == "*/*" and v["accept"][1] and v["accept"][2] is None, v and v.get("accept"))
    r.check("redirects followed (3 hops, final url, redirected)", ok and v["redirect"][1].endswith("/api/me") and v["redirect"][2] is True and v["redirect"][3] == 3, v and v.get("redirect"))
    r.check("redirect: manual returns the 302", ok and v["manual"] == [302, "/api/me"], v and v.get("manual"))
    r.check("redirect: error, a bad scheme, an unknown host, a timeout throw TypeErrors with codes",
            ok and v["err"] == ["TypeError", "redirect"] and v["bad"] == ["TypeError", "invalid_url"] and v["dns"] == ["TypeError", "network"]
            and v["tmo"] == ["TypeError", "timeout"], v and {k: v.get(k) for k in ("err", "bad", "dns", "tmo")})
    r.check("an AbortSignal aborts (AbortError)", ok and v["aborted"] == "AbortError", v and v.get("aborted"))
    r.check("HEAD has no body", ok and v["head"] == [200, 0], v and v.get("head"))
    r.shot("native-07-fetch-details.png", "relay.fetch: bodies, redirects, errors, abort, HEAD, the user agent", "fetch")

    # 4. relay.browse of a page built by JavaScript.
    v = h.js("const S = '" + SITE + "'; const read = () => ({items: [...document.querySelectorAll('li.item')].map(li => li.textContent), globals: window.__dynamicData || null});"
             " const page = await relay.browse(S + '/dynamic', read, {waitFor: 'li.item', detail: true});"
             " const iso = await relay.browse(S + '/dynamic', read, {world: 'isolated', waitFor: 'li.item', detail: true});"
             " const args = await relay.browse(S + '/dynamic', async (a, b) => a + b + document.querySelectorAll('li').length, {args: [2, 3], waitFor: () => document.body.dataset.ready === '1'});"
             " let thrown; try { await relay.browse(S + '/dynamic', () => { throw new Error('boom') }) } catch (e) { thrown = [e.name, e.code, e.message, !!e.pageStack] }"
             " let wt; try { await relay.browse(S + '/dynamic', () => 1, {waitFor: '#never', timeout: 2500}) } catch (e) { wt = e.code }"
             " const k1 = await relay.browse(S + '/dynamic', () => (window.__visits = (window.__visits || 0) + 1), {keep: 'shop', waitFor: 'li.item', detail: true});"
             " const k2 = await relay.browse(null, () => (window.__visits = (window.__visits || 0) + 1), {keep: 'shop', detail: true});"
             " const closed = await relay.browse.close('shop');"
             " const tick = await relay.browse(S + '/throttle', () => window.__ticks, {waitFor: () => window.__ticks && window.__ticks.done});"
             " const out = {page: {items: page.value.items, globals: page.value.globals, status: page.status, ms: page.ms, world: page.world},"
             " isolated: {items: iso.value.items, globals: iso.value.globals, world: iso.world, world_requested: iso.world_requested, note: iso.note},"
             " args, thrown, wt, keep: [k1.value, k2.value, k2.reused, closed, k1.ms, k2.ms], hiddenTicks2s: tick};"
             " render('relay.browse: a page built by JavaScript', out, true, page.value.items.length + ' items · total $' + page.value.globals.total); return out", timeout_s=150)
    ok = isinstance(v, dict) and "page" in v
    r.check("page world: the JS-built list and the site's globals", ok and len(v["page"]["items"]) == 5 and (v["page"]["globals"] or {}).get("total") == 80 and v["page"]["world"] == "page", v)
    r.check("world 'isolated': the same DOM; Android reports honestly world: page + world_requested: isolated (§4.1; the site's globals are visible)",
            ok and len(v["isolated"]["items"]) == 5 and v["isolated"]["world"] == "page" and v["isolated"]["world_requested"] == "isolated", v and v.get("isolated"))
    r.check("args and a function waitFor", ok and v["args"] == 10, v and v.get("args"))
    r.check("a thrown error comes back as RelayBrowseError script_error (with the page's stack)", ok and v["thrown"] == ["RelayBrowseError", "script_error", "relay.browse: boom", True], v and v.get("thrown"))
    r.check("waitFor that never matches: wait_timeout", ok and v["wt"] == "wait_timeout", v and v.get("wt"))
    r.check("keep: the second call reuses the tab (its globals persist), close frees it", ok and v["keep"][:3] == [1, 2, True] and (v["keep"][3] or {}).get("closed") == 1, v and v.get("keep"))
    ticks = (v or {}).get("hiddenTicks2s") or {} if ok else {}
    measured["hidden_page_2s"] = ticks
    measured["browse_dynamic_ms"] = v["page"]["ms"] if ok else None
    measured["kept_second_call_ms"] = v["keep"][5] if ok else None
    r.check("the hidden page is not throttled (≥ 100 animation frames and ≥ 150 10-ms timer ticks in 2 s): %s" % ticks,
            ok and ticks.get("frames", 0) >= 100 and ticks.get("timers", 0) >= 150, ticks)
    r.shot("native-08-browse-dynamic.png", "relay.browse: content built by JavaScript, read in the page world (and 'isolated', reported as page on Android); the hidden page's frame rate", "browse")

    # 5. relay.browse of a page that needs a sign-in.
    v = h.js("await relay.fetch('" + SITE + "/logout'); try { await relay.browse('" + SITE + "/account', () => document.body.innerText, {interactive: false}); return 'no error' }"
             " catch (e) { render('relay.browse, interactive: false', {name: e.name, code: e.code, blockers: e.blockers, url: e.url}, false); return [e.code, e.blockers, e.url] }")
    r.check("signed out, interactive false: needs_person naming the login blocker", v == ["needs_person", ["login"], SITE + "/login?return_to=/account"], v)
    code = ("try { const r = await relay.browse('" + SITE + "/account', () => document.getElementById('hello').textContent,"
            " {waitFor: () => /Signed in/.test(document.body.innerText), detail: true});"
            " render('relay.browse after the person signed in', {value: r.value, url: r.url, person: r.person, person_ms: r.person_ms, ms: r.ms}, true, r.value); return r }"
            " catch (e) { render('relay.browse', {code: e.code, message: e.message}, false); return {code: e.code, message: e.message} }")
    pending = background(lambda: h.js(code, timeout_s=240))
    pp = {}
    for _ in range(60):
        pp = h.state().get("personPage") or {}
        if pp.get("barShown"):
            break
        time.sleep(0.5)
    time.sleep(1.0)
    pp = h.state().get("personPage") or pp
    r.shot("native-09-browse-needs-signin.png", "relay.browse hit a sign-in: Relay's browser shows the page with the bar: " + (pp.get("text") or ""), "person")
    r.check("the page that needs a sign-in is shown in Relay's browser with the bar in hand-over form",
            pp.get("barShown") and "Native Helpers handed you the page" in (pp.get("text") or "") and "Sign in on 127.0.0.1 so Native Helpers can read the page." in (pp.get("text") or "")
            and "[Done]" in (pp.get("text") or "") and "[Stop]" in (pp.get("text") or ""), pp.get("text"))
    attempts = login_in_browser(r, sign_ins, bar=lambda: ((h.state().get("personPage") or {}).get("rects") or {}).get("bar"),
                                typed=lambda: r.shot("native-09b-person-typing.png", "The person types the password on the shown page: the bar sits above the keyboard, the form above the bar", "person", settle=0.8))
    r.check("the person's sign-in on the shown page went through (real taps and typing; attempts: %d)" % attempts, attempts > 0, last_login())
    pp = h.state().get("personPage") or {}
    r.check("the bar stays reachable and the page is not under it while the person types (keyboard placement, §4.8)", pp.get("barShown"), pp.get("rects"))
    r.shot("native-10-person-signed-in.png", "The person signed in with real taps and typing; the page shows the account, the bar still there", "person")
    rects = (h.state().get("personPage") or {}).get("rects") or {}
    if rects.get("done"):
        d.tap(rects["done"]["cx"], rects["done"]["cy"])
    else:
        h.remote("person-done")
    v = pending.join(120)
    time.sleep(1.0)
    r.check("Done (a real tap) → the app gets the signed-in page's text (person: done)", isinstance(v, dict) and v.get("value") == "Signed in as carol" and v.get("person") == "done", v)
    measured["browse_with_person"] = {k: (v or {}).get(k) for k in ("ms", "person_ms")} if isinstance(v, dict) else None
    r.shot("native-11-app-got-result.png", "Back in the app after Done: relay.browse returned the signed-in page's text", "person")
    h.js("await relay.fetch('" + SITE + "/logout'); return 1")
    stop_code = ("try { await relay.browse('" + SITE + "/account', () => 1); return 'no error' } catch (e) { render('relay.browse, the person tapped Stop', {code: e.code, message: e.message}, false); return e.code }")
    pending = background(lambda: h.js(stop_code, timeout_s=240))
    rects = {}
    for _ in range(60):
        pp = h.state().get("personPage") or {}
        rects = pp.get("rects") or {}
        if rects.get("stop"):
            break
        time.sleep(0.5)
    time.sleep(0.5)
    r.shot("native-12-stop-bar.png", "Shown again (signed out): the bar with Stop", "person")
    if rects.get("stop"):
        d.tap(rects["stop"]["cx"], rects["stop"]["cy"])
    else:
        h.remote("person-stop")
    v = pending.join(60)
    r.check("Stop on the bar (a real tap) answers cancelled; the browser stays", v == "cancelled" and h.state().get("top") == "BrowserScreen", {"value": v, "top": h.state().get("top")})
    d.remote("close-browser")
    time.sleep(1.2)
    if h.state().get("openApp") != app_id:
        h.open()

    # 6. The real internet.
    mac_count = None
    try:
        req = urllib.request.Request("https://github.com/users/wowlocal/contributions", headers={"User-Agent": "Mozilla/5.0"})
        html = urllib.request.urlopen(req, timeout=20).read().decode()
        found = re.search(r"([\d,]+)\s+contributions?\s+in the last year", html)
        mac_count = found.group(1) if found else None
    except Exception as e:
        print("  the Mac's own fetch of GitHub failed:", e)
    v = h.js("const r = await relay.fetch('https://github.com/users/wowlocal/contributions'); const html = await r.text();"
             " const m = html.match(/([\\d,]+)\\s+contributions?\\s+in the last year/); const days = (html.match(/data-date=/g) || []).length;"
             " const api = await relay.fetch('https://api.github.com/users/wowlocal', {headers: {Accept: 'application/vnd.github+json'}}); const u = await api.json();"
             " render('GitHub: wowlocal, last year', {status: r.status, bytes: html.length, days, ms: r.relay.ms}, r.ok, (m ? m[1] : '?') + ' contributions');"
             " render('api.github.com/users/wowlocal (JSON)', {status: api.status, login: u.login, public_repos: u.public_repos, followers: u.followers, since: u.created_at}, api.ok);"
             " return {status: r.status, count: m && m[1], days, bytes: html.length, ms: r.relay.ms, api: [api.status, u.login, u.public_repos]}", timeout_s=90)
    measured["github_contributions"] = v
    r.check("relay.fetch reads github.com/users/wowlocal/contributions and the count parses, equal to the Mac's own fetch (%s)" % mac_count,
            isinstance(v, dict) and v.get("status") == 200 and v.get("count") and (mac_count is None or v["count"] == mac_count), {"device": v, "mac": mac_count})
    r.check("a JSON API (api.github.com)", isinstance(v, dict) and (v.get("api") or [0])[:2] == [200, "wowlocal"], v and v.get("api"))
    r.shot("native-13-github.png", "The real internet: the owner's GitHub contribution count (relay.fetch + parse) and a JSON API", "internet")

    # 7. Large and binary.
    v = h.js("const S = '" + SITE + "'; let t = Date.now(); const r = await relay.fetch(S + '/big?mb=8'); const buf = await r.arrayBuffer(); const ms = Date.now() - t;"
             " const hex = [...new Uint8Array(await crypto.subtle.digest('SHA-256', buf))].map(b => b.toString(16).padStart(2, '0')).join('');"
             " t = Date.now(); const rows = await (await relay.fetch(S + '/big.json?mb=3')).json(); const jsonMs = Date.now() - t;"
             " const img = await relay.fetch(S + '/image.png'); const blob = await img.blob(); const el = new Image(); el.src = URL.createObjectURL(blob); await el.decode();"
             " const ihex = [...new Uint8Array(await crypto.subtle.digest('SHA-256', await blob.arrayBuffer()))].map(b => b.toString(16).padStart(2, '0')).join('');"
             " t = Date.now(); const bigValue = await relay.browse(S + '/dynamic', () => 'x'.repeat(2 * 1024 * 1024)); const browseMs = Date.now() - t;"
             " const up = new Uint8Array(4 * 1024 * 1024); for (let i = 0; i < up.length; i++) up[i] = i % 253; t = Date.now();"
             " const echo = await (await relay.fetch(S + '/echo', {method: 'POST', body: up})).json(); const upMs = Date.now() - t;"
             " const out = {bytes: buf.byteLength, sha256Match: hex === r.headers.get('x-content-sha256'), ms, nativeMs: r.relay.ms, jsonRows: rows.length, jsonMs,"
             " png: [img.headers.get('content-type'), blob.size, el.naturalWidth, ihex === img.headers.get('x-content-sha256')], browseValueBytes: bigValue.length, browseMs,"
             " upload: [echo.body_bytes, upMs]};"
             " const card = render('Large and binary', out, out.sha256Match, (buf.byteLength / 1048576).toFixed(1) + ' MB in ' + ms + ' ms'); card.append(el); return out", timeout_s=150)
    ok = isinstance(v, dict) and "bytes" in v
    measured["large"] = v
    r.check("8 MB binary body, SHA-256 matches the server's (%s ms in the page)" % (v or {}).get("ms") if ok else "8 MB binary body", ok and v["bytes"] == 8 * 1024 * 1024 and v["sha256Match"], v)
    r.check("a 3 MB JSON parses", ok and v["jsonRows"] > 10000, v and v.get("jsonRows"))
    r.check("a PNG as a Blob, shown as an image, bytes intact", ok and v["png"][0] == "image/png" and v["png"][2] == 64 and v["png"][3], v and v.get("png"))
    r.check("a 2 MB relay.browse value", ok and v["browseValueBytes"] == 2 * 1024 * 1024, v and v.get("browseValueBytes"))
    r.check("a 4 MB upload (ArrayBuffer message) arrives whole", ok and v["upload"][0] == 4 * 1024 * 1024, v and v.get("upload"))
    r.shot("native-14-large-binary.png", "Large and binary: 8 MB checked by SHA-256, a 3 MB JSON, a PNG drawn from a Blob, a 2 MB browse value, a 4 MB upload", "large")

    nat = h.state().get("native") or {}
    r.check("no hidden pages left after the calls (kept ones closed)", not nat.get("pages"), nat.get("pages"))
    r.check("the native state has stats, a log and the user agent", nat.get("stats") and nat.get("log") and nat.get("userAgent") == browser_ua, nat.get("stats"))
    json.dump({"native": nat, "measured": measured, "sign_ins": sign_ins, "plugin": pv, "js_seconds": h.times.get("js")},
              open(os.path.join(a.shots, "native-state.json"), "w"), indent=1, ensure_ascii=False)
    h.close()
    if server:
        server.terminate()
    return r.finish("native-helpers")


# MARK: --agent

def db_rows(state_db, sql, args=()):
    con = sqlite3.connect("file:" + os.path.expanduser(state_db) + "?mode=ro", uri=True, timeout=10)
    try:
        return con.execute(sql, args).fetchall()
    finally:
        con.close()


def agent(r):
    a, d = r.a, r.d
    state_db = os.path.expanduser(a.state_db or "~/.hermes/profiles/relaybrowser/state.db")
    h = Helpers(r, "Agent Bridge", "agent-bridge", "🛰️", "#5856d6", AGENT_HTML)
    server = ensure_site(r)
    pv = plugin_version()
    print("plugin org.relaychat.browser", pv)
    r.check("server plugin version recorded: " + pv, True)
    measured = {}

    def bot_call(call_id):
        return r.http("GET", PLUGIN + f"/v2/app-calls/{call_id}?wait=0")[1]

    def status_of_bot():
        return r.http("GET", PLUGIN + f"/v2/app-calls/status?app_id={app_id}")[1]

    def max_row():
        return db_rows(state_db, "select coalesce(max(id), 0) from messages")[0][0]

    def rows_after(after_id, like, role="user"):
        return db_rows(state_db, "select id, session_id, role, content from messages where id > ? and role = ? and content like ? order by id",
                       (after_id, role, like))

    def reply_after(row_id, session):
        return db_rows(state_db, "select id, content from messages where session_id = ? and id > ? and role = 'assistant' and content != '' order by id limit 1",
                       (session, row_id))

    def wait_live(seconds=90):
        end = time.time() + seconds
        live, status = "", ""
        while time.time() < end:
            live = (d.remote("live", wait=8).get("extra") or {}).get("live", "")
            _, st_ = r.http("GET", f"/api/v4/users/{a.user}/status")
            status = st_.get("status", "")
            if "online=true" in live and status == "online":
                return True
            time.sleep(1.0)
        return False

    def relaunch():
        d.force_stop()
        time.sleep(1.5)
        launched = time.time()
        d.launch()
        for _ in range(40):
            time.sleep(1.0)
            if d.remote("state", wait=5).get("ok"):
                break
        return launched

    app_id = h.ensure_app()
    h.remote("agent-cache-clear")
    d.remote("close-browser")
    res = h.open()
    r.check("the app opens", res.get("ok"), res.get("error"))

    # Status and tools.
    st = h.js("const s = await relay.agent.status(); render('relay.agent.status()', s, s.online, s.agent); return s;")
    if not (isinstance(st, dict) and st.get("agent") == "online"):
        print("  the worker is not online yet (a plugin reload elsewhere?): waiting up to 60 s")
        for _ in range(30):
            time.sleep(2.0)
            st = h.js("return await relay.agent.status();")
            if isinstance(st, dict) and st.get("agent") == "online":
                break
    r.check("status(): the bot's worker is online", isinstance(st, dict) and st.get("agent") == "online" and st.get("online") is True, st)
    t = h.js("const t0 = performance.now(); const t = await relay.agent.tools(); const ms = Math.round(performance.now() - t0); const names = t.map(x => x.name);"
             " render('relay.agent.tools()', names.slice(0, 12).join('\\n') + '\\n… ' + t.length + ' tools', true, t.length); return {t, ms};")
    names = [x.get("name") for x in (t or {}).get("t", [])] if isinstance(t, dict) else []
    measured["tools"] = {"count": len(names), "ms": (t or {}).get("ms") if isinstance(t, dict) else None,
                         "builtins": [n for n in names if not n.startswith("mcp__")]}
    r.check("tools(): MCP tools (mcp__github__…) and read-only built-ins, nothing else (%d tools)" % len(names),
            any(n.startswith("mcp__github__") for n in names) and "web_search" in names and "terminal" not in names
            and not any(n.startswith(("client_browser", "relay_app", "delegate", "cronjob")) for n in names), measured["tools"])
    one = h.js("return await relay.agent.tools('mcp__github__search_repositories');")
    r.check("tools(name): that tool's JSON schema", isinstance(one, dict) and "query" in json.dumps(one.get("parameters", {})), one and str(one)[:200])

    me = h.js("const d = await relay.agent.call('mcp__github__get_me', {}, {detail: true}); render('call mcp__github__get_me', {login: d.value.login, mcp_scope: d.mcp_scope, mcp_connection: d.mcp_connection, adopted: d.mcp_adopted, profile: d.profile, ms: d.ms}); return d;")
    me = me if isinstance(me, dict) else {}
    measured["get_me_ms"] = me.get("ms")
    r.check("call(mcp__github__get_me) returns the GitHub account (%s ms)" % me.get("ms"), me.get("ok") and (me.get("value") or {}).get("login") == "wowlocal", {k: me.get(k) for k in ("ok", "error", "ms")})
    r.check("the call ran in the relaybrowser profile's scope (mcp_scope = its home; profile relaybrowser)",
            str(me.get("mcp_scope", "")).rstrip("/").endswith("/profiles/relaybrowser") and me.get("profile") == "relaybrowser",
            {k: me.get(k) for k in ("mcp_scope", "mcp_connection", "mcp_adopted", "profile")})
    repos = h.js("""const d = await relay.agent.call('mcp__github__search_repositories', {query: 'user:wowlocal is:public fork:true', perPage: 8, sort: 'updated'}, {detail: true});
const items = (d.value && (d.value.items || d.value.repositories)) || [];
render('call mcp__github__search_repositories', items.map(r => '★' + (r.stargazers_count ?? r.stars ?? 0) + '  ' + (r.full_name || r.name)).join('\\n'), true, (d.value && d.value.total_count) + ' repos');
return {total: d.value && d.value.total_count, names: items.map(r => r.full_name || r.name), ms: d.ms};""")
    repos = repos if isinstance(repos, dict) else {}
    gh_total = None
    try:
        gh_total = int(subprocess.run(["gh", "api", "-X", "GET", "search/repositories", "-f", "q=user:wowlocal is:public fork:true", "--jq", ".total_count"],
                                      capture_output=True, text=True, timeout=30).stdout.strip())
    except Exception as e:
        print("  gh on the Mac:", e)
    measured["search_repositories"] = {"device": repos.get("total"), "gh": gh_total, "ms": repos.get("ms")}
    r.check("call(search_repositories user:wowlocal is:public fork:true): the count equals `gh api search/repositories` on the Mac (%s vs %s)" % (repos.get("total"), gh_total),
            (repos.get("total") or 0) > 0 and repos.get("names") and repos.get("total") == gh_total, measured["search_repositories"])
    r.shot("agent-01-mcp-call.png", "relay.agent.call: GitHub MCP (get_me, search_repositories user:wowlocal) rendered by the app", "call")

    ws = h.js("""const d = await relay.agent.call('web_search', {query: 'Mattermost plugin KV store'}, {detail: true});
const hits = (d.value && d.value.data && d.value.data.web) || [];
render('call web_search', hits.slice(0, 4).map(h => h.title).join('\\n'), d.ok, hits.length + ' results');
const out = {ok: d.ok, hits: hits.length, ms: d.ms};
for (const [name, args] of [['terminal', {command: 'echo hi'}], ['client_browser_open', {url: 'https://example.com'}], ['no_such_tool', {}]]) {
  try { await relay.agent.call(name, args); out[name] = 'ran'; } catch (e) { out[name] = e.code; out[name + '_is'] = e instanceof RelayAgentError; render('call ' + name, e.message, false, e.code); }
}
return out;""")
    ws = ws if isinstance(ws, dict) else {}
    measured["web_search_ms"] = ws.get("ms")
    r.check("call(web_search): a built-in runs (%s ms)" % ws.get("ms"), ws.get("ok") and ws.get("hits", 0) > 0, ws)
    r.check("terminal and client_browser_open are refused (tool_not_allowed); an unknown tool is unknown_tool (RelayAgentError)",
            ws.get("terminal") == "tool_not_allowed" and ws.get("client_browser_open") == "tool_not_allowed" and ws.get("no_such_tool") == "unknown_tool" and ws.get("terminal_is"), ws)
    r.shot("agent-02-builtin-and-allowlist.png", "relay.agent.call: web_search runs; terminal / client_browser_open refused, an unknown tool", "call")

    ask = h.js("""const r = await relay.fetch('https://api.github.com/users/wowlocal/repos?per_page=30&sort=updated', {credentials: 'omit'});
const repos = (await r.json()).map(x => ({name: x.name, language: x.language, stars: x.stargazers_count, updated: x.updated_at}));
window.__repos = repos;
const schema = {type: 'object', properties: {recent: {type: 'array', items: {type: 'string'}, maxItems: 3}, top_language: {type: 'string'}, count: {type: 'integer'}}, required: ['recent', 'top_language', 'count']};
const d = await relay.agent.ask('Name the 3 most recently updated repos, the most common language, and how many repos there are.', {data: repos, schema: schema, detail: true});
render('ask (data from relay.fetch, schema)', d.value, d.ok, d.model + ' · ' + d.ms + ' ms');
return {value: d.value, model: d.model, ms: d.ms, schema_valid: d.schema_valid, names: repos.map(x => x.name), langs: repos.map(x => x.language)};""", timeout_s=150)
    ask = ask if isinstance(ask, dict) else {}
    value = ask.get("value") or {}
    langs = [l for l in ask.get("langs") or [] if l]
    common = max(set(langs), key=langs.count) if langs else None
    measured["ask"] = {"ms": ask.get("ms"), "model": ask.get("model"), "schema_valid": ask.get("schema_valid")}
    r.check("ask(text, {data, schema}) returns JSON in the schema's shape (%s, %s ms)" % (ask.get("model"), ask.get("ms")),
            isinstance(value, dict) and isinstance(value.get("recent"), list) and isinstance(value.get("count"), int) and isinstance(value.get("top_language"), str), ask.get("value") or ask)
    r.check("the answer is grounded in the fetched data (recent ⊆ names, count = the rows, top language right)",
            isinstance(value, dict) and set(value.get("recent") or []) <= set(ask.get("names") or []) and value.get("count") == len(ask.get("names") or [])
            and (value.get("top_language") or "").lower() == (common or "").lower(), {"answer": value, "rows": len(ask.get("names") or []), "common": common})
    r.shot("agent-03-ask-schema.png", "relay.agent.ask over relay.fetch data with a JSON schema: the parsed answer", "ask")
    into = h.js("""window.dataEvents = [];
const d = await relay.agent.ask('One sentence: what kind of projects are these?', {data: window.__repos, into: 'repo_summary', detail: true});
for (let i = 0; i < 40 && !window.dataEvents.some(e => e.keys.includes('repo_summary')); i++) await new Promise(r => setTimeout(r, 250));
const stored = await relay.data('repo_summary');
render('ask … into: repo_summary', stored && stored.value, !!stored, 'relay:data');
return {into: d.into, value: d.value, events: window.dataEvents, stored: stored};""", timeout_s=150)
    into = into if isinstance(into, dict) else {}
    r.check("ask(…, {into}) writes the value into the app's data and the page gets relay:data",
            (into.get("into") or {}).get("written") is True and any("repo_summary" in e.get("keys", []) for e in into.get("events") or [])
            and (into.get("stored") or {}).get("value") == into.get("value"), {k: into.get(k) for k in ("into", "events")})
    # The app keeps its data across runs: drop an earlier run's value, and accept only one written after this ask.
    r.http("DELETE", PLUGIN + f"/v1/apps/{app_id}/data/late_summary")
    asked_ms = int(time.time() * 1000)
    h.js("relay.agent.ask('In five words: what is this list?', {data: window.__repos, into: 'late_summary'}).catch(() => {}); return 1;")
    h.close()
    closed_at = time.time()
    late = None
    while time.time() - closed_at < 90 and late is None:
        time.sleep(2)
        _, data = r.http("GET", PLUGIN + f"/v1/apps/{app_id}/data")
        item = (data.get("items") or {}).get("late_summary")
        if item and int(item.get("updated_at") or 0) >= asked_ms:
            late = item
    measured["into_after_close_s"] = round(time.time() - closed_at, 1)
    r.check("into lands even after the page that asked is gone (the app was closed at once)", late is not None and late.get("value"),
            {"seconds": measured["into_after_close_s"], "item": late})
    h.open()
    shown = h.js("const d = await relay.data('late_summary'); render('relay.data(late_summary) after reopening', d && d.value, !!d); return d;")
    r.check("the reopened app reads it with relay.data", isinstance(shown, dict) and shown.get("value") == (late or {}).get("value"), shown)
    r.shot("agent-04-into.png", "ask … into: written while the app was closed, read on reopening", "into")

    cache = h.js("""const a = await relay.agent.call('mcp__github__get_me', {}, {maxAge: 60000, detail: true});
const t0 = performance.now(); const b = await relay.agent.call('mcp__github__get_me', {}, {maxAge: 60000, detail: true}); const ms = Math.round(performance.now() - t0);
render('maxAge cache', {first_ms: a.ms, first_cached: a.cached, second_cached: b.cached, second_age_ms: b.age_ms, second_in_page_ms: ms}, b.cached);
return {a: {cached: a.cached, ms: a.ms, id: a.id}, b: {cached: b.cached, age_ms: b.age_ms, id: b.id, page_ms: ms}};""")
    cache = cache if isinstance(cache, dict) else {}
    measured["cache"] = cache
    r.check("maxAge: the same call again answers from the device cache (%s ms in the page)" % (cache.get("b") or {}).get("page_ms"),
            (cache.get("b") or {}).get("cached") is True and (cache.get("a") or {}).get("id") == (cache.get("b") or {}).get("id"), cache)
    r.check("the cache is on the device (state.agent.cacheEntries ≥ 1)", (h.state().get("agent") or {}).get("cacheEntries", 0) >= 1)

    # Tells. One while the device is offline (no adb reverse: the plugin is unreachable, the outbox keeps it), sent when
    # the WebSocket is back (onConnected flushes), then three in a burst: one injected turn.
    before = max_row()
    offline_id = None
    try:
        d.adb("reverse", "--remove", "tcp:8065")
        relaunch()
        time.sleep(2.0)
        h.open(seconds=30)
        t1 = h.js("const r = await relay.agent.tell('glass_logged', {glasses_today: 5, goal: 8}); render('tell while offline', r, true, 'queued'); return r;")
        offline_id = (t1 or {}).get("id") if isinstance(t1, dict) else None
        time.sleep(3.0)
        ag = h.state().get("agent") or {}
        held = [o for o in ag.get("outbox", []) if o.get("id") == offline_id]
        r.check("a tell while the device is offline is answered at once ({queued, id}) and kept in the outbox (attempts ≥ 1)",
                isinstance(t1, dict) and t1.get("queued") and held and held[0].get("attempts", 0) >= 1, {"tell": t1, "outbox": ag.get("outbox")})
        r.shot("agent-05-tell-offline.png", "Offline (no route to the server): the tell waits in the outbox", "tell")
    finally:
        d.adb("reverse", "tcp:8065", "tcp:8065")
    back = time.time()
    online = wait_live(120)
    delivered = {}
    for _ in range(40):
        delivered = bot_call(offline_id or "x")
        if delivered.get("state") == "done":
            break
        time.sleep(1.0)
    measured["offline_tell_after_online_s"] = round(time.time() - back, 1)
    r.check("back online (reverse restored): the outbox sends it (%s s)" % measured["offline_tell_after_online_s"],
            online and delivered.get("state") in ("done", "pending", "claimed"), {"state": delivered.get("state"), "result": delivered.get("result")})
    ids = h.js("""const ids = [];
for (const n of [6, 7, 8]) { const r = await relay.agent.tell('glass_logged', {glasses_today: n, goal: 8}); ids.push(r.id); }
render('tell ×3', ids.join('\\n'), true, 'queued');
return ids;""")
    ids = ids if isinstance(ids, list) else []
    views = []
    for _ in range(40):
        time.sleep(1.0)
        views = [bot_call(i) for i in ids]
        if views and all(v.get("state") == "done" for v in views):
            break
    results = [v.get("result") or {} for v in views]
    r.check("three tells: delivered and coalesced into one injection", len(results) == 3 and all(x.get("injected") for x in results)
            and all(x.get("coalesced", 0) >= 3 for x in results), [x for x in results])
    turn = []
    for _ in range(40):
        turn = rows_after(before, "[relay_app]%glass_logged%")
        if any('"glasses_today":8' in t[3] for t in turn):
            break
        time.sleep(1.0)
    burst = [t for t in turn if '"glasses_today":6' in t[3]]
    r.check("one injected turn holds the three burst events (not one turn per tell); the offline tell is in an injected turn too",
            len(burst) == 1 and all(f'"glasses_today":{n}' in burst[0][3] for n in (6, 7, 8)) and any('"glasses_today":5' in t[3] for t in turn),
            [x[3][:300] for x in turn])
    reply = []
    if burst:
        for _ in range(90):
            reply = reply_after(burst[0][0], burst[0][1])
            if reply:
                break
            time.sleep(1.0)
    r.check("the bot answered the turn (a real model turn in the DM session)", bool(reply), (reply[0][1][:200] if reply else None))
    measured["burst_turn"] = {"session": burst[0][1] if burst else None, "events": burst[0][3][:600] if burst else None, "reply": reply[0][1][:300] if reply else None}

    # A tell held in the outbox across am force-stop + relaunch.
    before = max_row()
    h.remote("agent-hold", on="1")
    held = h.js("const r = await relay.agent.tell('goal_reached', {glasses_today: 8, goal: 8}); render('tell goal_reached (held in the outbox)', r, true); return r;")
    held = held if isinstance(held, dict) else {}
    ag = h.state().get("agent") or {}
    r.check("the tell waits in the device's outbox (held: not sent)", any(o.get("id") == held.get("id") for o in ag.get("outbox", [])), ag.get("outbox"))
    r.check("the plugin has not seen it", bot_call(held.get("id", "x")).get("error") == "not_found", bot_call(held.get("id", "x")))
    r.shot("agent-06-outbox-held.png", "A tell held in the outbox just before Relay is force-stopped", "tell")
    launched = relaunch()
    delivered = {}
    for _ in range(60):
        delivered = bot_call(held.get("id", "x"))
        if delivered.get("state") == "done":
            break
        time.sleep(1.0)
    measured["held_tell_after_launch_s"] = round(time.time() - launched, 1)
    r.check("after the relaunch the outbox replays it: delivered and injected (%s s after the launch)" % measured["held_tell_after_launch_s"],
            delivered.get("state") == "done" and (delivered.get("result") or {}).get("injected"), {"view": delivered})
    ag = h.state().get("agent") or {}
    r.check("the outbox is empty again and not held (the hold does not survive the process)", not ag.get("outbox") and not ag.get("holdOutbox"), ag.get("outbox"))
    turn = []
    for _ in range(40):
        turn = rows_after(before, "[relay_app]%goal_reached%")
        if turn:
            break
        time.sleep(1.0)
    r.check("the replayed event became a turn in the DM", bool(turn), [x[3][:200] for x in turn])

    # Presence: a REST wake settles at launch (device id), then §8.1 in the background.
    _, wake = r.http("POST", PLUGIN + "/v2/wakes", {"user_id": a.user, "channel_id": a.channel})
    wake_id = wake.get("id", "")
    d.force_stop()
    time.sleep(3.0)
    st_status, waiting = r.http("GET", PLUGIN + f"/v2/wakes/{wake_id}?wait=1")
    r.check("a wake registered while Relay is closed stays waiting", st_status == 202 and waiting.get("state") == "waiting", waiting)
    launched = time.time()
    d.launch()
    st_status, woke = r.http("GET", PLUGIN + f"/v2/wakes/{wake_id}?wait=20", timeout=40)
    if st_status == 202:
        st_status, woke = r.http("GET", PLUGIN + f"/v2/wakes/{wake_id}?wait=20", timeout=40)
    measured["rest_wake_after_launch_s"] = round(time.time() - launched, 1)
    r.check("Relay's launch settles it (present, with the device id; %s s)" % measured["rest_wake_after_launch_s"],
            st_status == 200 and woke.get("state") == "present" and str(woke.get("device", "")).startswith("android-"), woke)
    wait_live(60)

    # §8.1: Relay in the background, a WebSocket reconnect → no presence (the wake stays waiting, a skip counted).
    d.adb("shell", "input keyevent KEYCODE_HOME")
    time.sleep(2.0)
    _, wake = r.http("POST", PLUGIN + "/v2/wakes", {"user_id": a.user, "channel_id": a.channel})
    wake_id = wake.get("id", "")
    before_presence = (h.state().get("agent") or {}).get("presence") or {}
    before_rows = max_row()
    d.remote("ws-reconnect")
    connected = False
    for _ in range(30):
        time.sleep(1.0)
        live = (d.remote("live", wait=8).get("extra") or {}).get("live", "")
        if "online=true" in live:
            connected = True
            break
    time.sleep(4.0)
    after_presence = (h.state().get("agent") or {}).get("presence") or {}
    st_status, waiting = r.http("GET", PLUGIN + f"/v2/wakes/{wake_id}?wait=1")
    wake_turns = rows_after(before_rows, "%Relay app is open again%")
    r.check("§8.1: in the background a WebSocket reconnect posts no presence (the wake stays waiting; PresencePolicy skipped 'connected' in the background; no wake turn)",
            connected and st_status == 202 and waiting.get("state") == "waiting" and after_presence.get("posted") == before_presence.get("posted")
            and after_presence.get("skipped", 0) > before_presence.get("skipped", 0) and not wake_turns,
            {"reconnected": connected, "wake": waiting.get("state"), "before": before_presence, "after": after_presence, "wake_turns": len(wake_turns)})
    d.launch()
    st_status, woke = r.http("GET", PLUGIN + f"/v2/wakes/{wake_id}?wait=20", timeout=40)
    after_front = (h.state().get("agent") or {}).get("presence") or {}
    r.check("back in front: presence is posted (foreground) and the wake settles", st_status == 200 and woke.get("state") == "present"
            and after_front.get("posted", 0) > after_presence.get("posted", 0), {"wake": woke.get("state"), "presence": after_front})
    wait_live(60)
    r.shot("agent-07-presence.png", "Back in front after the §8.1 check: presence posted", "presence")

    # Hermes's own wake: a browser command while Relay is force-stopped (a real DM turn as the person).
    person_token = None
    path = os.environ.get("RELAY_PERSON_MM_TOKEN_FILE") or getattr(a, "person_token_file", None)
    if path:
        person_token = open(os.path.expanduser(path)).read().strip()
    if person_token:
        d.force_stop()
        time.sleep(2.0)
        before = max_row()
        text = "Open http://127.0.0.1:8893/index.html in my browser and tell me the page's heading."
        status, post = r.smoke.http(r.base, person_token, "POST", "/api/v4/posts", {"channel_id": a.channel, "message": text})
        r.check("the person asked the bot (a DM post as bob) while Relay is force-stopped", status in (200, 201), post.get("id") if isinstance(post, dict) else post)
        tool_rows = []
        for _ in range(150):
            tool_rows = [x for x in db_rows(state_db, "select id, session_id, role, content from messages where id > ? and role = 'tool' and content like ? order by id",
                                            (before, "%client_unavailable%")) if "wake_registered" in x[3]]
            if tool_rows:
                break
            time.sleep(1.0)
        reg = tool_rows[0][3] if tool_rows else ""
        r.check("the bot's browser command got client_unavailable and Hermes registered the wake (state.db tool result)",
                '"wake_registered": true' in reg or '"wake_registered":true' in reg, reg[:400])
        time.sleep(5.0)
        launched = time.time()
        d.launch()
        wake_turn = []
        for _ in range(90):
            wake_turn = rows_after(before, "%Relay app is open again%")
            if wake_turn:
                break
            time.sleep(1.0)
        measured["hermes_wake_turn_after_launch_s"] = round(time.time() - launched, 1) if wake_turn else None
        r.check("relaunch → presence → the wake settles and Hermes injects the wake turn (%s s after the launch)" % measured["hermes_wake_turn_after_launch_s"],
                bool(wake_turn), [x[3][:200] for x in wake_turn])
        # The bot then continues (it opens the page in Relay's browser: the person allows it) or answers [SILENT].
        end = time.time() + 120
        allowed = 0
        while time.time() < end:
            st = d.state()
            if st.get("consentVisible"):
                time.sleep(0.6)
                r.shot("agent-08-wake-consent.png", "After the wake: the bot continues its task and asks to use the browser", "wake", settle=0.2)
                d.remote("allow")
                allowed += 1
            reply = reply_after(wake_turn[0][0], wake_turn[0][1]) if wake_turn else []
            if reply and allowed:
                break
            if reply and time.time() > end - 90 and not st.get("runningAction"):
                break
            time.sleep(1.0)
        reply = reply_after(wake_turn[0][0], wake_turn[0][1]) if wake_turn else []
        measured["wake_turn_reply"] = reply[0][1][:300] if reply else None
        print("  bot's reply after the wake:", measured["wake_turn_reply"])
        time.sleep(3.0)
        r.shot("agent-09-after-wake.png", "After the wake turn: " + ("the bot used the browser (allowed)" if allowed else "the bot's answer"), "wake")
        r.step("close", {}, quiet=True)
        d.remote("close-browser")
    else:
        r.check("the Hermes wake case needs bob's token (RELAY_PERSON_MM_TOKEN_FILE)", False)

    ag = h.state().get("agent") or {}
    json.dump({"agent": ag, "measured": measured, "plugin": pv, "js_seconds": h.times.get("js")},
              open(os.path.join(a.shots, "agent-state.json"), "w"), indent=1, ensure_ascii=False)
    if server:
        server.terminate()
    return r.finish("agent")
