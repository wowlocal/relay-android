#!/usr/bin/env python3
"""Hidden-tab e2e on an emulator (docs/relay/AGENT-BROWSER.md §25): a cookie set in the person's visible in-app browser is seen by a shared hidden-tab
browse and not by an isolated one; relay.fetch session isolated; relay.log; the challenge blocker; app_log,
app_browse_debug and app_snapshot browse:true through the real plugin as the dev bot. Never prints tokens or the password
(cookie values are a dummy, and the script checks that they never show up in reports).

    python3 Tools/relay-hidden-tab/site.py 8914 &
    RELAY_SERIAL=127.0.0.1:15585 RELAY_APK=app.apk [SITE_PORT=8914] [SKIP_SETUP=1] [SHOTS=dir] python3 Tools/relay-hidden-tab/hidden_tab_e2e.py

Signs in as mmdev's `hiddentab-android` (the iOS runs use `hiddentab`: one user per platform, or the plugin routes one
side's commands to the other's device) and drives the dev bot `agent-browser`."""
import base64, importlib.util, json, os, subprocess, sys, time, uuid

WT = os.path.dirname(os.path.dirname(os.path.dirname(os.path.abspath(__file__))))
sys.path.insert(0, os.path.join(WT, "Tools", "relay-e2e"))
import relaye2e as r  # noqa: E402

spec = importlib.util.spec_from_file_location("smoke", os.path.join(WT, "Tools", "relay-agent-browser-smoke.py"))
smoke = importlib.util.module_from_spec(spec)
spec.loader.exec_module(smoke)

SERIAL = os.environ["RELAY_SERIAL"]
APK = os.environ["RELAY_APK"]
MM = "http://127.0.0.1:8065"
USER = "g4ipups43infinikrf1n4pw44r"
CHANNEL = "kcw5ermwyf8qpezu771usjiooc"
SITE = "http://127.0.0.1:%s" % os.environ.get("SITE_PORT", "8914")  # Tools/relay-hidden-tab/site.py <port>, adb reverse
PKG = "org.relaychat.android.debug"
SHOTS = os.environ.get("SHOTS", os.path.join(os.path.expanduser("~/relay-builds"), "hidden-tab-shots"))
os.makedirs(SHOTS, exist_ok=True)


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
    print(("PASS " if ok else "FAIL ") + name + ("" if detail is None else "  " + json.dumps(detail, ensure_ascii=False)[:600]), flush=True)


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


def agent(op, wait=30, **kw):
    return remote("org.relaychat.DEBUG_AGENT", op, wait, **kw)


def api(method, path, body=None):
    return smoke.http(MM, TOKEN, method, smoke.PLUGIN + path, body, timeout=60)


def bot(action, args, timeout=90):
    return smoke.command(MM, TOKEN, USER, CHANNEL, action, args, timeout=timeout)


def app_js(app_id, code, timeout_s=60):
    out = apps("js", wait=timeout_s + 20, app=app_id, code=code, timeout=str(timeout_s * 1000))
    if not out.get("ok"):
        return {"__error": out.get("error")}
    return (out.get("extra") or {}).get("value")


APP_HTML = """<!doctype html><html><head><meta charset="utf-8"><title>Hidden Tab E2E</title></head><body><h1>Hidden Tab E2E</h1>
<div id=out></div>
<script>
// In a snapshot with browse: true this runs a hidden-tab browse and a log line.
(async () => {
  relay.log('e2e page loaded', {at: 1});
  try { const v = await relay.browse('%s/page', () => document.title, {interactive: false, timeout: 15000});
        document.getElementById('out').textContent = 'browse: ' + v; }
  catch (e) { document.getElementById('out').textContent = 'browse failed: ' + e.code; }
})();
</script></body></html>""" % SITE


def main():
    if os.environ.get("SKIP_SETUP") != "1":
        d.shell("pm clear %s" % PKG, check=False)
        print(d.install(APK).strip().splitlines()[-1])
        d.shell("pm grant %s android.permission.POST_NOTIFICATIONS" % PKG, check=False)
        for port in (8065, int(SITE.rsplit(":", 1)[1])):
            d.adb("reverse", "tcp:%d" % port, "tcp:%d" % port)
        d.logcat_clear()
        d.launch()
        time.sleep(5)
        d.broadcast("org.relaychat.DEBUG_LOGIN", server=MM, user="hiddentab-android", password=r.mm_password())
        ok = d.wait_log(r"DEBUG_LOGIN (ok|failed)[^\n]*", timeout=60, tags=["RelayDebug"])
        check("login as hiddentab-android", ok and "ok" in ok.group(0), ok.group(0) if ok else None)
        time.sleep(8)

    # The app, as the dev bot.
    status, listed = api("GET", "/v1/apps?user_id=" + USER)
    app = next((x for x in (listed.get("apps") or []) if x.get("name") == "Hidden Tab E2E"), None)
    if not app:
        status, app = api("POST", "/v1/apps", {"user_id": USER, "channel_id": CHANNEL, "slug": "hidden-tab-e2e", "name": "Hidden Tab E2E",
                                               "icon": "🧪", "color": "#3366ff"})
    app_id = app["id"]
    status, pushed = api("POST", "/v1/apps/%s/versions" % app_id, {"files": {"index.html": base64.b64encode(APP_HTML.encode()).decode()}, "message": "e2e"})
    check("push the app " + app_id, status == 200, pushed.get("version") if isinstance(pushed, dict) else pushed)
    apps("pull", wait=30)
    time.sleep(3)

    # 1. A cookie set in the person's visible in-app browser.
    out = agent("browse", wait=40, url=SITE + "/set")
    time.sleep(3)
    seen = agent("js", wait=20, code="return document.cookie", which="top")
    res = (seen.get("extra") or {}).get("result")
    visible = res.get("value") if isinstance(res, dict) else res
    check("visible browser has the cookie", isinstance(visible, str) and "relay_e2e=" in visible,
          {"names": [c.split("=")[0].strip() for c in (visible or "").split(";")] if isinstance(visible, str) else None, "ok": seen.get("ok"), "error": seen.get("error"), "keys": list((seen.get("extra") or {}).keys())})
    agent("close-browser", wait=20)
    time.sleep(2)

    # 2. relay.browse / relay.fetch / relay.log from the app page.
    opened = apps("open", wait=40, app=app_id)
    check("app opened", opened.get("ok"), opened.get("error"))
    time.sleep(2)
    code_shared = ("const v = await relay.browse('%s/page', () => document.cookie.split(';').map(c => c.split('=')[0].trim()).filter(Boolean), {interactive: false, detail: true});"
                   " return {names: v.value, session: v.session, status: v.status, title: v.title, ms: v.ms, url: v.url};" % SITE)
    sh = app_js(app_id, code_shared)
    check("shared browse sees the browser's cookie", isinstance(sh, dict) and "relay_e2e" in (sh.get("names") or []) and sh.get("session") == "shared"
          and sh.get("status") == 200 and sh.get("title") == "Hidden tab page", sh)
    code_iso = code_shared.replace("{interactive: false, detail: true}", "{interactive: false, detail: true, session: 'isolated'}")
    iso = app_js(app_id, code_iso)
    check("isolated browse does not", isinstance(iso, dict) and "relay_e2e" not in (iso.get("names") or []) and iso.get("session") == "isolated", iso)
    # The isolated page's own cookie stays out of the person's session.
    code_iso_set = ("const v = await relay.browse('%s/set', () => document.cookie, {interactive: false, session: 'isolated', keep: 'iso'});"
                    "const again = await relay.browse(null, () => document.cookie.includes('relay_e2e'), {interactive: false, session: 'isolated', keep: 'iso'});"
                    "let sharedKept; try { await relay.browse(null, () => 1, {interactive: false, keep: 'iso'}); sharedKept = 'found'; } catch (e) { sharedKept = e.code; }"
                    "await relay.browse.close('iso'); return {again, sharedKept};" % SITE)
    keep = app_js(app_id, code_iso_set)
    check("kept isolated page keeps its own cookie; a shared call with the same key does not get it", isinstance(keep, dict) and keep.get("again") is True
          and keep.get("sharedKept") == "bad_args", keep)
    again = app_js(app_id, code_iso)
    check("a later isolated page starts clean (the pooled profile was wiped)", isinstance(again, dict) and (again.get("names") or []) == [], again)
    bad = app_js(app_id, "try { await relay.browse('%s/page', () => 1, {session: 'private'}); return 'ran'; } catch (e) { return e.code; }" % SITE)
    check("session: 'private' → bad_args", bad == "bad_args", bad)
    f = app_js(app_id, "const a = await (await relay.fetch('%s/echo')).json(); const b = await (await relay.fetch('%s/echo', {session: 'isolated'})).json(); return {shared: a.names, isolated: b.names};" % (SITE, SITE))
    check("relay.fetch shared sends the cookie, isolated not", isinstance(f, dict) and "relay_e2e" in f.get("shared", []) and "relay_e2e" not in f.get("isolated", []), f)
    lg = app_js(app_id, "return [await relay.log('price', 1990, {offer: null}), await relay.log.warn('no offer on page')];")
    check("relay.log answers ok", isinstance(lg, list) and all(x.get("ok") for x in lg), lg)
    t0 = time.time()
    ch = app_js(app_id, "try { await relay.browse('%s/challenge', () => 1, {interactive: false, waitFor: '.price', timeout: 20000}); return 'ran'; }"
                        " catch (e) { return {code: e.code, blockers: e.blockers, title: e.title, status: e.status, phase: e.phase, session: e.session, waitedMs: e.waitedMs}; }" % SITE, 60)
    took = round(time.time() - t0, 1)
    check("challenge → needs_person [challenge] before the timeout", isinstance(ch, dict) and ch.get("code") == "needs_person" and "challenge" in (ch.get("blockers") or [])
          and ch.get("status") == 403 and ch.get("title") == "Just a moment..." and took < 19, dict(ch if isinstance(ch, dict) else {"v": ch}, seconds=took))
    wt = app_js(app_id, "try { await relay.browse('%s/page', () => 1, {interactive: false, waitFor: '.nothing', timeout: 3000}); return 'ran'; }"
                        " catch (e) { return {code: e.code, title: e.title, status: e.status, phase: e.phase, waitedMs: e.waitedMs, url: e.url}; }" % SITE)
    check("wait_timeout carries title, status, phase", isinstance(wt, dict) and wt.get("code") == "wait_timeout" and wt.get("title") == "Hidden tab page"
          and wt.get("status") == 200 and wt.get("phase") == "wait", wt)
    apps("close", app=app_id)
    time.sleep(2)

    # 3. The bot's commands.
    lg = bot("app_log", {"app": app_id, "last": 50})
    entries = lg.get("entries") or []
    kinds = sorted({(e.get("kind"), e.get("code")) for e in entries})
    blob = json.dumps(lg)
    check("app_log answers the activity log", lg.get("ok") and lg.get("count") == len(entries) and any(e.get("kind") == "log" and e.get("level") == "warn" for e in entries)
          and any(e.get("kind") == "browse" and e.get("code") == "needs_person" and "challenge" in (e.get("blockers") or []) for e in entries)
          and any(e.get("kind") == "fetch" and e.get("session") == "isolated" for e in entries), {"count": lg.get("count"), "kinds": kinds, "error": lg.get("error")})
    check("no cookie value in app_log", "dummy-not-secret" not in blob)

    dbg = bot("app_browse_debug", {"app": app_id, "url": SITE + "/page", "wait_for": ".price", "fn": "() => document.querySelector('.price').textContent"}, timeout=60)
    rep = dbg.get("report") or {}
    if dbg.get("image_base64"):
        open(os.path.join(SHOTS, "debug-shared.jpg"), "wb").write(base64.b64decode(dbg["image_base64"]))
    check("app_browse_debug shared: ok, matched, value, cookie names", dbg.get("ok") and rep.get("outcome") == "ok" and rep.get("wait_for_matched") is True
          and rep.get("value") == json.dumps("1 990 ₽", ensure_ascii=False) and "relay_e2e" in rep.get("cookies", {}).get("before", {}).get("names", []) and dbg.get("image_mime") == "image/jpeg",
          {k: rep.get(k) for k in ("outcome", "status", "title", "session", "timings", "wait_for_matched", "value", "cookies", "user_agent")})
    check("no cookie value in the report", "dummy-not-secret" not in json.dumps(dbg))
    dbi = bot("app_browse_debug", {"url": SITE + "/challenge", "wait_for": ".price", "session": "isolated", "timeout_ms": 15000}, timeout=60)
    repi = dbi.get("report") or {}
    if dbi.get("image_base64"):
        open(os.path.join(SHOTS, "debug-isolated-challenge.jpg"), "wb").write(base64.b64decode(dbi["image_base64"]))
    check("app_browse_debug isolated challenge: needs_person, no cookies, console captured", dbi.get("ok") and repi.get("outcome") == "needs_person"
          and "challenge" in repi.get("blockers", []) and repi.get("cookies", {}).get("before", {}).get("count") == 0
          and any("bot check pending" in (c.get("text") or "") for c in repi.get("console", [])),
          {k: repi.get(k) for k in ("outcome", "status", "title", "session", "blockers", "timings", "wait_for_matched", "console", "cookies")})

    snap = bot("app_snapshot", {"app": app_id, "theme": "light", "browse": True, "browse_wait_ms": 20000}, timeout=90)
    native = snap.get("native") or []
    if snap.get("image_base64"):
        open(os.path.join(SHOTS, "snapshot-browse.png"), "wb").write(base64.b64decode(snap["image_base64"]))
    check("app_snapshot browse:true runs relay.browse and reports native", snap.get("ok") and any(e.get("kind") == "browse" and e.get("code") == "ok" and e.get("origin") == "snapshot" for e in native)
          and any(e.get("kind") == "log" for e in native) and "browse: Hidden tab page" in json.dumps((snap.get("page") or {}).get("text", "")),
          {"native": native, "page_text": (snap.get("page") or {}).get("text"), "error": snap.get("error")})
    snap0 = bot("app_snapshot", {"app": app_id, "theme": "light"}, timeout=90)
    check("app_snapshot without browse: relay.browse answers snapshot", snap0.get("ok") and "browse failed: snapshot" in json.dumps((snap0.get("page") or {}).get("text", "")),
          (snap0.get("page") or {}).get("text"))

    # 4. Isolated profiles: a pool of at most 4, nothing else left behind.
    time.sleep(3)
    st = apps("state")
    profiles = (st.get("extra") or {}).get("profiles") or []
    hidden = [p for p in profiles if p.startswith("relay-hidden-")]
    check("isolated profiles are the pool (relay-hidden-0..3)", all(p in ("relay-hidden-0", "relay-hidden-1", "relay-hidden-2", "relay-hidden-3") for p in hidden), profiles)
    print("\n%d/%d passed" % (sum(1 for _, ok in results if ok), len(results)))


main()
