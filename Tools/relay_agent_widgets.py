"""Phase 7 (widgets) mode of Tools/relay-agent-browser-smoke.py: `--widgets` (docs/relay/AGENT-BROWSER.md §5 B7, §14),
a port of iOS tools/relay-agent-browser-smoke.py `widgets_cases` with Android's own checks. No model: the bot side is the
plugin's REST API as the bot (apps, versions with relay.json, data, rollback, delete) and the agent commands (contract
v2); the device side is adb (the DEBUG_APPS / DEBUG_AGENT remotes, screencap) with real touches (`adb shell input
tap|swipe`) where a person acts: the interactive widget's button and the tap elsewhere on it, a plain widget's tap (the
morph), touch and hold → Size ▸ Medium and an icon's Show Widget ▸.

Cases (iOS's numbering):
  1. a bad relay.json is refused (400 bad_manifest, nothing stored); a good one is stored with the widgets in the
     version's info and a backdrop-filter warning
  2. the device puts the four widgets at the top of the tab (after the Browser), marked NEW; the tab in light (and dark
     at the end)
  3. app_report while the app is closed renders every widget: ready (signal), sizes, the bad one's overflow, opaque
     background, error and console; the outcome names them; screenshot "widgets" is the contact sheet (light and dark)
  4. data: the listening widget gets relay:data without a reload, the naive one is reloaded and shows the value
  5. the interactive widget with real taps: its button counts in the app's localStorage (the tab stays); a tap
     elsewhere on it opens the app at its route
  6. a plain widget's tap (a real finger: touch-down prewarms) morphs the app open at the widget's route; the agent's
     snapshot works on it; app_report claims it open with every widget rendered; the browsing context; ✕ morphs back
     into the tile. The morph's geometry and probe (one picture of the tile per frame), and frames of a slowed morph
  7. Size (real touch and hold → Size ▸ Medium), Remove Widget, Show Widget (back at the top; the icon's menu)
  8. snapshots on disk; the apps renderer terminated: the tiles fall back to their snapshots, the pages come back ready
  9. snapshotOnly: no live pages but the interactive one; back to live
 10. a version without the bad widget drops it; a rollback brings it back; delete removes tiles and snapshots

`--widget-only` (widget_only): relay.json "page": false and a widget's "opens": false (§20).

`--icon-hidden` (icon_hidden): hidden app icons (§21): relay.json "show_icon": false, the bot's record (PATCH
show_icon), the person's Hide Icon / Show Icon, and the icon coming back when no widget is left.
"""
import base64, json, os, subprocess, time

PLUGIN = "/plugins/org.relaychat.browser"

WIDGET_CSS = """
body { font: 600 14px system-ui, sans-serif; padding: 12px; box-sizing: border-box; height: 100vh; }
.n { font-size: 32px; font-weight: 700; }
"""

WIDGET_PAGES = {
    # Reads the data at load and never listens: a data push must reload it.
    "naive.html": "<!doctype html><link rel=stylesheet href=w.css><div>naive</div><div class=n id=n>-</div><script>relay.data('n').then((d) => { document.getElementById('n').textContent = d ? d.value : 'none'; relay.widget.ready(); });</script>",
    # Listens: a data push is an event, no reload.
    "listen.html": "<!doctype html><link rel=stylesheet href=w.css><div>listen <span id=size></span></div><div class=n id=n>-</div><script>document.getElementById('size').textContent = relay.widget.size; const show = async () => { const d = await relay.data('n'); document.getElementById('n').textContent = d ? d.value : 'none'; }; relay.onData(show); show().then(() => relay.widget.ready());</script>",
    # Everything a bot gets wrong: taller than its tile, an opaque background, an error, a CSS blur (a push warning).
    "bad.html": "<!doctype html><link rel=stylesheet href=w.css><style>body{background:#fff;-webkit-backdrop-filter:blur(10px)}</style><div style='height:300px'>too tall</div><script>console.log('bad widget here'); undefinedFunction();</script>",
    # Interactive: its button logs a glass in the app's localStorage; a tap elsewhere opens the app.
    "tap.html": "<!doctype html><link rel=stylesheet href=w.css><div>tap</div><div class=n id=n>0</div><button id=b data-relay-action style='font-size:18px;width:100%;height:56px'>+1</button><script>const k='smoke.taps'; const r=()=>document.getElementById('n').textContent=localStorage.getItem(k)||0; document.getElementById('b').onclick=()=>{localStorage.setItem(k,String(Number(localStorage.getItem(k)||0)+1)); r();}; relay.widget.onRefresh(r); r(); relay.widget.ready();</script>",
}

WIDGET_MANIFEST = {"widgets": [
    {"id": "naive", "name": "Naive", "entry": "naive.html", "sizes": ["s"]},
    {"id": "listen", "name": "Listen", "entry": "listen.html", "sizes": ["s", "m"], "open": "/#listen"},
    {"id": "bad", "name": "Bad", "entry": "bad.html", "sizes": ["s"]},
    {"id": "tap", "name": "Tap", "entry": "tap.html", "sizes": ["s"], "interactive": True, "open": "/#taps"},
]}


def files(manifest, pages):
    out = {"index.html": "<!doctype html><meta name=viewport content='width=device-width,initial-scale=1'><h1 style='margin:90px 20px'>Smoke Widgets</h1><p id=route style='margin:20px'></p><script>const s=()=>document.getElementById('route').textContent='route '+location.hash; s(); addEventListener('hashchange', s)</script>",
           "w.css": WIDGET_CSS}
    out.update(pages)
    if manifest is not None:
        out["relay.json"] = json.dumps(manifest)
    return {k: base64.b64encode(v.encode()).decode() for k, v in out.items()}


def widgets(r):
    """--widgets: the Apps tab's widgets end to end, no model; real touches where a person acts."""
    import importlib.util
    spec = importlib.util.spec_from_file_location("relay_agent_apps", os.path.join(os.path.dirname(os.path.abspath(__file__)), "relay_agent_apps.py"))
    appsmod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(appsmod)
    a, d = r.a, r.d
    x = appsmod.Apps(r)
    t_all = time.time()
    timings = {}

    def wjs(app_id, widget, code, size=None, timeout="8000"):
        extras = {"app": app_id, "widget": widget, "code": code, "timeout": timeout}
        if size:
            extras["size"] = size
        res = x.remote("widget-js", **extras)
        return (res.get("extra") or {}).get("value") if res.get("ok") else None

    def wstate():
        return (x.remote("widgets").get("extra") or {})

    def entry(st, key):
        return next((e for e in st.get("entries", []) if e.get("key") == key), {})

    def wait_for(fn, timeout=8.0, every=0.4):
        end = time.time() + timeout
        value = fn()
        while not value and time.time() < end:
            time.sleep(every)
            value = fn()
        return value

    def tile_frame(item):
        return next((t["frame"] for t in wstate().get("tiles", []) if t.get("item") == item), None)

    def plugin_version():
        # As Tools/relay_agent_native.py: the server plugin's version from mmctl (read-only).
        import re
        try:
            out = subprocess.run(["docker", "exec", "mmdev-mattermost-1", "/mattermost/bin/mmctl", "--local", "plugin", "list"],
                                 capture_output=True, text=True, timeout=30).stdout
            m = re.search(r"org\.relaychat\.browser: [^,]*, Version: ([\w.\-]+)", out)
            return m.group(1) if m else "unknown"
        except Exception as e:  # noqa: BLE001
            return "unknown (%s)" % e

    timings["plugin"] = plugin_version()
    print("server plugin:", timings["plugin"])
    x.remote("tab")
    x.remote("bench-close")  # a benchmark's results card left on the tab would take the taps
    time.sleep(1.0)
    status, app = x.api("POST", "", {"user_id": a.user, "channel_id": a.channel, "slug": "smoke-widgets", "name": "Smoke Widgets", "icon": "🧩", "color": "#34c759"})
    r.check("create the app", status == 201, {"status": status, "app": app})
    if status != 201:
        return r.finish("widgets")
    app_id = app["id"]
    try:
        bad = {"widgets": [{"id": "naive", "entry": "missing.html", "sizes": ["s"]}]}
        status, out = x.api("POST", f"/{app_id}/versions", {"files": files(bad, WIDGET_PAGES), "message": "bad"})
        r.check("1. a bad relay.json: 400 bad_manifest naming the problem", status == 400 and out.get("error") == "bad_manifest" and "missing.html is not in the files" in out.get("detail", ""), {"status": status, "out": out})
        status, out = x.api("POST", f"/{app_id}/versions", {"files": files(WIDGET_MANIFEST, WIDGET_PAGES), "message": "v1"})
        ws = (out.get("version") or {}).get("widgets") or []
        r.check("1. v1 stored with its four widgets in the version's info", status == 200 and out["version"]["id"] == "v1" and [w["id"] for w in ws] == ["naive", "listen", "bad", "tap"], {"status": status, "widgets": ws})
        r.check("1. the push warns about backdrop-filter in the bad widget", any("widget bad" in w and "backdrop-filter" in w for w in out.get("warnings") or []), out.get("warnings"))

        # 2. The tab's order.
        x.remote("pull")
        st = wait_for(lambda: (lambda s: s if any(i.startswith("widget:" + app_id) for i in s.get("layout", [])) else None)(x.state()), 12) or {}
        layout = st.get("layout", [])
        r.check("2. the tab: the four widgets right after the Browser, marked new",
                layout[:1] == ["browser"] and layout[1:5] == [f"widget:{app_id}/naive:s", f"widget:{app_id}/listen:s", f"widget:{app_id}/bad:s", f"widget:{app_id}/tap:s"]
                and len([k for k in st.get("widgetsFresh", []) if k.startswith(app_id)]) == 4, {"layout": layout[:7], "fresh": st.get("widgetsFresh")})
        r.check("2. the manifests list the app's widgets", (st.get("manifests") or {}).get(app_id, {}).get("widgets") == ["naive:s:plain", "listen:sm:plain", "bad:s:plain", "tap:s:interactive"], (st.get("manifests") or {}).get(app_id))
        x.remote("tab-scroll", y="0")
        ready = wait_for(lambda: all(entry(wstate(), f"{app_id}/{w}:s").get("ready") for w in ("naive", "listen", "tap")), 15)
        time.sleep(1.5)
        tiles = x.tiles()
        badges = [t for t in tiles if t.get("item", "").startswith("widget:" + app_id) and t.get("badge") == "NEW"]
        r.check("2. the shown widgets are live and ready; NEW badges on the tiles", ready and len(badges) >= 2, {"ready": ready, "badges": len(badges)})
        r.shot("widgets-01-tab-light.png", "The Apps tab (light): four widgets (S) of “Smoke Widgets” after the Browser, NEW badges, glass over the static backdrop", "tab")

        # 3. app_report while the app is closed: every widget, and the contact sheet.
        res = r.step("app_report", {"app": app_id, "version": "v1", "wait_ms": 4000, "screenshot": "widgets"}, timeout=60)
        wr = {w.get("id"): w for w in res.get("widgets") or []}
        r.check("3. app_report (app closed): open false and four widget reports", res.get("ok") and res.get("open") is False and set(wr) == {"naive", "listen", "bad", "tap"}, {k: res.get(k) for k in ("ok", "open", "error")})
        r.check("3. every widget rendered and ready (naive: signal)", all(w.get("rendered") for w in wr.values()) and wr.get("naive", {}).get("ready") == "signal", {k: (v.get("rendered"), v.get("ready"), v.get("reason")) for k, v in wr.items()})
        bw = wr.get("bad", {})
        r.check("3. the bad widget: overflows down, opaque background, its error and console",
                (bw.get("overflow") or {}).get("y") is True and str(bw.get("background", "")).startswith("opaque") and any("undefinedFunction" in e for e in bw.get("errors") or []) and any("bad widget here" in c for c in bw.get("console") or []), bw)
        r.check("3. sizes and kinds reported (tap interactive, listen s of s/m)", wr.get("tap", {}).get("interactive") is True and wr.get("listen", {}).get("sizes") == ["s", "m"] and wr.get("listen", {}).get("size") == "s",
                {k: (v.get("size"), v.get("sizes"), v.get("interactive")) for k, v in wr.items()})
        r.check("3. rendered by the live tiles on screen (rendered_by tile for the shown ones)", wr.get("naive", {}).get("rendered_by") == "tile", {k: v.get("rendered_by") for k, v in wr.items()})
        r.check("3. the outcome names the widgets' problems", "bad@s" in (res.get("outcome") or "") and "overflows" in (res.get("outcome") or "") and "opaque background" in (res.get("outcome") or ""), res.get("outcome"))
        r.check("3. screenshot 'widgets': the contact sheet", bool(res.get("image_saved")), res.get("image_saved"))
        if res.get("image_saved"):
            os.replace(os.path.join(a.shots, res["image_saved"]), os.path.join(a.shots, "widgets-03-contact-sheet.jpg"))
            r.index.append({"file": "widgets-03-contact-sheet.jpg", "caption": "app_report screenshot \"widgets\": the contact sheet, every widget at its size in light and dark on a backdrop with a glass-like card and its label", "step": "app_report"})

        # 4. Data: an event for the listener, a reload for the naive widget.
        origin = lambda w: wjs(app_id, w, "return performance.timeOrigin")
        before = {w: origin(w) for w in ("naive", "listen")}
        t0 = time.time()
        status, _ = r.http("PUT", PLUGIN + f"/v1/apps/{app_id}/data/n", 41)
        seen = wait_for(lambda: wjs(app_id, "listen", "return document.getElementById('n').textContent") == "41" and wjs(app_id, "naive", "return document.getElementById('n').textContent") == "41", 10)
        timings["data_both_41_s"] = round(time.time() - t0, 2)
        after = {w: origin(w) for w in ("naive", "listen")}
        r.check("4. data reached both widgets (41)", status == 200 and seen, {"status": status, "seen": seen, "s": timings["data_both_41_s"]})
        r.check("4. the listening widget took the event (no reload), the naive one was reloaded", before["listen"] == after["listen"] and before["naive"] != after["naive"], {"before": before, "after": after})
        stats = wstate().get("stats", {})
        r.check("4. widgets that never read the data were left alone (bad, tap)", stats.get("data.none", 0) >= 2 and stats.get("data.event", 0) >= 1 and stats.get("data.reload", 0) >= 1,
                {k: v for k, v in stats.items() if k.startswith("data.")})

        # 5. The interactive widget, real taps.
        time.sleep(1.0)
        frame = tile_frame(f"widget:{app_id}/tap:s")
        rect = wjs(app_id, "tap", "const r = document.getElementById('b').getBoundingClientRect(); return [r.left + r.width / 2, r.top + r.height / 2, innerWidth]")
        wjs(app_id, "tap", "localStorage.setItem('smoke.taps', '0'); return 0")
        if frame and isinstance(rect, list):
            scale = frame[2] / max(1.0, rect[2])
            for _ in range(2):
                d.tap(int(frame[0] + rect[0] * scale), int(frame[1] + rect[1] * scale))
                time.sleep(0.6)
            count = wait_for(lambda: wjs(app_id, "tap", "return localStorage.getItem('smoke.taps')") == "2", 5)
            st = x.state()
            r.check("5. real taps: two on the widget's button count 2 in the app's localStorage; the tab stays", count and st.get("top") != "RelayAppScreen",
                    {"count": wjs(app_id, "tap", "return localStorage.getItem('smoke.taps')"), "top": st.get("top"), "frame": frame, "rect": rect})
            r.shot("widgets-05-interactive.png", "The interactive widget after two real taps on its +1 button (2 in the app's localStorage); the tab stays", "interactive")
            ctx = (d.remote("context").get("extra") or {}).get("browsing", {})
            r.check("5. using the widget's control counts as using the app (browsing context)", (ctx.get("app") or {}).get("id") == app_id, ctx.get("app"))
            # A vertical pan that starts on the interactive widget still scrolls the tab (and is no click).
            y0 = wstate().get("scrollY", 0)
            d.adb("shell", "input swipe %d %d %d %d 350" % (frame[0] + frame[2] // 2, frame[1] + frame[3] - 30, frame[0] + frame[2] // 2, frame[1] + frame[3] - 330))
            time.sleep(1.2)
            y1 = wstate().get("scrollY", 0)
            taps_after_pan = wjs(app_id, "tap", "return localStorage.getItem('smoke.taps')")
            r.check("5. a vertical pan that starts on the interactive widget scrolls the tab (and is no click)", y1 > y0 and taps_after_pan == "2", {"scrollY": [y0, y1], "taps": taps_after_pan})
            stats = wstate().get("stats", {})
            r.check("5. no widget page was made or torn down while the tab scrolled", stats.get("createdWhileScrolling", 0) == 0 and stats.get("tornDownWhileScrolling", 0) == 0,
                    {k: stats.get(k, 0) for k in ("created", "tornDown", "createdWhileScrolling", "tornDownWhileScrolling")})
            x.remote("tab-scroll", y="0")
            time.sleep(1.0)
            frame = tile_frame(f"widget:{app_id}/tap:s") or frame
            d.tap(int(frame[0] + frame[2] / 2), int(frame[1] + 14 * scale))
            st = wait_for(lambda: (lambda s: s if s.get("top") == "RelayAppScreen" else None)(x.state()), 8) or {}
            r.check("5. a real tap outside the button opens the app at the widget's route (#taps)", st.get("top") == "RelayAppScreen" and (st.get("url") or "").endswith("#taps"), {"top": st.get("top"), "url": st.get("url")})
            time.sleep(1.0)
            x.remote("close", app=app_id)
            time.sleep(1.5)
        else:
            r.check("5. the interactive widget's tile and button are found", False, {"frame": frame, "rect": rect})

        # 6. A plain widget's tap: the morph, the agent on the app, the report claiming it open, the way back.
        x.remote("tab")
        x.remote("tab-scroll", y="0")
        time.sleep(1.5)
        frame = tile_frame(f"widget:{app_id}/listen:s")
        if frame:
            d.tap(int(frame[0] + frame[2] / 2), int(frame[1] + frame[3] / 2))
        st = wait_for(lambda: (lambda s: s if s.get("top") == "RelayAppScreen" and s.get("morph", {}).get("screen", {}).get("state") == "open" and "open" in s.get("morph", {}).get("probe", {}) else None)(x.state()), 8) or {}
        morph = st.get("morph", {})
        r.check("6. a real tap on the listen widget morphs its app open at #listen", st.get("top") == "RelayAppScreen" and (st.get("url") or "").endswith("#listen") and morph.get("screen", {}).get("hasMorph"),
                {"top": st.get("top"), "url": st.get("url"), "screen": morph.get("screen")})
        marks = morph.get("last", {})
        timings["morph_open_marks_ms"] = marks
        print("  morph marks (ms from the tap):", marks)
        g = morph.get("geometry", {}).get("open", {})
        near = lambda p, q, by=2.0: bool(p) and bool(q) and len(p) == len(q) and all(abs(i - j) <= by for i, j in zip(p, q))
        r.check("6. the morph starts on the tile (its rect = the tile's own in the window) with the tile hidden", near(g.get("rect"), g.get("tile")) and g.get("tileHidden") is True, g)
        probe = morph.get("probe", {}).get("open", {})
        r.check("6. the open's probe: one picture of the tile in every frame", probe.get("frames", 0) > 5 and probe.get("violations") == 0, probe)
        res = r.step("snapshot", {}, timeout=30)
        r.check("6. the agent's snapshot acts on the app opened from the widget", res.get("ok") and "Smoke Widgets" in appsmod.visible(res), (res.get("error"), appsmod.visible(res)[:160]))
        res = r.step("app_report", {"app": app_id, "version": "v1", "wait_ms": 2000}, timeout=40)
        r.check("6. app_report with the app on top (the tab's tiles out of the window): open, every widget rendered",
                res.get("open") is not False and res.get("version") == "v1" and len(res.get("widgets") or []) == 4 and all(w.get("rendered") for w in res.get("widgets") or []),
                {"open": res.get("open"), "version": res.get("version"), "widgets": [(w.get("id"), w.get("rendered"), w.get("rendered_by"), w.get("reason")) for w in res.get("widgets") or []]})
        ctx = (d.remote("context").get("extra") or {}).get("browsing", {})
        r.check("6. browsing context: the app counts as used", (ctx.get("app") or {}).get("id") == app_id, ctx.get("app"))
        ui = x.ui()
        if ui.get("close"):
            d.tap(ui["close"]["cx"], ui["close"]["cy"])
        else:
            x.remote("close", app=app_id)
        st = wait_for(lambda: (lambda s: s if s.get("top") != "RelayAppScreen" and "close" in s.get("morph", {}).get("probe", {}) else None)(x.remote("morph-state").get("extra") or {}), 10) or {}
        m = st.get("morph", {})
        gc, landed = m.get("geometry", {}).get("close", {}), m.get("geometry", {}).get("landed", {})
        r.check("6. ✕ (a real tap) morphs back: aims at the tile's rect and lands on it", "close_done" in m.get("last", {}) and near(gc.get("rect"), gc.get("tile")) and near(landed.get("rect"), gc.get("tile"), 3.0),
                {"last": m.get("last"), "close": gc, "landed": landed})
        pc = m.get("probe", {}).get("close", {})
        r.check("6. the way back's probe: one picture of the tile in every frame", pc.get("frames", 0) > 10 and pc.get("violations") == 0, pc)
        timings["morph_close_marks_ms"] = m.get("last")
        time.sleep(1.5)
        stats = wstate().get("stats", {})
        r.check("6. closing the app refreshed its widgets: onRefresh where registered (tap), a reload where not",
                stats.get("refresh.event", 0) >= 1 and stats.get("refresh.reload", 0) >= 1, {k: v for k, v in stats.items() if k.startswith("refresh") or k == "reloads"})
        r.check("6. after the hand-over the tile is the tab's own (shown, in the window)", entry(wstate(), f"{app_id}/listen:s").get("tile") is True, entry(wstate(), f"{app_id}/listen:s"))

        # 6a. A widget's link to another page of the app, and relay.widget.open(path): the app opens there.
        wjs(app_id, "naive", "setTimeout(() => { location.href = '/index.html#nav'; }, 50); return 1")
        st = wait_for(lambda: (lambda s: s if s.get("top") == "RelayAppScreen" else None)(x.state()), 8) or {}
        r.check("6a. a main-frame navigation in a widget to another page of the app opens the app there", (st.get("url") or "").endswith("/index.html#nav"), {"top": st.get("top"), "url": st.get("url")})
        # Closed at once, while its open morph still runs: the close waits for the open to land, then morphs back.
        x.remote("close", app=app_id)
        closed = wait_for(lambda: x.state().get("top") != "RelayAppScreen", 6)
        r.check("6a. a close during the open morph runs when the open lands (back to the tab)", closed, x.remote("morph-state").get("extra", {}).get("morph", {}).get("last"))
        time.sleep(1.0)
        wjs(app_id, "listen", "relay.widget.open('/#opened'); return 1")
        st = wait_for(lambda: (lambda s: s if s.get("top") == "RelayAppScreen" else None)(x.state()), 8) or {}
        r.check("6a. relay.widget.open(path) opens the app at that path (with the morph)", (st.get("url") or "").endswith("#opened") and st.get("morph", {}).get("screen", {}).get("hasMorph"),
                {"url": st.get("url"), "screen": st.get("morph", {}).get("screen")})
        # 6c. A left-edge pan scrubs the way back: a short one springs back, a long one closes into the tile.
        time.sleep(0.8)
        strip = (x.remote("morph-state").get("extra") or {}).get("morph", {}).get("screen", {}).get("panStrip") or [0, 700, 40, 900]
        py = (strip[1] + strip[3]) // 2
        d.adb("shell", "input swipe %d %d %d %d 400" % (strip[0] + 6, py, strip[0] + 120, py))
        time.sleep(1.2)
        st = x.state()
        r.check("6c. a short left-edge pan springs back (the app stays open)", st.get("top") == "RelayAppScreen" and st.get("morph", {}).get("screen", {}).get("state") == "open", st.get("morph", {}).get("screen"))
        # A frame mid-pan (held with input motionevent), then the long pan.
        d.adb("shell", "input motionevent DOWN %d %d" % (strip[0] + 6, py))
        for px in (60, 120, 180, 230):
            d.adb("shell", "input motionevent MOVE %d %d" % (strip[0] + px, py))
        time.sleep(0.3)
        r.shot("widgets-06-pan-scrub.png", "A left-edge pan scrubbing the way back (held mid-pan): the app shrinks toward its tile over the tab", "morph", settle=0)
        d.adb("shell", "input motionevent MOVE %d %d" % (strip[0] + 60, py))
        d.adb("shell", "input motionevent UP %d %d" % (strip[0] + 60, py))
        time.sleep(1.0)
        d.adb("shell", "input swipe %d %d %d %d 450" % (strip[0] + 6, py, strip[0] + 560, py))
        st = wait_for(lambda: (lambda s: s if s.get("top") != "RelayAppScreen" and "close_done" in s.get("morph", {}).get("last", {}) else None)(x.remote("morph-state").get("extra") or {}), 8) or {}
        r.check("6c. a long left-edge pan closes the app into its tile (the way back's morph)", "close_done" in st.get("morph", {}).get("last", {}), {"top": st.get("top"), "last": st.get("morph", {}).get("last")})
        time.sleep(1.0)

        # 6d. The tile is gone while the app is open (removed; the grid here is too short to scroll it off screen): the
        # way back scales to 0.85 and fades.
        x.remote("tap", app=app_id, widget="listen")
        wait_for(lambda: (x.remote("morph-state").get("extra") or {}).get("morph", {}).get("screen", {}).get("state") == "open", 6)
        x.remote("widget-remove", app=app_id, widget="listen")
        time.sleep(0.8)
        x.remote("close", app=app_id)
        st = wait_for(lambda: (lambda s: s if s.get("top") != "RelayAppScreen" and "close_done" in s.get("morph", {}).get("last", {}) else None)(x.remote("morph-state").get("extra") or {}), 8) or {}
        gc = st.get("morph", {}).get("geometry", {}).get("close", {})
        r.check("6d. the tile not on screen: the way back scales away (no rect to land on)", gc.get("scaleAway") is True and "close_done" in st.get("morph", {}).get("last", {}), gc)
        x.remote("widget-show", app=app_id, widget="listen")
        time.sleep(1.5)

        # 6b. Frames of a slowed morph (×10): screencaps while it opens and closes.
        x.remote("morph-slow", factor="10")
        x.remote("tap", app=app_id, widget="listen")
        for i, delay in enumerate([0.25, 0.9, 1.6, 2.6, 4.2]):
            time.sleep(delay - (0 if i == 0 else [0.25, 0.9, 1.6, 2.6, 4.2][i - 1]))
            r.shot(f"widgets-06-morph-open-{i + 1}.png", f"The morph slowed ×10 (morph-slow), opening out of the listen tile: a screencap {delay} s after the tap", "morph", settle=0)
        x.remote("close", app=app_id)
        for i, delay in enumerate([0.4, 1.2, 2.2, 4.0]):
            time.sleep(delay - (0 if i == 0 else [0.4, 1.2, 2.2, 4.0][i - 1]))
            r.shot(f"widgets-06-morph-close-{i + 1}.png", f"The morph slowed ×10, closing back into the tile (its snapshot fading in over the last 35%): a screencap {delay} s after the close", "morph", settle=0)
        x.remote("morph-slow", factor="1")
        time.sleep(1.0)

        # 7. Size (real touch and hold → Size ▸ Medium), Remove, Show (the icon's menu).
        x.remote("tab")
        x.remote("tab-scroll", y="0")
        time.sleep(1.0)
        frame = tile_frame(f"widget:{app_id}/listen:s")
        menu_ok = False
        if frame:
            d.long_press(int(frame[0] + frame[2] / 2), int(frame[1] + frame[3] / 2), 900)
            time.sleep(0.8)
            r.shot("widgets-07-widget-menu.png", "Touch and hold on a widget: Size ▸, Remove Widget, then Ask <bot>, Reset Data, Delete", "menu")
            items = [i.get("text") for i in (x.ui().get("menu") or [])]
            r.check("7. the widget's menu: Size, Remove Widget, Ask, Reset Data, Delete", all(t in items for t in ("Size", "Remove Widget", "Reset Data", "Delete")) and any(t.startswith("Ask ") for t in items if t), items)
            if x.tap_menu_item("Size"):
                time.sleep(0.6)
                r.shot("widgets-07-size-submenu.png", "Size ▸ Small / Medium (the widget's sizes)", "menu")
                menu_ok = x.tap_menu_item("Medium")
        if not menu_ok:
            x.remote("widget-size", app=app_id, widget="listen", size="m")
        st = wait_for(lambda: (lambda s: s if f"widget:{app_id}/listen:m" in s.get("layout", []) else None)(x.state()), 6)
        ready_m = wait_for(lambda: entry(wstate(), f"{app_id}/listen:m").get("ready"), 10)
        rendered_m = wjs(app_id, "listen", "return relay.widget.size + ' ' + innerWidth + 'x' + innerHeight", size="m")
        r.check("7. Size ▸ Medium (real touch and hold + taps): the listen widget is M and renders at M (334×157 at 375 dp)", menu_ok and st and ready_m and rendered_m == "m 334x157",
                {"menu": menu_ok, "layout": bool(st), "ready": ready_m, "rendered": rendered_m})
        time.sleep(1.0)
        r.shot("widgets-07-size-m.png", "The listen widget at Medium (4×2) after Size ▸ Medium", "size")
        x.remote("widget-remove", app=app_id, widget="naive")
        st = x.state()
        r.check("7. Remove Widget: gone from the tab, remembered", not any(i.startswith(f"widget:{app_id}/naive") for i in st.get("layout", [])) and f"{app_id}/naive" in st.get("widgetsRemoved", []),
                {"layout": st.get("layout", [])[:6], "removed": st.get("widgetsRemoved")})
        time.sleep(1.0)
        icon = x.tile("app:" + app_id)
        shown_ok = False
        if icon:
            d.long_press(icon["frame"]["cx"], icon["frame"]["cy"], 900)
            time.sleep(0.8)
            if x.tap_menu_item("Show Widget"):
                time.sleep(0.6)
                r.shot("widgets-07-show-widget.png", "The icon's menu: Show Widget ▸ Naive (a removed widget)", "menu")
                shown_ok = x.tap_menu_item("Naive")
        if not shown_ok:
            x.remote("widget-show", app=app_id, widget="naive")
        time.sleep(1.0)
        st = x.state()
        r.check("7. Show Widget (real touch and hold on the icon + taps): back at the top", shown_ok and st.get("layout", [])[1:2] == [f"widget:{app_id}/naive:s"], {"menu": shown_ok, "layout": st.get("layout", [])[:4]})

        # 8. Snapshots and a terminated renderer.
        time.sleep(2.0)
        x.remote("tab-scroll", y="0")
        time.sleep(2.0)
        wst = wstate()
        r.check("8. snapshots on disk for the shown widgets", all(entry(wst, f"{app_id}/{w}").get("snapshotOnDisk") for w in ("listen:m", "bad:s", "tap:s")),
                {w: entry(wst, f"{app_id}/{w}").get("snapshotOnDisk") for w in ("listen:m", "bad:s", "tap:s", "naive:s")})
        timings["snapshot_draw_ms"] = {"avg": wst.get("snapshotDrawMsAvg"), "max": wst.get("snapshotDrawMsMax")}
        killed = x.remote("widget-kill", app=app_id, widget="bad")
        st8 = wait_for(lambda: (lambda s: s if any("bad:s: renderer gone" in l for l in s.get("log", [])) else None)(wstate()), 8) or {}
        e = entry(st8, f"{app_id}/bad:s")
        r.check("8. the apps renderer terminated: noticed, the tile falls back to its snapshot", killed.get("ok") and st8 and e.get("snapshot"), {"kill": killed.get("error"), "entry": {k: e.get(k) for k in ("snapshot", "showing", "ready")}})
        back = wait_for(lambda: entry(wstate(), f"{app_id}/bad:s").get("ready"), 12)
        r.check("8. …and the pages come back ready (in new web views)", back and entry(wstate(), f"{app_id}/listen:m").get("ready"), {"bad": back})

        # 9. Policies.
        x.remote("widget-policy", policy="snapshotOnly")
        time.sleep(4.0)
        live = wstate().get("live", [])
        r.check("9. snapshotOnly: only the interactive widget keeps a live page", [k for k in live if k.startswith(app_id)] == [f"{app_id}/tap:s"], live)
        r.shot("widgets-09-snapshot-only.png", "snapshotOnly: the tiles show their snapshots, only the interactive widget is live", "policy")
        x.remote("widget-policy", policy="live")
        time.sleep(3.0)
        live = wstate().get("live", [])
        r.check("9. live again: the shown widgets are live", len([k for k in live if k.startswith(app_id)]) >= 3, live)

        # Dark: the tab and its widgets follow Relay's theme.
        d.adb("shell", "am broadcast -a org.relaychat.DEBUG_TABS -p org.relaychat.android.debug --es op theme --es dark 1")
        time.sleep(2.5)
        x.remote("tab")
        x.remote("tab-scroll", y="0")
        dark_ready = wait_for(lambda: entry(wstate(), f"{app_id}/listen:m").get("ready") and wstate().get("theme") == "dark", 12)
        dark = wjs(app_id, "listen", "return [matchMedia('(prefers-color-scheme: dark)').matches, document.documentElement.classList.contains('relay-dark'), getComputedStyle(document.documentElement).getPropertyValue('--relay-text').trim()]", size="m")
        time.sleep(1.5)
        r.check("dark: the widgets see prefers-color-scheme dark, relay-dark and Relay's text colour", dark_ready and isinstance(dark, list) and dark[0] is True and dark[1] is True and dark[2].startswith("rgba(255"), dark)
        r.shot("widgets-11-tab-dark.png", "The Apps tab in Relay's dark theme: the backdrop deep, the widgets dark (prefers-color-scheme, --relay-* colours)", "tab")
        d.adb("shell", "am broadcast -a org.relaychat.DEBUG_TABS -p org.relaychat.android.debug --es op theme --es dark 0")
        time.sleep(2.5)
        x.remote("tab")

        # In the background: app_report is claimed and says the widgets did not render (§8.9).
        d.adb("shell", "input keyevent KEYCODE_HOME")
        time.sleep(2.0)
        res = r.step("app_report", {"app": app_id, "version": "v1", "wait_ms": 1000}, timeout=30)
        reasons = {w.get("id"): (w.get("rendered"), w.get("reason")) for w in res.get("widgets") or []}
        r.check("background: app_report is claimed; every widget rendered false, reason \"relay in background\"",
                res.get("ok") and len(reasons) == 4 and all(v == (False, "relay in background") for v in reasons.values()), {"ok": res.get("ok"), "error": res.get("error"), "widgets": reasons})
        # A relaunch: the tab shows the snapshots at once, then the live pages.
        d.relaunch(settle=4.0)
        x.remote("tab")
        x.remote("tab-scroll", y="0")
        first = wstate()
        shown = {e["key"]: (e.get("showing"), e.get("snapshot")) for e in first.get("entries", []) if e["key"].startswith(app_id)}
        r.check("relaunch: the tab's tiles show their snapshots at once (before their pages are ready)", shown and all(v[1] for v in shown.values()) and any(v[0] in ("snapshot", "live") for v in shown.values()), shown)
        live_again = wait_for(lambda: all(entry(wstate(), f"{app_id}/{w}").get("ready") for w in ("naive:s", "listen:m", "tap:s")), 15)
        r.check("relaunch: …then the pages are live and ready", live_again, {e["key"]: e.get("ready") for e in wstate().get("entries", []) if e["key"].startswith(app_id)})

        # 10. Versions and delete.
        manifest2 = {"widgets": [w for w in WIDGET_MANIFEST["widgets"] if w["id"] != "bad"]}
        status, out = x.api("POST", f"/{app_id}/versions", {"files": files(manifest2, WIDGET_PAGES), "message": "v2"})
        gone = wait_for(lambda: not any(i.startswith(f"widget:{app_id}/bad") for i in x.state().get("layout", [])), 10)
        r.check("10. v2 without the bad widget: its tile goes", status == 200 and gone, {"status": status})
        v2 = wait_for(lambda: entry(wstate(), f"{app_id}/listen:m").get("version") == "v2" and entry(wstate(), f"{app_id}/listen:m").get("ready"), 10)
        r.check("10. a new head reloads the shown widgets (behind their snapshots) on v2", v2, entry(wstate(), f"{app_id}/listen:m").get("version"))
        status, out = x.api("POST", f"/{app_id}/rollback", {"version": "v1"})
        back = wait_for(lambda: any(i.startswith(f"widget:{app_id}/bad") for i in x.state().get("layout", [])), 10)
        r.check("10. rollback to v1 (v3): the bad widget is back", status == 200 and back, {"status": status})
        time.sleep(1.5)
        r.shot("widgets-10-after-rollback.png", "After the rollback: the bad widget is back on the tab", "versions")
    finally:
        status, _ = x.api("DELETE", f"/{app_id}")
        gone = wait_for(lambda: not any(app_id in i for i in x.state().get("layout", [])), 10)
        st = wstate()
        r.check("10. delete: every tile and widget entry of the app is gone", status == 200 and gone and not any(e["key"].startswith(app_id) for e in st.get("entries", [])),
                {"status": status, "entries": [e["key"] for e in st.get("entries", []) if e["key"].startswith(app_id)]})
        d.adb("shell", "am broadcast -a org.relaychat.DEBUG_TABS -p org.relaychat.android.debug --es op theme --es dark 0")
        x.remote("morph-slow", factor="1")
        x.remote("widget-policy", policy="live")
    timings["total_s"] = round(time.time() - t_all, 1)
    json.dump(timings, open(os.path.join(a.shots, "widgets-timings.json"), "w"), indent=1, ensure_ascii=False)
    print("timings:", json.dumps(timings)[:800])
    return r.finish("widgets")


# Widget-only apps (docs/relay/AGENT-BROWSER.md §20): relay.json "page": false, and "opens": false on one widget.
WIDGET_ONLY_PAGES = {
    # Interactive: its button counts in the app's localStorage; a tap elsewhere opens nothing. Shows the data too.
    "status.html": "<!doctype html><link rel=stylesheet href=w.css><div>server <span id=o></span></div><div class=n id=n>0</div><div id=d>-</div><button id=b data-relay-action style='font-size:18px;width:100%;height:44px'>+1</button><script>document.getElementById('o').textContent=String(relay.widget.opens); const k='smoke.wo'; const r=()=>document.getElementById('n').textContent=localStorage.getItem(k)||0; document.getElementById('b').onclick=()=>{localStorage.setItem(k,String(Number(localStorage.getItem(k)||0)+1)); r();}; const show=async()=>{const d=await relay.data('n'); document.getElementById('d').textContent=d?d.value:'none';}; relay.onData(show); r(); show().then(()=>relay.widget.ready());</script>",
    # Plain, with a link to another page of the app (refused: it does not open).
    "plain.html": "<!doctype html><link rel=stylesheet href=w.css><div>plain</div><a id=l href='/other.html'>other</a><script>relay.widget.ready()</script>",
}
WIDGET_ONLY_MANIFEST = {"page": False, "widgets": [
    {"id": "status", "name": "Server", "entry": "status.html", "sizes": ["s", "m"], "interactive": True},
    {"id": "plain", "name": "Plain", "entry": "plain.html", "sizes": ["s"]},
]}


def widget_only_files(manifest, pages, index=False):
    out = {"w.css": WIDGET_CSS}
    if index:
        out["index.html"] = "<!doctype html><h1 style='margin:90px 20px'>Smoke Opens</h1>"
    out.update(pages)
    out["relay.json"] = json.dumps(manifest)
    return {k: base64.b64encode(v.encode()).decode() for k, v in out.items()}


def widget_only(r):
    """--widget-only: widget-only apps (page: false) and a widget with opens: false (§20; 24/24 on emulator-5554,
    2026-12-04)."""
    import importlib.util
    spec = importlib.util.spec_from_file_location("relay_agent_apps", os.path.join(os.path.dirname(os.path.abspath(__file__)), "relay_agent_apps.py"))
    appsmod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(appsmod)
    a, d = r.a, r.d
    x = appsmod.Apps(r)

    def wjs(app_id, widget, code, size=None, timeout="8000"):
        extras = {"app": app_id, "widget": widget, "code": code, "timeout": timeout}
        if size:
            extras["size"] = size
        res = x.remote("widget-js", **extras)
        return (res.get("extra") or {}).get("value") if res.get("ok") else None

    def wstate():
        return (x.remote("widgets").get("extra") or {})

    def entry(st, key):
        return next((e for e in st.get("entries", []) if e.get("key") == key), {})

    def wait_for(fn, timeout=8.0, every=0.4):
        end = time.time() + timeout
        value = fn()
        while not value and time.time() < end:
            time.sleep(every)
            value = fn()
        return value

    def tile_frame(item):
        return next((t["frame"] for t in wstate().get("tiles", []) if t.get("item") == item), None)

    x.remote("tab")
    x.remote("bench-close")
    time.sleep(1.0)
    status, app = x.api("POST", "", {"user_id": a.user, "channel_id": a.channel, "slug": "smoke-widget-only", "name": "Smoke Server", "icon": "🖥", "color": "#5856d6"})
    r.check("wo. create the widget-only app", status == 201, {"status": status, "app": app})
    if status != 201:
        return r.finish("widget-only")
    app_id = app["id"]
    other_id = None
    try:
        status, out = x.api("POST", f"/{app_id}/versions", {"files": widget_only_files({"page": False}, {}), "message": "no widgets"})
        r.check("wo. the plugin refuses page: false without widgets (400 bad_manifest)", status == 400 and out.get("error") == "bad_manifest", {"status": status, "out": out})
        status, out = x.api("POST", f"/{app_id}/versions", {"files": widget_only_files(WIDGET_ONLY_MANIFEST, WIDGET_ONLY_PAGES), "message": "v1"})
        r.check("wo. v1 (no index.html) stored", status == 200 and (out.get("version") or {}).get("id") == "v1", {"status": status, "out": out})

        # The tab: the two widgets, no icon; the manifests say page false.
        x.remote("pull")
        st = wait_for(lambda: (lambda s: s if any(i.startswith("widget:" + app_id) for i in s.get("layout", [])) else None)(x.state()), 12) or {}
        layout = st.get("layout", [])
        r.check("wo. the widgets are on the tab and the app has no icon tile",
                f"widget:{app_id}/status:s" in layout and f"widget:{app_id}/plain:s" in layout and f"app:{app_id}" not in layout, layout[:8])
        m = (st.get("manifests") or {}).get(app_id, {})
        r.check("wo. the manifest: page false, both widgets noopen", m.get("page") is False and m.get("widgets") == ["status:sm:interactive:noopen", "plain:s:plain:noopen"], m)
        r.check("wo. a widget-only app adds nothing to the tab's badge", not any(a_.get("id") == app_id and a_.get("badge") for a_ in st.get("apps", [])), [a_ for a_ in st.get("apps", []) if a_.get("id") == app_id])
        x.remote("tab-scroll", y="0")
        ready = wait_for(lambda: entry(wstate(), f"{app_id}/status:s").get("ready") and entry(wstate(), f"{app_id}/plain:s").get("ready"), 15)
        r.check("wo. both widgets render ready", ready, {k: entry(wstate(), k).get("ready") for k in (f"{app_id}/status:s", f"{app_id}/plain:s")})
        r.check("wo. relay.widget.opens is false in the widget", wjs(app_id, "status", "return relay.widget.opens") is False)
        time.sleep(1.0)
        r.shot("widget-only-01-tab.png", "A widget-only app: its two widgets on the tab, no icon tile", "widget-only")

        # A real tap on the plain widget: nothing opens.
        frame = tile_frame(f"widget:{app_id}/plain:s")
        if frame:
            d.tap(int(frame[0] + frame[2] * 0.8), int(frame[1] + frame[3] * 0.8))
        time.sleep(1.5)
        st = x.state()
        r.check("wo. a real tap on the plain widget opens nothing (no app screen)", frame and st.get("top") != "RelayAppScreen", {"top": st.get("top"), "frame": frame})
        tapped = x.remote("tap", app=app_id, widget="plain")
        r.check("wo. the debug tap answers opened: false with the reason", tapped.get("ok") and (tapped.get("extra") or {}).get("opened") is False and "page: false" in (tapped.get("extra") or {}).get("reason", ""), tapped)
        warned = wjs(app_id, "plain", "const w=[]; const o=console.warn; console.warn=(...a)=>{w.push(a.join(' ')); o.apply(console,a)}; relay.widget.open('/x'); console.warn=o; return w")
        r.check("wo. relay.widget.open() does nothing and warns", isinstance(warned, list) and any("does not open its app" in s_ for s_ in warned) and x.state().get("top") != "RelayAppScreen", warned)
        wjs(app_id, "plain", "document.getElementById('l').click(); return 1")
        time.sleep(1.0)
        r.check("wo. a link to another page of the app does nothing", x.state().get("top") != "RelayAppScreen")

        # The interactive widget: its button still counts; a tap elsewhere opens nothing.
        frame = tile_frame(f"widget:{app_id}/status:s")
        rect = wjs(app_id, "status", "const r = document.getElementById('b').getBoundingClientRect(); return [r.left + r.width / 2, r.top + r.height / 2, innerWidth]")
        wjs(app_id, "status", "localStorage.setItem('smoke.wo', '0'); return 0")
        if frame and isinstance(rect, list):
            scale = frame[2] / max(1.0, rect[2])
            d.tap(int(frame[0] + rect[0] * scale), int(frame[1] + rect[1] * scale))
            count = wait_for(lambda: wjs(app_id, "status", "return localStorage.getItem('smoke.wo')") == "1", 5)
            r.check("wo. a real tap on the interactive widget's button counts (1)", count, wjs(app_id, "status", "return localStorage.getItem('smoke.wo')"))
            d.tap(int(frame[0] + frame[2] / 2), int(frame[1] + 14 * scale))
            time.sleep(1.5)
            r.check("wo. a real tap outside the button opens nothing", x.state().get("top") != "RelayAppScreen", x.state().get("top"))
        else:
            r.check("wo. the interactive widget's tile and button are found", False, {"frame": frame, "rect": rect})

        # The menu: no Open item; Size, Remove Widget, Ask, Reset Data, Delete.
        frame = tile_frame(f"widget:{app_id}/status:s")
        if frame:
            d.long_press(int(frame[0] + frame[2] / 2), int(frame[1] + frame[3] / 2), 900)
            time.sleep(0.8)
            items = [i.get("text") for i in (x.ui().get("menu") or [])]
            r.check("wo. the widget's menu: Size, Remove Widget, Ask, Reset Data, Delete, and no Open",
                    all(t in items for t in ("Size", "Remove Widget", "Reset Data", "Delete")) and not any((t or "").startswith("Open") for t in items), items)
            r.shot("widget-only-02-menu.png", "A widget-only app's widget menu: no Open", "widget-only")
            d.adb("shell", "input keyevent KEYCODE_BACK")
            time.sleep(0.6)

        # Data refreshes it.
        status, _ = r.http("PUT", PLUGIN + f"/v1/apps/{app_id}/data/n", 7)
        seen = wait_for(lambda: wjs(app_id, "status", "return document.getElementById('d').textContent") == "7", 8)
        r.check("wo. a data push refreshes the widget (7)", status == 200 and seen, {"status": status})

        # The agent: app_open refused, app_report renders.
        res = r.step("app_open", {"app": app_id}, timeout=30)
        r.check("wo. app_open answers no_page", res.get("ok") is False and res.get("error") == "no_page" and "widget-only" in (res.get("outcome") or ""), {"error": res.get("error"), "outcome": res.get("outcome")})
        res = r.step("app_report", {"app": app_id, "version": "v1", "wait_ms": 2000}, timeout=40)
        ws = res.get("widgets") or []
        r.check("wo. app_report renders both widgets (open false, page false, opens false)",
                res.get("ok") and res.get("open") is False and res.get("page") is False and len(ws) == 2 and all(w.get("rendered") and w.get("opens") is False for w in ws),
                {"open": res.get("open"), "page": res.get("page"), "widgets": [(w.get("id"), w.get("rendered"), w.get("opens")) for w in ws]})

        # Remove both: the fallback icon; a tap on it brings them back and it goes.
        x.remote("widget-remove", app=app_id, widget="plain")
        x.remote("widget-remove", app=app_id, widget="status")
        time.sleep(1.0)
        st = x.state()
        r.check("wo. all widgets removed: the fallback icon shows", f"app:{app_id}" in st.get("layout", []), st.get("layout", [])[:6])
        r.shot("widget-only-03-fallback.png", "All its widgets removed: the widget-only app's fallback icon", "widget-only")
        icon = x.tile("app:" + app_id)
        if icon:
            d.tap(icon["frame"]["cx"], icon["frame"]["cy"])
        st = wait_for(lambda: (lambda s: s if f"widget:{app_id}/status:s" in s.get("layout", []) else None)(x.state()), 6) or {}
        layout = st.get("layout", [])
        r.check("wo. a real tap on the fallback icon brings both widgets back and the icon goes; no app screen",
                f"widget:{app_id}/status:s" in layout and f"widget:{app_id}/plain:s" in layout and f"app:{app_id}" not in layout and st.get("top") != "RelayAppScreen",
                {"layout": layout[:6], "top": st.get("top")})

        # A normal app with an opens: false widget keeps its icon, which opens the app; the widget opens nothing.
        status, other = x.api("POST", "", {"user_id": a.user, "channel_id": a.channel, "slug": "smoke-opens", "name": "Smoke Opens", "icon": "🔒", "color": "#ff9500"})
        if status == 201:
            other_id = other["id"]
            manifest = {"widgets": [{"id": "plain", "name": "Plain", "entry": "plain.html", "sizes": ["s"], "opens": False}]}
            status, _ = x.api("POST", f"/{other_id}/versions", {"files": widget_only_files(manifest, WIDGET_ONLY_PAGES, index=True), "message": "v1"})
            x.remote("pull")
            st = wait_for(lambda: (lambda s: s if f"widget:{other_id}/plain:s" in s.get("layout", []) else None)(x.state()), 12) or {}
            r.check("wo. opens: false on a normal app: the widget and the icon are both on the tab", f"app:{other_id}" in st.get("layout", []), st.get("layout", [])[:8])
            tapped = x.remote("tap", app=other_id, widget="plain")
            r.check("wo. …its widget opens nothing (opens: false)", (tapped.get("extra") or {}).get("opened") is False and "opens: false" in (tapped.get("extra") or {}).get("reason", ""), tapped)
            tapped = x.remote("tap", app=other_id)
            st = wait_for(lambda: (lambda s: s if s.get("top") == "RelayAppScreen" else None)(x.state()), 8) or {}
            r.check("wo. …its icon opens the app", st.get("top") == "RelayAppScreen", {"tap": tapped, "top": st.get("top")})
            x.remote("close", app=other_id)
            time.sleep(1.0)
    finally:
        status, _ = x.api("DELETE", f"/{app_id}")
        gone = wait_for(lambda: not any(app_id in i for i in x.state().get("layout", [])), 10)
        r.check("wo. delete: every tile of the widget-only app is gone", status == 200 and gone, {"status": status})
        if other_id:
            x.api("DELETE", f"/{other_id}")
    return r.finish("widget-only")



# Hidden app icons (docs/relay/AGENT-BROWSER.md §21): relay.json "show_icon": false, the bot's app record's show_icon
# (PATCH /v1/apps/{id}), the person's Hide Icon / Show Icon.
ICON_HIDDEN_PAGES = {
    "a.html": "<!doctype html><link rel=stylesheet href=w.css><div>hidden icon</div><div class=n>A</div><script>relay.widget.ready()</script>",
    "b.html": "<!doctype html><link rel=stylesheet href=w.css><div>hidden icon</div><div class=n>B</div><script>relay.widget.ready()</script>",
}
ICON_HIDDEN_MANIFEST = {"show_icon": False, "widgets": [
    {"id": "a", "name": "Alpha", "entry": "a.html", "sizes": ["s"], "open": "/#a"},
    {"id": "b", "name": "Beta", "entry": "b.html", "sizes": ["s"], "opens": False},
]}
ICON_RECORD_MANIFEST = {"widgets": [{"id": "a", "name": "Alpha", "entry": "a.html", "sizes": ["s"]}]}


def icon_hidden(r):
    """--icon-hidden: an app with a page whose icon is hidden (relay.json show_icon false, the bot's record, the
    person's choice), its widgets opening it, Show Icon / Hide Icon, and the icon back when no widget is left (§21)."""
    import importlib.util
    spec = importlib.util.spec_from_file_location("relay_agent_apps", os.path.join(os.path.dirname(os.path.abspath(__file__)), "relay_agent_apps.py"))
    appsmod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(appsmod)
    a, d = r.a, r.d
    x = appsmod.Apps(r)
    name = "Smoke Hidden Icon"

    def wstate():
        return (x.remote("widgets").get("extra") or {})

    def entry(st, key):
        return next((e for e in st.get("entries", []) if e.get("key") == key), {})

    def wait_for(fn, timeout=8.0, every=0.4):
        end = time.time() + timeout
        value = fn()
        while not value and time.time() < end:
            time.sleep(every)
            value = fn()
        return value

    def tile_frame(item):
        return next((t["frame"] for t in wstate().get("tiles", []) if t.get("item") == item), None)

    def app_state(st, app_id):
        return next((a_ for a_ in st.get("apps", []) if a_.get("id") == app_id), {})

    def layout_when(pred, timeout=12):
        return wait_for(lambda: (lambda s: s if pred(s.get("layout", [])) else None)(x.state()), timeout) or x.state()

    def after_last_widget(layout, app_id):
        icon = f"app:{app_id}"
        if icon not in layout:
            return False
        last = max((i for i, n in enumerate(layout) if n.startswith(f"widget:{app_id}/")), default=-1)
        return last >= 0 and layout.index(icon) == last + 1

    def close_app(app_id):
        x.remote("close", app=app_id)
        wait_for(lambda: x.state().get("top") != "RelayAppScreen", 6)
        time.sleep(0.8)

    def menu_items():
        return [i.get("text") for i in (x.ui().get("menu") or [])]

    def dismiss_menu():
        d.adb("shell", "input keyevent KEYCODE_BACK")
        time.sleep(0.6)

    x.remote("tab")
    x.remote("bench-close")
    time.sleep(1.0)
    status, app = x.api("POST", "", {"user_id": a.user, "channel_id": a.channel, "slug": "smoke-icon-hidden", "name": name, "icon": "🙈", "color": "#af52de"})
    r.check("ih. create the app", status == 201, {"status": status, "app": app})
    if status != 201:
        return r.finish("icon-hidden")
    app_id = app["id"]
    other_id = None
    try:
        status, out = x.api("POST", f"/{app_id}/versions", {"files": widget_only_files(ICON_HIDDEN_MANIFEST, ICON_HIDDEN_PAGES, index=True), "message": "v1"})
        r.check("ih. v1 (index.html, two widgets, show_icon false) stored", status == 200 and (out.get("version") or {}).get("id") == "v1", {"status": status, "out": out})

        # The tab: both widgets, no icon; the debug state says why.
        x.remote("pull")
        st = layout_when(lambda l: f"widget:{app_id}/a:s" in l and f"widget:{app_id}/b:s" in l)
        layout = st.get("layout", [])
        r.check("ih. both widgets are on the tab and the app has no icon tile",
                f"widget:{app_id}/a:s" in layout and f"widget:{app_id}/b:s" in layout and f"app:{app_id}" not in layout, layout[:8])
        s_ = app_state(st, app_id)
        m = (st.get("manifests") or {}).get(app_id, {})
        r.check("ih. state: page true, showIcon false (manifest), no bot record, no choice, iconHidden",
                s_.get("page") is True and s_.get("showIcon") is False and s_.get("botShowIcon") is None and s_.get("iconChoice") is None
                and s_.get("iconHidden") is True and m.get("showIcon") is False and m.get("page") is True, {"app": s_, "manifest": m})
        x.remote("tab-scroll", y="0")
        ready = wait_for(lambda: entry(wstate(), f"{app_id}/a:s").get("ready") and entry(wstate(), f"{app_id}/b:s").get("ready"), 15)
        r.check("ih. both widgets render ready", ready)
        time.sleep(1.0)
        r.shot("icon-hidden-01-tab.png", "show_icon false: the app's two widgets on the tab, no icon tile", "icon-hidden")

        # A real tap on a plain widget opens the app (its route), then close.
        frame = tile_frame(f"widget:{app_id}/a:s")
        if frame:
            d.tap(int(frame[0] + frame[2] * 0.5), int(frame[1] + frame[3] * 0.5))
        st = wait_for(lambda: (lambda s: s if s.get("top") == "RelayAppScreen" and s.get("open") == app_id else None)(x.state()), 10) or x.state()
        r.check("ih. a real tap on a widget opens the app (RelayAppScreen)", frame and st.get("top") == "RelayAppScreen" and st.get("open") == app_id,
                {"top": st.get("top"), "open": st.get("open"), "url": st.get("url")})
        close_app(app_id)

        # The widget's menu: Open <app> and Show Icon (plus the usual items).
        frame = tile_frame(f"widget:{app_id}/b:s")
        items = []
        if frame:
            d.long_press(int(frame[0] + frame[2] / 2), int(frame[1] + frame[3] / 2), 900)
            time.sleep(0.8)
            items = menu_items()
        r.check("ih. the widget's menu (real touch and hold): Open <app>, Remove Widget, Show Icon, Ask, Reset Data, Delete",
                "Open " + name in items and "Show Icon" in items and all(t in items for t in ("Remove Widget", "Reset Data", "Delete"))
                and sum(1 for t in items if (t or "").startswith("Open ")) == 1, items)
        r.shot("icon-hidden-02-widget-menu.png", "A widget of an app whose icon is hidden: Open <app> and Show Icon", "icon-hidden")
        # Open <app> (a real tap on the menu item): the app at its root.
        opened = x.tap_menu_item("Open " + name)
        st = wait_for(lambda: (lambda s: s if s.get("top") == "RelayAppScreen" and s.get("open") == app_id else None)(x.state()), 10) or x.state()
        r.check("ih. Open <app> from the widget's menu opens the app", opened and st.get("top") == "RelayAppScreen" and st.get("open") == app_id,
                {"tapped": opened, "top": st.get("top"), "url": st.get("url")})
        close_app(app_id)
        # The debug remote's widget menu answers the same titles.
        res = x.remote("menu", which="widget", app=app_id, widget="a")
        titles = (res.get("extra") or {}).get("titles") or []
        r.check("ih. menu which=widget answers the titles (Open <app>, Show Icon)", res.get("ok") and "Open " + name in titles and "Show Icon" in titles, res)
        # Show Icon (a real tap on the menu item): right after the app's last widget.
        shown = x.tap_menu_item("Show Icon")
        if not shown:
            dismiss_menu()
            x.remote("icon", app=app_id, value="show")
        st = layout_when(lambda l: f"app:{app_id}" in l, 8)
        layout = st.get("layout", [])
        s_ = app_state(st, app_id)
        r.check("ih. Show Icon: the icon right after the app's last widget; iconChoice true", after_last_widget(layout, app_id)
                and s_.get("iconChoice") is True and s_.get("iconHidden") is False, {"tapped": shown, "layout": layout[:10], "app": s_})
        time.sleep(1.0)
        r.shot("icon-hidden-03-shown.png", "Show Icon: the icon is back right after the app's widgets", "icon-hidden")
        # The icon's menu now has Hide Icon; hiding removes it.
        res = x.remote("menu", which="tile", app=app_id)
        titles = (res.get("extra") or {}).get("titles") or []
        r.check("ih. the icon's menu has Hide Icon (its widgets are on the tab)", res.get("ok") and "Hide Icon" in titles, titles)
        r.shot("icon-hidden-04-icon-menu.png", "The icon's menu: Hide Icon", "icon-hidden")
        hid = x.tap_menu_item("Hide Icon")
        if not hid:
            dismiss_menu()
            x.remote("icon", app=app_id, value="hide")
        st = layout_when(lambda l: f"app:{app_id}" not in l, 8)
        s_ = app_state(st, app_id)
        r.check("ih. Hide Icon removes the icon again; iconChoice false", f"app:{app_id}" not in st.get("layout", []) and s_.get("iconChoice") is False,
                {"tapped": hid, "layout": st.get("layout", [])[:8], "app": s_})
        # The debug op as the menus: show, then default (relay.json's false: hidden).
        res = x.remote("icon", app=app_id, value="show")
        r.check("ih. icon value=show (debug): the icon after the last widget", res.get("ok") and after_last_widget((res.get("extra") or {}).get("layout") or [], app_id), res.get("extra"))
        res = x.remote("icon", app=app_id, value="default")
        r.check("ih. icon value=default (debug): relay.json's show_icon false hides it", res.get("ok") and (res.get("extra") or {}).get("iconHidden") is True
                and f"app:{app_id}" not in ((res.get("extra") or {}).get("layout") or []), res.get("extra"))

        # A second app whose relay.json says nothing: the bot's record hides its icon (meta event), null brings it back.
        status, other = x.api("POST", "", {"user_id": a.user, "channel_id": a.channel, "slug": "smoke-icon-record", "name": "Smoke Icon Record", "icon": "🏷", "color": "#ff2d55"})
        r.check("ih. create the second app", status == 201, {"status": status})
        if status == 201:
            other_id = other["id"]
            status, _ = x.api("POST", f"/{other_id}/versions", {"files": widget_only_files(ICON_RECORD_MANIFEST, ICON_HIDDEN_PAGES, index=True), "message": "v1"})
            x.remote("pull")
            st = layout_when(lambda l: f"widget:{other_id}/a:s" in l and f"app:{other_id}" in l)
            r.check("ih. the second app: its widget and its icon", f"app:{other_id}" in st.get("layout", []) and app_state(st, other_id).get("showIcon") is True, st.get("layout", [])[:10])
            status, out = x.api("PATCH", f"/{other_id}", {"show_icon": False})
            r.check("ih. PATCH show_icon false (the bot's record)", status == 200, {"status": status, "out": out})
            st = layout_when(lambda l: f"app:{other_id}" not in l, 12)
            s_ = app_state(st, other_id)
            r.check("ih. after the meta event: no icon, botShowIcon false, iconHidden", f"app:{other_id}" not in st.get("layout", [])
                    and f"widget:{other_id}/a:s" in st.get("layout", []) and s_.get("botShowIcon") is False and s_.get("iconHidden") is True, {"layout": st.get("layout", [])[:10], "app": s_})
            status, out = x.api("PATCH", f"/{other_id}", {"show_icon": None})
            r.check("ih. PATCH show_icon null (cleared)", status == 200, {"status": status, "out": out})
            st = layout_when(lambda l: f"app:{other_id}" in l, 12)
            s_ = app_state(st, other_id)
            r.check("ih. cleared: the icon back after its widget, no bot record", after_last_widget(st.get("layout", []), other_id)
                    and s_.get("botShowIcon") is None and s_.get("iconHidden") is False, {"layout": st.get("layout", [])[:10], "app": s_})

        # Remove every widget of the first app: its icon comes back (the safety) and a real tap opens the app.
        x.remote("icon", app=app_id, value="hide")
        # a (it opens the app) removed first: b says "opens": false, so it does not stand in for the icon.
        x.remote("widget-remove", app=app_id, widget="a")
        st = layout_when(lambda l: f"app:{app_id}" in l, 8)
        r.check("ih. the widget that opens the app removed: the icon is back although b (opens: false) is still there",
                f"app:{app_id}" in st.get("layout", []) and f"widget:{app_id}/b:s" in st.get("layout", []), st.get("layout", [])[:8])
        x.remote("widget-remove", app=app_id, widget="b")
        st = layout_when(lambda l: f"app:{app_id}" in l, 8)
        r.check("ih. every widget removed: the icon is back although hidden", f"app:{app_id}" in st.get("layout", []) and app_state(st, app_id).get("iconHidden") is True,
                {"layout": st.get("layout", [])[:8], "app": app_state(st, app_id)})
        time.sleep(1.0)
        r.shot("icon-hidden-05-no-widgets.png", "No widget left: the hidden icon is back on the tab", "icon-hidden")
        res = x.remote("menu", which="tile", app=app_id)
        titles = (res.get("extra") or {}).get("titles") or []
        r.check("ih. …its menu has Show Widget and no Hide Icon (hiding would do nothing)", "Show Widget" in titles and "Hide Icon" not in titles, titles)
        dismiss_menu()
        icon = x.tile("app:" + app_id)
        if icon:
            d.tap(icon["frame"]["cx"], icon["frame"]["cy"])
        st = wait_for(lambda: (lambda s: s if s.get("top") == "RelayAppScreen" and s.get("open") == app_id else None)(x.state()), 10) or x.state()
        r.check("ih. a real tap on that icon opens the app", icon and st.get("top") == "RelayAppScreen" and st.get("open") == app_id, {"top": st.get("top"), "open": st.get("open")})
        close_app(app_id)
    finally:
        status, _ = x.api("DELETE", f"/{app_id}")
        gone = wait_for(lambda: not any(app_id in i for i in x.state().get("layout", [])), 10)
        r.check("ih. delete the first app: every tile is gone", status == 200 and gone, {"status": status})
        if other_id:
            status, _ = x.api("DELETE", f"/{other_id}")
            gone = wait_for(lambda: not any(other_id in i for i in x.state().get("layout", [])), 10)
            r.check("ih. delete the second app: every tile is gone", status == 200 and gone, {"status": status})
    return r.finish("icon-hidden")

def scrollbench(r, matrix="quick"):
    """--scrollbench: the DEBUG scroll benchmark on the device (apps do=scrollbench), its results and the posted report."""
    import importlib.util
    spec = importlib.util.spec_from_file_location("relay_agent_apps", os.path.join(os.path.dirname(os.path.abspath(__file__)), "relay_agent_apps.py"))
    appsmod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(appsmod)
    x = appsmod.Apps(r)
    x.remote("tab")
    x.remote("bench-close")
    time.sleep(1.0)
    if matrix in ("quick", "full"):
        # As the owner does it: touch and hold the Apps title (0.8 s), then Quick or Full.
        r.d.long_press(375, 104, 1200)
        time.sleep(0.8)
        items = [i.get("text") for i in (x.ui().get("menu") or [])]
        r.shot("bench-00-menu.png", "Touch and hold the Apps title (0.8 s): Scroll benchmark ▸ Quick (9 runs) / Full (37 runs)", "bench")
        r.check("touch and hold the title: the benchmark's menu (Quick, Full)", any(t and t.startswith("Quick") for t in items) and any(t and t.startswith("Full") for t in items), items)
        label = next((t for t in items if t and t.lower().startswith(matrix)), None)
        started = bool(label) and x.tap_menu_item(label)
        res = {"ok": started, "error": None if started else "no menu item"}
    else:
        res = x.remote("scrollbench", matrix=matrix)
    r.check("the benchmark starts (%s)" % matrix, res.get("ok"), res.get("error"))
    end = time.time() + (60 * 25 if matrix == "full" else 60 * 8)
    st = {}
    shot_hud = False
    while time.time() < end:
        st = (x.remote("bench-state").get("extra") or {})
        bench = st.get("bench", {})
        if not shot_hud and bench.get("state") == "running" and bench.get("done", 0) >= 1:
            r.shot("bench-01-running.png", "The scroll benchmark running: the test grid (widgets S/M/L with sparklines, 64 icons) and the HUD", "bench", settle=0)
            shot_hud = True
        if bench.get("state") in ("done", "cancelled"):
            break
        time.sleep(3.0)
    bench = st.get("bench", {})
    report = bench.get("report") or {}
    runs = report.get("runs") or []
    r.check("the benchmark finished every run", bench.get("state") == "done" and len(runs) == {"quick": 9, "full": 37, "smoke": 3}[matrix], {"state": bench.get("state"), "runs": len(runs)})
    r.check("the report was posted to the server", str(bench.get("posted", "")).startswith("posted to the server"), bench.get("posted"))
    status, got = r.http("GET", PLUGIN + f"/v2/debug/bench?user_id={r.a.user}&last=1")
    latest = ((got.get("reports") or [{}])[0] or {}).get("report") or {}
    r.check("GET /v2/debug/bench (the bot for the person) returns this run", status == 200 and latest.get("run_id") == report.get("run_id"), {"status": status, "run": latest.get("run_id")})
    time.sleep(1.0)
    r.shot("bench-02-results.png", "The benchmark's results card (fps, p99, max, hitch ms/s, dropped, pass) and “posted to the server”", "bench")
    json.dump(report, open(os.path.join(r.a.shots, "bench-report-%s.json" % matrix), "w"), indent=1, ensure_ascii=False)
    print(st.get("resultsShown") or "")
    r.check("the results card closes (bench-close, as its Close button)", x.remote("bench-close").get("ok"))
    return r.finish("scrollbench")


# MARK: --layout (docs relay-apps-layout.md: the card, open modes, the bot's layout, no widget labels)

LAYOUT_INDEX = ("<!doctype html><meta name=viewport content='width=device-width,initial-scale=1'>"
                "<style>body{font:17px system-ui,sans-serif;margin:0;padding:56px 20px;background:linear-gradient(#e0f0ff,#fff)}"
                "html.relay-card body{background:linear-gradient(#ffe9d6,#fff)}li{padding:14px 0;border-bottom:1px solid #0001}</style>"
                "<h1>Cards</h1><p id=route></p><p id=pres></p><ul>" + "".join(f"<li>Row {i}</li>" for i in range(1, 40)) + "</ul>"
                "<script>document.getElementById('route').textContent='route '+location.hash;"
                "window.__pres=[];function p(e){if(e)window.__pres.push(e.detail.presentation);"
                "document.getElementById('pres').textContent='presentation '+(window.relay&&relay.presentation)}"
                "addEventListener('relay:presentation',p);p()</script>")
LAYOUT_PAGES = {
    "a.html": "<!doctype html><link rel=stylesheet href=w.css><div>cards a</div><div class=n>A</div><script>relay.widget.ready()</script>",
    "b.html": "<!doctype html><link rel=stylesheet href=w.css><div>cards b</div><div class=n>B</div><script>relay.widget.ready()</script>",
    "x.html": "<!doctype html><link rel=stylesheet href=w.css><div>pulse</div><div class=n>X</div><script>relay.widget.ready()</script>",
}
LAYOUT_MANIFEST = {"widgets": [{"id": "a", "name": "A", "entry": "a.html", "sizes": ["s", "m"], "open": "/#a"},
                               {"id": "b", "name": "B", "entry": "b.html", "sizes": ["s"], "open": "/#b"}]}
PULSE_MANIFEST = {"page": False, "widgets": [{"id": "x", "name": "X", "entry": "x.html", "sizes": ["s"]}]}


def layout_files(manifest, index=True):
    out = {"w.css": WIDGET_CSS}
    if index:
        out["index.html"] = LAYOUT_INDEX
    out.update(LAYOUT_PAGES)
    out["relay.json"] = json.dumps(manifest)
    return {k: base64.b64encode(v.encode()).decode() for k, v in out.items()}


def layout(r):
    """--layout (docs relay-apps-layout.md; iOS tools/relay-agent-browser-smoke.py --layout, its numbering):
      1. two apps (smoke-cards: a page, widgets a s|m and b s; smoke-pulse: widget-only, widget x): widgets fill their
         slot, no name under them (S square: the home screen's proportions), icons keep theirs; TalkBack keeps "<widget>, <app> widget"
      2. default open modes: widgets expand, icons open full screen
      3. a real tap on widget a expands it in place (a card over the tab, no app screen); the page knows (relay-card,
         relay.presentation, the route); the frame probe
      4. a real tap on the dim collapses it back into the tile; Back collapses too
      5. a real swipe down on the card's grabber band collapses it (else the debug remote's swipe)
      6. the card's Full Screen button (real tap) moves the same page full screen (no reload, presentation screen);
         closing it morphs back into the tile
      7. a real tap on the icon opens the app full screen (an icon's default)
      8. the bot's layout (PUT /v1/layout): order, sizes, hidden tiles; the device applies it once and reports back
      9. the person's Move to Top (real touch and hold + tap) after it stays (also through a pull); the bot sees it
     10. the bot's next revision wins again
     11. open_mode on the record (PATCH): fullscreen turns the widget tap into a full-screen open; the person's Tap
         Opens ▸ Card wins on the device; a changed record value drops it; delete both apps"""
    import importlib.util
    import xml.etree.ElementTree as ET
    spec = importlib.util.spec_from_file_location("relay_agent_apps", os.path.join(os.path.dirname(os.path.abspath(__file__)), "relay_agent_apps.py"))
    appsmod = importlib.util.module_from_spec(spec)
    spec.loader.exec_module(appsmod)
    a, d = r.a, r.d
    x = appsmod.Apps(r)

    def wait_for(fn, timeout=8.0, every=0.4):
        end = time.time() + timeout
        value = fn()
        while not value and time.time() < end:
            time.sleep(every)
            value = fn()
        return value

    def layout_now():
        return x.state().get("layout", [])

    def tiles():
        return {t["item"]: t["frame"] for t in x.tiles()}

    def card_state():
        return x.remote("card-state").get("extra") or {}

    def card():
        return card_state().get("card") or {}

    def card_up():
        return card_state().get("up") is True

    def tap_tile(item):
        f = tiles().get(item)
        if not f:
            return False
        d.tap(f["cx"], f["cy"])
        return True

    def close_app(app_id):
        x.remote("close", app=app_id)
        wait_for(lambda: x.state().get("top") != "RelayAppScreen", 8)
        time.sleep(1.0)

    def bot(method, path, body=None):
        return r.http(method, appsmod.PLUGIN + path, body, timeout=60)

    def ui_nodes():
        d.adb("shell", "uiautomator dump /sdcard/relay-layout-ui.xml")
        raw = d.adb("shell", "cat /sdcard/relay-layout-ui.xml")
        try:
            root = ET.fromstring(raw[raw.index("<"):])
        except (ValueError, ET.ParseError):
            return []
        out = []
        for n in root.iter("node"):
            b = n.get("bounds", "")
            try:
                l, t, rr, bb = [int(v) for v in b.replace("][", ",").strip("[]").split(",")]
            except ValueError:
                continue
            out.append({"text": n.get("text", ""), "desc": n.get("content-desc", ""), "rect": [l, t, rr - l, bb - t]})
        return out

    x.remote("tab")
    x.remote("bench-close")
    x.remote("card-slow", factor="1", motion="force")
    time.sleep(1.0)
    status, app = x.api("POST", "", {"user_id": a.user, "channel_id": a.channel, "slug": "smoke-cards", "name": "Smoke Cards", "icon": "🃏", "color": "#2a9df4"})
    r.check("1. create smoke-cards", status == 201, {"status": status, "app": app})
    if status != 201:
        return r.finish("layout")
    app_id = app["id"]
    pulse_id = None
    try:
        status, _ = x.api("POST", f"/{app_id}/versions", {"files": layout_files(LAYOUT_MANIFEST), "message": "cards v1"})
        r.check("1. pushed smoke-cards", status == 200, status)
        status, pulse = x.api("POST", "", {"user_id": a.user, "channel_id": a.channel, "slug": "smoke-pulse", "name": "Smoke Pulse", "icon": "💓", "color": "#ff2d55"})
        pulse_id = pulse.get("id") if status == 201 else None
        if pulse_id:
            status, _ = x.api("POST", f"/{pulse_id}/versions", {"files": layout_files(PULSE_MANIFEST, index=False), "message": "pulse v1"})
            r.check("1. pushed smoke-pulse (widget-only)", status == 200, status)
        x.remote("pull")
        wait_for(lambda: all(k in layout_now() for k in (f"widget:{app_id}/a:s", f"widget:{app_id}/b:s", f"app:{app_id}")), 12)
        x.remote("tab-scroll", y="0")
        time.sleep(2.0)
        t = tiles()
        fa = t.get(f"widget:{app_id}/a:s") or {}
        # The home screen's proportions (owner 2026-12-06; shared vectors/tile-geometry.json): S is square, no name under it.
        r.check("1. a widget has no name and the home screen's proportions: S is square", fa.get("width", 0) > 0 and abs(fa.get("height", 0) - fa.get("width", 0)) <= 2, fa)
        nodes = ui_nodes()
        below = []
        for item, f in t.items():
            if not item.startswith(f"widget:{app_id}/"):
                continue
            for n in nodes:
                if n["text"] != "Smoke Cards":
                    continue
                cx, cy = n["rect"][0] + n["rect"][2] / 2, n["rect"][1] + n["rect"][3] / 2
                if f["x"] <= cx <= f["x"] + f["width"] and f["y"] + f["height"] - 4 <= cy <= f["y"] + f["height"] + 120:
                    below.append((item, n["rect"]))
        labelled = any(n["desc"] == "A, Smoke Cards widget" for n in nodes)
        r.check("1. no app name under the widgets; TalkBack keeps \"A, Smoke Cards widget\"", labelled and not below, {"below": below, "labelled": labelled})
        r.shot("layout-01-tab.png", "The tab: widgets fill their slots (no names under them), icons keep theirs", "layout")
        # 2
        m = (x.state().get("manifests") or {}).get(app_id, {})
        r.check("2. defaults: a widget expands, an icon opens full screen", m.get("openMode") == "expand" and m.get("iconOpenMode") == "fullscreen", m)
        # 3
        tap_tile(f"widget:{app_id}/a:s")
        st = wait_for(lambda: card().get("state") == "open", 8)
        c = card()
        top = x.state().get("top")
        r.check("3. a real tap on a widget expands it in place (card open, no app screen)", st and top != "RelayAppScreen", {"card": c, "top": top})
        rest = c.get("rest") or [0, 0, 0, 0]
        r.check("3. the card rests as wide as the grid (wider than two S widgets' glass), above the tab bar", rest[2] >= fa.get("width", 0) * 2 and rest[3] > 300, rest)
        page = c.get("pageWidth"), c.get("pageHeight")
        r.check("3. the page is laid out at the card's size", page[0] == rest[2] and page[1] == rest[3], {"page": page, "rest": rest})
        time.sleep(0.8)
        js = x.js(app_id, "return [location.hash, window.relay && relay.presentation, document.documentElement.className]")
        r.check("3. the page knows it is in a card (route #a, relay.presentation card, html.relay-card)",
                isinstance(js, list) and js[0] == "#a" and js[1] == "card" and "relay-card" in (js[2] or ""), js)
        r.shot("layout-03-card.png", "Widget A expanded in place: the card over the dimmed tab", "layout")
        probe = (card_state().get("probe") or {}).get("open")
        print("  open probe:", probe)
        r.check("3. the open's frame probe recorded frames", bool(probe) and probe.get("frames", 0) > 5, probe)
        # 4
        d.tap(rest[0] + rest[2] // 2, max(60, rest[1] - 80))
        gone = wait_for(lambda: not card_up(), 6)
        r.check("4. a real tap on the dim collapses the card into the tile", gone)
        probe = (card_state().get("probe") or {}).get("close")
        print("  close probe:", probe)
        marks = card_state().get("lastMarks") or {}
        r.check("4. the close ran (close_done mark)", "close_done" in marks, marks)
        time.sleep(1.0)
        r.shot("layout-04-collapsed.png", "Collapsed back into the tile", "layout")
        tap_tile(f"widget:{app_id}/a:s")
        wait_for(lambda: card().get("state") == "open", 8)
        d.adb("shell", "input keyevent KEYCODE_BACK")
        gone = wait_for(lambda: not card_up(), 6)
        r.check("4. Back collapses the card", gone and x.state().get("top") != "RelayAppScreen")
        time.sleep(0.8)
        # 5
        tap_tile(f"widget:{app_id}/a:s")
        wait_for(lambda: card().get("state") == "open", 8)
        rest = card().get("rest") or rest
        cx = rest[0] + rest[2] // 2
        d.adb("shell", "input swipe %d %d %d %d 350" % (cx, rest[1] + 24, cx, rest[1] + int(rest[3] * 0.8)))
        gone = wait_for(lambda: not card_up(), 6)
        if gone:
            r.check("5. a real swipe down on the card's top band collapses it", gone)
        else:
            x.remote("card-swipe", fraction="0.6", release="1")
            gone = wait_for(lambda: not card_up(), 6)
            r.check("5. a swipe down collapses the card (the debug remote's swipe: the real one did not)", gone)
        time.sleep(0.8)
        # 6
        tap_tile(f"widget:{app_id}/a:s")
        wait_for(lambda: card().get("state") == "open", 8)
        time.sleep(0.6)
        loads_before = card().get("loads")
        fs = card().get("fullScreenRect")
        if fs:
            d.tap(fs[0] + fs[2] // 2, fs[1] + fs[3] // 2)
        else:
            x.remote("card-fullscreen")
        st = wait_for(lambda: (lambda s: s if s.get("top") == "RelayAppScreen" and s.get("open") == app_id else None)(x.state()), 10) or {}
        time.sleep(1.0)
        r.check("6. Full Screen (real tap) moves the card's app full screen (route #a)", bool(fs) and str(st.get("url", "")).endswith("#a"), {"url": st.get("url"), "rect": fs})
        r.check("6. no card left over the tab", not card_up())
        js = x.js(app_id, "return [window.relay && relay.presentation, document.documentElement.className, window.__pres]")
        loads_after = ((st or {}).get("screen") or {}).get("loads")
        # No reload: the page's own event log (which a reload would empty) ends with the card then the screen, and the
        # screen's page counts the same loads as the card's did.
        r.check("6. the same page (no reload): relay.presentation screen, events card then screen, no relay-card class, same load count",
                isinstance(js, list) and js[0] == "screen" and "relay-card" not in (js[1] or "") and (js[2] or [])[-2:] == ["card", "screen"]
                and loads_before is not None and loads_after == loads_before, {"js": js, "loadsBefore": loads_before, "loadsAfter": loads_after})
        r.shot("layout-06-fullscreen.png", "Full screen from the card (the same page)", "layout")
        close_app(app_id)
        last = (x.state().get("morph") or {}).get("last") or {}
        r.check("6. closing it morphs back into the tile", "close_done" in last, last)
        # 7
        x.remote("tab-scroll", y="0")
        time.sleep(1.0)
        tap_tile(f"app:{app_id}")
        st = wait_for(lambda: (lambda s: s if s.get("top") == "RelayAppScreen" else None)(x.state()), 8)
        r.check("7. a real tap on the icon opens the app full screen", bool(st) and not card_up())
        close_app(app_id)
        # 8
        time.sleep(3.0)
        status, got = bot("GET", f"/v1/layout?user_id={a.user}")
        r.check("8. the bot's GET lists the tiles it can place", status == 200 and any(t_.get("widget") == "a" for t_ in got.get("tiles", [])), {"status": status})
        body = {"user_id": a.user, "channel_id": a.channel,
                "tiles": [{"tile": "widget", "app": app_id, "widget": "b"}, {"tile": "widget", "app": app_id, "widget": "a", "size": "m"}, {"tile": "browser"}],
                "hidden": [{"tile": "app", "app": app_id}] + ([{"tile": "widget", "app": pulse_id, "widget": "x"}] if pulse_id else [])}
        named = {(t_.get("tile"), t_.get("app"), t_.get("widget")) for t_ in body["tiles"] + body["hidden"]}
        android_devs = [d_ for d_ in (got.get("devices") or []) if d_.get("platform") == "android"] or (got.get("devices") or [{}])
        shown_now = [t_ for t_ in (android_devs[0].get("tiles") or []) if t_.get("tile") != "browser"]
        for t_ in shown_now:
            key = (t_.get("tile"), t_.get("app"), t_.get("widget"))
            if key not in named:
                body["tiles"].append({k: t_[k] for k in ("tile", "app", "widget", "size") if t_.get(k)})
                named.add(key)
        for t_ in got.get("tiles", []):
            if t_.get("tile") != "browser" and (t_.get("tile"), t_.get("app"), t_.get("widget")) not in named:
                body["hidden"].append({k: t_[k] for k in ("tile", "app", "widget") if t_.get(k)})
                named.add((t_.get("tile"), t_.get("app"), t_.get("widget")))
        status, res = bot("PUT", "/v1/layout", body)
        rev = (res.get("layout") or {}).get("rev")
        r.check("8. PUT /v1/layout: a new revision", status == 200 and rev, {"status": status, "res": res})
        want = [f"widget:{app_id}/b:s", f"widget:{app_id}/a:m", "browser"]
        lay = wait_for(lambda: (lambda l: l if l[:3] == want else None)(layout_now()), 12) or layout_now()
        r.check("8. the device applied it: its order, M size, the Browser where it was placed", lay[:3] == want, lay[:5])
        r.check("8. hidden: the icon and the widget-only app's widget are gone", f"app:{app_id}" not in lay and (not pulse_id or f"widget:{pulse_id}/x:s" not in lay), lay)
        st = x.state()
        applied = [b_ for b_ in st.get("botLayouts", []) if b_.get("rev") == rev]
        r.check("8. applied once (state botLayouts), not changed", applied and applied[0].get("applied") == rev and st.get("layoutChanged") is False, st.get("botLayouts"))
        x.remote("tab-scroll", y="0")
        time.sleep(1.5)
        r.shot("layout-08-bot-layout.png", "After the bot's layout: B, A (medium), the Browser; the icon hidden", "layout")
        time.sleep(3.0)
        status, got = bot("GET", f"/v1/layout?user_id={a.user}")
        devs = [d_ for d_ in (got.get("devices") or []) if d_.get("platform") == "android"] or (got.get("devices") or [{}])
        dev = devs[0]
        r.check("8. the device reported its tab (the bot reads it back)", [f"{t_.get('tile')}:{t_.get('app', '')}/{t_.get('widget', '')}" for t_ in dev.get("tiles", [])][:2]
                == [f"widget:{app_id}/b", f"widget:{app_id}/a"], str(dev)[:400])
        # 9
        x.remote("tab-scroll", y="0")
        time.sleep(1.0)
        f = tiles().get(f"widget:{app_id}/a:m")
        moved = False
        if f:
            d.long_press(f["cx"], f["cy"], 900)
            time.sleep(0.8)
            items = [i.get("text") for i in (x.ui().get("menu") or [])]
            r.check("9. the widget's menu has Tap Opens and Move to Top", "Tap Opens" in items and "Move to Top" in items, items)
            r.shot("layout-09-widget-menu.png", "The widget's menu: Tap Opens, Move to Top, Remove Widget, …", "layout")
            moved = x.tap_menu_item("Move to Top")
            if not moved:
                d.adb("shell", "input keyevent KEYCODE_BACK")
            time.sleep(1.5)
        lay = layout_now()
        # The bot placed the Browser third: the top is the very first place (after the Browser only while it is first).
        r.check("9. the person's Move to Top (real taps) puts A first", moved and lay[:1] == [f"widget:{app_id}/a:m"], lay[:4])
        x.remote("pull")
        time.sleep(1.0)
        st = x.state()
        lay = st.get("layout", [])
        r.check("9. it stays through a pull; layoutChanged (per bot too)", lay[:1] == [f"widget:{app_id}/a:m"]
                and st.get("layoutChanged") is True and any((st.get("layoutChangedBy") or {}).values()), {"layout": lay[:4], "by": st.get("layoutChangedBy")})
        time.sleep(3.0)
        status, got = bot("GET", f"/v1/layout?user_id={a.user}")
        devs = [d_ for d_ in (got.get("devices") or []) if d_.get("platform") == "android"] or (got.get("devices") or [{}])
        r.check("9. the bot sees the person changed it", devs[0].get("changed_by_person") is True or devs[0].get("changed") is True, str(devs[0])[:300])
        # 10
        body2 = dict(body)
        body2["tiles"] = [{"tile": "browser"}, {"tile": "widget", "app": app_id, "widget": "b"}, {"tile": "app", "app": app_id}] + body["tiles"][3:]
        body2["hidden"] = [h for h in body["hidden"] if h.get("tile") != "app" or h.get("app") != app_id] + [{"tile": "widget", "app": app_id, "widget": "a"}]
        status, res = bot("PUT", "/v1/layout", body2)
        want = ["browser", f"widget:{app_id}/b:s", f"app:{app_id}"]
        lay = wait_for(lambda: (lambda l: l if l[:3] == want else None)(layout_now()), 12) or layout_now()
        r.check("10. the bot's next revision wins again (A hidden, the icon back)", status == 200 and lay[:3] == want and f"widget:{app_id}/a:m" not in lay, {"status": status, "layout": lay[:5]})
        st = x.state()
        r.check("10. not changed after it", st.get("layoutChanged") is False, st.get("layoutChangedBy"))
        # 11
        status, _ = x.api("PATCH", f"/{app_id}", {"open_mode": "fullscreen"})
        m = wait_for(lambda: (lambda mm: mm if mm.get("botOpenMode") == "fullscreen" else None)((x.state().get("manifests") or {}).get(app_id, {})), 12) or {}
        r.check("11. PATCH open_mode fullscreen reaches the device", status == 200 and m.get("openMode") == "fullscreen", {"status": status, "m": m})
        x.remote("tab-scroll", y="0")
        time.sleep(1.0)
        tap_tile(f"widget:{app_id}/b:s")
        st = wait_for(lambda: (lambda s: s if s.get("top") == "RelayAppScreen" else None)(x.state()), 8)
        r.check("11. a widget tap now opens full screen", bool(st) and not card_up(), (st or {}).get("url"))
        close_app(app_id)
        res = x.remote("open-mode", app=app_id, value="card")
        r.check("11. the person's Tap Opens ▸ Card wins on the device", (res.get("extra") or {}).get("openMode") == "expand", res)
        tap_tile(f"widget:{app_id}/b:s")
        up = wait_for(lambda: card().get("state") == "open", 8)
        r.check("11. …a widget tap expands again", up)
        x.remote("card-collapse")
        wait_for(lambda: not card_up(), 6)
        status, _ = x.api("PATCH", f"/{app_id}", {"open_mode": "expand"})
        m = wait_for(lambda: (lambda mm: mm if mm.get("botOpenMode") == "expand" else None)((x.state().get("manifests") or {}).get(app_id, {})), 12) or {}
        r.check("11. a changed record value drops the person's choice", m.get("openModeChoice") == "", m)
        status, _ = x.api("PATCH", f"/{app_id}", {"open_mode": None})
        # The agent's app_open while the card is up: the card goes full screen (one view of the app).
        tap_tile(f"widget:{app_id}/b:s")
        wait_for(lambda: card().get("state") == "open", 8)
        x.remote("open", app=app_id)
        st = wait_for(lambda: (lambda s: s if s.get("top") == "RelayAppScreen" else None)(x.state()), 8)
        # The card's dim stays until the morph has covered the tab, then the card goes.
        gone = wait_for(lambda: not card_up(), 4)
        r.check("11. open (app_open's path) on an app whose card is up promotes the card", bool(st) and gone and (st or {}).get("screens") == 1, {"screens": (st or {}).get("screens"), "cardGone": gone})
        close_app(app_id)
        layout_targets(r, x, d, a, app_id, body2, bot, wait_for, layout_now, tiles, card, card_up, close_app)
    finally:
        x.remote("card-slow", factor="1", motion="auto")
        # Back to a plain arrangement for the person: a revision for all devices removes the per-device ones.
        try:
            reset = dict(body2)
            reset.update({"target": "all", "widgets_first": False})
            bot("PUT", "/v1/layout", reset)
        except Exception:
            pass
        status, _ = x.api("DELETE", f"/{app_id}")
        gone = wait_for(lambda: not any(app_id in i for i in layout_now()), 10)
        r.check("11. delete smoke-cards: every tile is gone", status == 200 and gone, status)
        if pulse_id:
            x.api("DELETE", f"/{pulse_id}")
    return r.finish("layout")


def layout_targets(r, x, d, a, app_id, body, bot, wait_for, layout_now, tiles, card, card_up, close_app):
    """--layout 12-16 (docs relay-apps-layout.md §2b, plugin 0.12.1): a screen per device.
      12. the device reports its screen (form, size class, portrait dp, model); a revision for the other form is not applied
      13. a revision for this device (device:<own id>) is applied: its order
      14. per-device open_modes only (tiles kept): the widget opens full screen, the arrangement stays
      15. widgets_first: the tab shows widgets first, then icons
      16. POST /v1/layout/generate for this device: a generated revision is applied"""
    st = x.state()
    dev = st.get("device") or {}
    dev_id, form = dev.get("id"), dev.get("form")
    other = "tablet" if form == "phone" else "phone"
    r.check("12. state.device: id, form, size class, portrait screen, model", dev_id and form in ("phone", "tablet") and dev.get("sizeClass") in ("compact", "regular")
            and 0 < dev.get("screenW", 0) <= dev.get("screenH", 0) and dev.get("model"), dev)
    time.sleep(3.0)
    status, got = bot("GET", f"/v1/layout?user_id={a.user}")
    mine = next((d_ for d_ in (got.get("devices") or []) if d_.get("device") == dev_id), {})
    r.check("12. the bot sees this device's form, size class, screen and model", mine.get("form") == form and mine.get("size_class") == dev.get("sizeClass")
            and (mine.get("screen") or {}).get("w") == dev.get("screenW") and mine.get("model") == dev.get("model"), str(mine)[:300])

    def put(target, **extra):
        b = dict(body)
        b["target"] = target
        b.update(extra)
        for k in [k for k, v in extra.items() if v is None]:
            b.pop(k, None)
        return bot("PUT", "/v1/layout", b)

    before = layout_now()
    reordered = [body["tiles"][2], body["tiles"][0], body["tiles"][1]] + body["tiles"][3:]
    status, res = put(other, tiles=reordered)
    rev_other = (res.get("layout") or {}).get("rev")
    r.check(f"12. PUT a revision for the other form ({other})", status == 200 and rev_other, {"status": status, "res": str(res)[:300]})
    time.sleep(5.0)
    st = x.state()
    eff = st.get("effectiveRevs") or {}
    r.check(f"12. …it is not applied here (the order stays, not the effective revision)", layout_now()[:3] == before[:3] and rev_other not in eff.values(),
            {"before": before[:3], "now": layout_now()[:3], "effective": eff})
    # 13
    status, res = put("device:" + dev_id, tiles=reordered)
    rev_mine = (res.get("layout") or {}).get("rev")
    want = [f"app:{app_id}", "browser", f"widget:{app_id}/b:s"]
    lay = wait_for(lambda: (lambda l: l if l[:3] == want else None)(layout_now()), 12) or layout_now()
    st = x.state()
    r.check("13. a revision for this device (device:<own id>) is applied: its order, the effective revision",
            status == 200 and lay[:3] == want and rev_mine in (st.get("effectiveRevs") or {}).values(), {"status": status, "layout": lay[:4], "effective": st.get("effectiveRevs")})
    r.shot("layout-13-device.png", "A revision for this device: its own order", "layout")
    # 14
    b = {"user_id": a.user, "channel_id": a.channel, "target": "device:" + dev_id, "open_modes": {app_id: "fullscreen"}}
    status, res = bot("PUT", "/v1/layout", b)
    m = wait_for(lambda: (lambda mm: mm if mm.get("layoutOpenMode") == "fullscreen" else None)((x.state().get("manifests") or {}).get(app_id, {})), 12) or {}
    r.check("14. per-device open_modes only (tiles kept): the open mode on this device, the arrangement stays",
            status == 200 and m.get("openMode") == "fullscreen" and layout_now()[:3] == want, {"status": status, "m": m, "layout": layout_now()[:3], "res": str(res)[:200]})
    x.remote("tab-scroll", y="0")
    time.sleep(1.0)
    f = tiles().get(f"widget:{app_id}/b:s")
    if f:
        d.tap(f["cx"], f["cy"])
    st = wait_for(lambda: (lambda s_: s_ if s_.get("top") == "RelayAppScreen" else None)(x.state()), 8)
    r.check("14. …a widget tap opens the app full screen", bool(st) and not card_up(), (st or {}).get("url"))
    close_app(app_id)
    # 15
    b = {"user_id": a.user, "channel_id": a.channel, "target": "device:" + dev_id, "open_modes": {app_id: "expand"}, "widgets_first": True}
    status, res = bot("PUT", "/v1/layout", b)
    st = wait_for(lambda: (lambda s_: s_ if s_.get("widgetsFirst") is True else None)(x.state()), 12) or x.state()
    shown = st.get("shownLayout", [])
    first_icon = next((i for i, n in enumerate(shown) if not n.startswith("widget:")), len(shown))
    r.check("15. widgets_first: the tab shows every widget first, then the icons", status == 200 and st.get("widgetsFirst") is True
            and all(n.startswith("widget:") for n in shown[:first_icon]) and not any(n.startswith("widget:") for n in shown[first_icon:]),
            {"status": status, "shown": shown[:8]})
    x.remote("tab-scroll", y="0")
    time.sleep(1.5)
    r.shot("layout-15-widgets-first.png", "widgets_first: widgets first, then icons", "layout")
    # 16
    status, res = bot("POST", "/v1/layout/generate", {"user_id": a.user, "channel_id": a.channel, "target": "device:" + dev_id})
    rev_gen = (res.get("layout") or {}).get("rev") or res.get("rev")
    gen = wait_for(lambda: next((l_ for l_ in x.state().get("botLayouts", []) if l_.get("generated") and l_.get("applied") == l_.get("rev")), None), 12)
    r.check("16. POST /v1/layout/generate for this device: a generated revision, applied here", status == 200 and gen, {"status": status, "res": str(res)[:300], "gen": gen, "rev": rev_gen})
