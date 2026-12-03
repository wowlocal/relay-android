#!/usr/bin/env python3
"""The iOS offscreen review's eight bug classes, probed on Relay for Android's offscreen build (docs/relay/
AGENT-OFFSCREEN.md "iOS review probes"): a scripted bot (the plugin's REST, contract v2) and the person's real taps,
swipes and keys (`adb shell input`) on emulator-5554; the debug remote reads state and stands in only where noted.

    RELAY_BROWSER_MM_TOKEN_FILE=<bot token file> Tools/relay-agent-review-probes.py --user <person> --channel <DM> \\
        --shots DIR [--only 1,2,3] [--base http://127.0.0.1:8890]

Needs Tools/relay-agent-testpage/serve.py on --base's port (`adb reverse` of it): review.html pings /ping every
500 ms, so a page that keeps running shows in /pings even when nothing can ask it.

  1 file chooser   a script's f.click() and the bot's click on a staged page: refused, the bot told; the watched page
                   and the person's own browser still get the system picker (real taps)
  2 leaked pages   a staged stack (page + popup) after close, Stop (pill, notification, bar), Stop and Forget, idle
                   close, offscreen off, a crash: no page keeps pinging, the stage is empty, none comes back
  3 mid-unwatch    commands sent while the page is in transit (`op=unwatch-hold`): the same page, no no_browser;
                   Stop in transit leaves nothing on the stage
  4 keep-awake     Stop (pill, notification, bar, debug) during a running command, and the page's own errors: every
                   hold released at once (screen, wake lock, service, forceVisible), Android's own view included
  5 crashes        a staged page's renderer dies (`op=renderer-kill`): closed, no reload (loads counted), the person's
                   pages show "This page stopped" and Reload brings them back (real taps)
  6 card           the permission card before any page: a swipe up keeps it, Relay in the background gets a
                   notification that brings it back, answered by a real tap
  7 typing         the person's real keys while the bot types (watched, taken over, staged with the chat's composer)
  8 deny           Web Audio, media, vibration, fullscreen, notifications, location, camera on a staged page

Writes review-<item>-checks.json / -log.json and index.json to --shots. Leaves offscreen on, input auto, holds default.
"""
import argparse, importlib.util, json, os, re, sys, time, urllib.request

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
spec = importlib.util.spec_from_file_location("smoke", os.path.join(HERE, "relay-agent-browser-smoke.py"))
smoke = importlib.util.module_from_spec(spec)
spec.loader.exec_module(smoke)
spec2 = importlib.util.spec_from_file_location("offscreen", os.path.join(HERE, "relay-agent-offscreen.py"))
offscreen = importlib.util.module_from_spec(spec2)
spec2.loader.exec_module(offscreen)
import relay_agent_modes as modes  # noqa: E402
import relay_agent_o2o3 as o23  # noqa: E402

PKG = smoke.PACKAGE


class Run(modes.Run):
    def __init__(self, a):
        base = os.environ.get("RELAY_BROWSER_MM_URL", "http://127.0.0.1:8065")
        super().__init__(a, smoke, smoke.Device(a.serial), base, smoke.token_from_env())
        self.item = ""
        # Ids are unique per run: the test server keeps every ping it got since it started.
        self.sfx = a.sfx

    def check(self, label, ok, detail=""):
        return super().check(self.item + " " + label, ok, detail)

    # The test page and its server.
    def page(self, pid, name="review.html"):
        return "%s/%s?id=%s%s" % (self.a.base, name, pid, self.sfx)

    def pings(self, pid):
        try:
            full = pid[:-6] + self.sfx + "-popup" if pid.endswith("-popup") else pid + self.sfx
            with urllib.request.urlopen("%s/pings?id=%s" % (self.a.base, full), timeout=5) as resp:
                return json.loads(resp.read())
        except Exception:
            return []

    def loads(self, pid):
        """Distinct page loads that pinged under this id (each load has its own id in `v`)."""
        return sorted({p.get("v", "").split("-")[-1] for p in self.pings(pid) if "-" in p.get("v", "")})

    def rates(self, ids, seconds=4.0):
        before = {i: len(self.pings(i)) for i in ids}
        time.sleep(seconds)
        return {i: len(self.pings(i)) - before[i] for i in ids}

    def review(self, which="agent"):
        v = self.d.js("return probeReview()", which=which)
        return v if isinstance(v, dict) else {}

    def stage(self):
        return (self.d.remote("stage").get("extra") or {}).get("stage") or {}

    def awake(self):
        return (self.d.remote("keep-awake").get("extra") or {}).get("keepAwake") or {}

    def idx(self, needle):
        return smoke.find(self.step("snapshot", {"full": True}, quiet=True).get("observation") or "", needle)

    def click(self, needle, quiet=False):
        i = self.idx(needle)
        if i is None:
            return {"ok": False, "error": "not found: " + needle}
        return self.step("click", {"index": i}, quiet=quiet)

    def dialogs(self, res):
        return (res.get("dialogs") or []) + (self.step("status", quiet=True).get("dialogs") or [])

    def open_review(self, pid, answer="allow", name="review.html"):
        prompted, res = self.open_page(self.page(pid, name), answer=answer)
        for _ in range(20):
            if self.review().get("loadId"):
                break
            time.sleep(0.4)
        return res

    # The person.
    def relay_front(self):
        return PKG in offscreen.focus(self.d)

    def back_to_relay(self):
        if not self.relay_front():
            print("  Relay is not in front: relaunched with am start")
            self.d.launch()
            time.sleep(2.5)

    def tap_css(self, elid, which="agent"):
        """A real tap on the page's element: its centre (CSS px x devicePixelRatio) on the shown WebView's screen rect."""
        pos = self.d.js("const e = document.getElementById('%s'); e.scrollIntoView({block: 'center'}); const b = e.getBoundingClientRect(); "
                        "return {x: b.left + b.width / 2, y: b.top + b.height / 2, dpr: devicePixelRatio};" % elid, which=which)
        rect = self.d.remote("screen-rect").get("extra") or {}
        if not isinstance(pos, dict) or "x" not in rect:
            return False
        self.d.tap(rect["x"] + pos["x"] * pos["dpr"], rect["y"] + pos["y"] * pos["dpr"])
        return True

    def reset(self):
        d = self.d
        d.remote("input", mode="auto")
        d.remote("unwatch-hold", ms="0")
        d.remote("idle-close", s="default")
        if not (d.remote("offscreen").get("extra") or {}).get("offscreen"):
            d.remote("offscreen", on="1")
        d.remote("stop")
        time.sleep(0.6)
        d.remote("stage-close")
        for _ in range(4):
            st = d.state()
            if not st.get("browsersShown") and not st.get("browsersMinimized"):
                break
            if st.get("browsersMinimized") and not st.get("browsersShown"):
                d.remote("maximize")
                time.sleep(1.5)
            d.remote("close-browser")
            time.sleep(1.2)
        self.back_to_relay()
        o23.open_dm(self)


def holds_released(ka):
    return (not ka.get("screenOn") and not ka.get("wakeLockHeld") and not ka.get("serviceRunning")
            and not ka.get("forceVisiblePages") and not ka.get("agentWebViewsForced") and ka.get("state") == "IDLE")


def holds_summary(ka):
    return {k: ka.get(k) for k in ("state", "reason", "screenOn", "wakeLockHeld", "serviceRunning", "forceVisiblePages", "agentWebViewsForced")}


def system_holds(d):
    """What Android itself holds for Relay: the wake lock, the service, the screen flag (independent of the app's state)."""
    power = d.adb("shell", "dumpsys power")
    # Only the wake locks held now (the dump's history lists every ACQ/REL of the day too).
    held = power.split("Wake Locks: size=", 1)[1].split("\n\n", 1)[0] if "Wake Locks: size=" in power else ""
    power = held
    services = d.adb("shell", "dumpsys activity services %s/org.telegram.relay.agent.RelayAgentService" % PKG)
    return {"wakeLock": "relay:agent" in power, "service": "RelayAgentService" in services and "ServiceRecord" in services}


# MARK: 1. The file chooser

def p1_file(r):
    r.item = "[1]"
    d = r.d
    r.reset()
    res = r.open_review("file")
    r.check("open review.html on the stage", res.get("ok") and d.state().get("placement") == "staged", res.get("error"))
    f0, w0 = offscreen.focus(d), offscreen.windows(d)
    res = r.click("Choose a file")
    time.sleep(1.2)
    dl = r.dialogs(res)
    rv = r.review()
    r.check("a: the bot's (synthetic) click runs the page's f.click(): no picker, nothing on the person's screen",
            offscreen.focus(d) == f0 and offscreen.windows(d) == w0 and (rv.get("results") or {}).get("pickjs") == "clicked",
            {"dialogs": dl, "results": rv.get("results"), "focus": offscreen.focus(d)})
    d.remote("input", mode="native")
    res = r.click("Choose a file")
    time.sleep(1.5)
    dl = r.dialogs(res)
    rv = r.review()
    r.check("b: a native click (user activation) then the script's f.click(): onShowFileChooser refused, the bot told (dialogs)",
            any("file picker cancelled" in x for x in dl) and offscreen.focus(d) == f0 and offscreen.windows(d) == w0,
            {"dialogs": dl, "pickjsActive": (rv.get("results") or {}).get("pickjsActive"), "focus": offscreen.focus(d), "input": d.state().get("lastInput")})
    res = r.click("type=file")
    time.sleep(1.2)
    dl = r.dialogs(res)
    r.check("c: the bot's click on the file input itself (native mode): never a native tap on a staged picker, nothing shown",
            offscreen.focus(d) == f0 and offscreen.windows(d) == w0 and d.state().get("lastInput") == "synthetic",
            {"dialogs": dl, "input": d.state().get("lastInput"), "focus": offscreen.focus(d)})
    d.remote("input", mode="auto")
    r.shot("p1-01-chat-after-file-probes.png", "[1] bob's DM after the staged page's script and the bot tried the file chooser three times: nothing shown", "file")
    # The watched page: the person's real tap opens the system picker.
    d.remote("watch")
    time.sleep(1.5)
    r.tap_css("file")
    time.sleep(3.0)
    fc = offscreen.focus(d)
    r.check("d: watched: the person's real tap on the file input opens the system picker", PKG not in fc, fc)
    r.shot("p1-02-watched-picker.png", "[1] the watched agent page: the person's own tap on the file input opens Android's picker", "file")
    d.adb("shell", "input keyevent 4")
    time.sleep(2.0)
    r.back_to_relay()
    d.remote("unwatch")
    time.sleep(1.2)
    # The person's own browser.
    d.remote("browse", url=r.page("person-file"))
    time.sleep(4.0)
    r.tap_css("file", which="top")
    time.sleep(3.0)
    fc = offscreen.focus(d)
    r.check("e: the person's own browser: their tap on the file input opens the system picker", PKG not in fc, fc)
    r.shot("p1-03-person-picker.png", "[1] the person's own browser: their tap on the file input opens Android's picker", "file")
    d.adb("shell", "input keyevent 4")
    time.sleep(2.0)
    r.back_to_relay()
    d.remote("close-browser")
    time.sleep(1.0)
    r.step("close")
    return r.finish("review-1-file")


# MARK: 2. Leaked pages

def build_stack(r, pid, label):
    res = r.open_review(pid)
    r.d.remote("input", mode="auto")
    res2 = r.click("Open a window", quiet=True)
    time.sleep(2.5)
    st = r.stage()
    ents = st.get("entries") or []
    rates = r.rates([pid, pid + "-popup"], 3.0)
    ok = res.get("ok") and len(ents) == 2 and ents[1].get("popup") and all(v > 0 for v in rates.values())
    r.check("%s: a staged stack (the page and its popup), both running" % label, ok,
            {"entries": [(e.get("placement"), e.get("popup")) for e in ents], "pings3s": rates, "click": res2.get("ok")})
    return ok


def check_gone(r, pid, label, released=False):
    time.sleep(3.0)
    st = r.stage()
    rates = r.rates([pid, pid + "-popup"], 4.0)
    if not released:
        r.check("%s: no page of the stack keeps running JS (pings in 4 s)" % label, all(v == 0 for v in rates.values()), rates)
    r.check("%s: the stage is empty (no entry, no view left in the holder)" % label,
            not st.get("entries") and st.get("holderChildren") == 0 and st.get("holderOrphans") == 0,
            {"entries": [(e.get("placement"), e.get("popup"), e.get("url")) for e in st.get("entries") or []],
             "holderChildren": st.get("holderChildren"), "orphans": st.get("holderOrphans")})
    with smoke.ConsentAnswerer(r.d):
        res = r.step("snapshot", timeout=60)
    r.check("%s: the bot's next command finds no page: the old one never comes back" % label,
            res.get("error") == "no_browser" and pid not in str(res.get("url") or ""), (res.get("error"), res.get("url")))
    return rates


def menu_pick(r, title_part):
    p = o23.pv(r.d)
    if not p.get("pillRect"):
        return False
    pr = p["pillRect"]
    r.d.long_press(pr["cx"], pr["cy"], 900)
    time.sleep(1.2)
    items = (o23.pv(r.d).get("menu") or {}).get("items") or []
    it = next((i for i in items if title_part.lower() in (i.get("title") or "").lower()), None)
    if not it or not it.get("rect"):
        return False
    o23.tap(r, it["rect"])
    return True


def p2_leaks(r, only=None):
    r.item = "[2]"
    d = r.d
    paths = only or ["close", "pill-stop", "notification-stop", "forget", "idle", "offscreen-off", "crash", "bar-stop-watched"]
    for path in paths:
        r.reset()
        pid = "leak-" + path
        print("\n--- [2] " + path)
        if path == "forget":
            r.open_page(r.page(pid), answer="allow-always")
        if not build_stack(r, pid, path):
            continue
        if path == "close":
            res = r.step("close")
            r.check("close: answered", res.get("ok"), res.get("error"))
        elif path == "pill-stop":
            r.check("pill-stop: Stop from the pill's menu (real touch and hold, real tap)", menu_pick(r, "Stop "))
        elif path == "forget":
            r.check("forget: Stop and Forget Permission from the pill's menu (real taps)", menu_pick(r, "Forget"))
        elif path == "notification-stop":
            ok = o23.shade_tap_action(d, "is browsing", "Stop")
            r.check("notification-stop: Stop in the notification (real tap in the shade)", ok)
            d.adb("shell", "cmd statusbar collapse")
            time.sleep(1.0)
            r.back_to_relay()
        elif path == "idle":
            d.remote("idle-close", s="12")
            time.sleep(22)
            r.check("idle: the session closed its page after 12 s without a command", d.state().get("placement") in (None, "", "closed", "none"), d.state().get("placement"))
        elif path == "offscreen-off":
            d.remote("offscreen", on="0")
            time.sleep(2.0)
            st = r.stage()
            rates = r.rates([pid, pid + "-popup"], 4.0)
            r.check("offscreen-off: the switch released the stack (nothing staged keeps running)",
                    all(v == 0 for v in rates.values()) and not st.get("entries") and st.get("holderOrphans") == 0,
                    {"rates": rates, "entries": [(e.get("placement"), e.get("popup")) for e in st.get("entries") or []], "orphans": st.get("holderOrphans")})
            d.remote("offscreen", on="1")
        elif path == "crash":
            d.remote("renderer-kill", which="agent")
            time.sleep(2.0)
        elif path == "bar-stop-watched":
            d.remote("watch")
            time.sleep(1.5)
            bar = (d.remote("ui").get("extra") or {}).get("barRects") or {}
            ok = bool(bar.get("stop"))
            if ok:
                o23.tap(r, bar["stop"])
            r.check("bar-stop-watched: Stop on the bar of the watched popup (real tap)", ok, list(bar.keys()))
            time.sleep(2.0)
            st = d.state()
            r.check("bar-stop-watched: the watched pages stay as the person's browser, nothing on the stage",
                    not (st.get("stage") or {}).get("entries") and st.get("browsersShown", 0) >= 1 and (r.stage().get("holderOrphans") == 0),
                    {"shown": st.get("browsersShown"), "entries": (st.get("stage") or {}).get("entries")})
            check_gone(r, pid, path, released=True)
            for _ in range(3):
                if not d.state().get("browsersShown"):
                    break
                d.remote("close-browser")
                time.sleep(1.5)
            rates = r.rates([pid, pid + "-popup"], 4.0)
            r.check("bar-stop-watched: once the person closes those browsers nothing pings", all(v == 0 for v in rates.values()), rates)
            continue
        if path != "offscreen-off":
            check_gone(r, pid, path)
        if path in ("pill-stop", "close"):
            r.shot("p2-%s-chat.png" % path, "[2] after %s: bob's DM, no pill, nothing staged" % path, "leaks")
    d.remote("idle-close", s="default")
    return r.finish("review-2-leaks")


# MARK: 3. A command while the page is in transit

def p3_transit(r):
    r.item = "[3]"
    d = r.d
    r.reset()
    res = r.open_review("transit")
    load = r.review().get("loadId")
    d.remote("watch")
    time.sleep(1.5)
    d.remote("unwatch-hold", ms="2500")
    t0 = time.time()
    d.remote("unwatch")
    held = r.stage()
    ent = (held.get("entries") or [{}])[0]
    r.check("the page is in transit (unwatching, still placed watched)", ent.get("unwatching") is True, {k: ent.get(k) for k in ("placement", "unwatching")})
    out = []
    for action, args in (("snapshot", None), ("type", "field"), ("screenshot", None), ("click", "tone")):
        a = args
        if action == "type":
            i = smoke.find(out[0][1].get("observation") or "", "Bot field") if out else None
            a = {"index": i, "text": "in transit"}
        elif action == "click":
            i = smoke.find(out[0][1].get("observation") or "", "Play a tone") if out else None
            a = {"index": i}
        sent = time.time() - t0
        res = r.step(action, a)
        out.append((action, res, round(sent, 2), round(time.time() - t0, 2)))
    st = d.state()
    rv = r.review()
    for action, res, sent, done in out:
        r.check("%s sent %.1f s into the transit: answered on the same page (no no_browser)" % (action, sent),
                res.get("ok") and res.get("error") != "no_browser", {"error": res.get("error"), "doneAt": done, "url": res.get("url")})
    first = out[0]
    r.check("the first command waited for the placement to settle (answered after the 2.5 s transit)", first[3] >= 2.2, {"sentAt": first[2], "doneAt": first[3]})
    r.check("the same page all along (one load, the bot's text in its field), staged at the end",
            rv.get("loadId") == load and rv.get("field") == "in transit" and st.get("placement") == "staged",
            {"load": (load, rv.get("loadId")), "field": rv.get("field"), "placement": st.get("placement")})
    img = next((x[1] for x in out if x[0] == "screenshot"), {})
    r.check("the screenshot is the page (staged draw), not the chat", img.get("ok") and img.get("image_saved"), img.get("image_saved"))
    # Stop while in transit: nothing may stay on the stage.
    d.remote("watch")
    time.sleep(1.5)
    d.remote("unwatch")
    time.sleep(0.5)
    d.remote("stop")
    time.sleep(5.0)
    st = r.stage()
    rates = r.rates(["transit"], 3.0)
    r.check("Stop during the transit: nothing left on the stage, the page does not keep running",
            not st.get("entries") and st.get("holderChildren") == 0 and rates["transit"] == 0 and not d.state().get("browsersShown"),
            {"entries": st.get("entries"), "holderChildren": st.get("holderChildren"), "orphans": st.get("holderOrphans"), "pings": rates, "shown": d.state().get("browsersShown")})
    d.remote("unwatch-hold", ms="0")
    return r.finish("review-3-transit")


# MARK: 4. Keep-awake after Stop during a running command

def p4_awake(r):
    r.item = "[4]"
    d = r.d
    methods = ["pill", "notification", "bar", "debug"]
    for m in methods:
        r.reset()
        res = r.open_review("awake-" + m)
        pending = modes.background(lambda: r.step("wait", {"seconds": 20}, timeout=60))
        time.sleep(2.5)
        ka = r.awake()
        r.check("%s: a 20 s command runs: WORKING with screen, wake lock, service, forceVisible" % m,
                ka.get("state") == "WORKING" and ka.get("wakeLockHeld") and ka.get("serviceRunning") and ka.get("forceVisiblePages"), holds_summary(ka))
        if m == "pill":
            ok = menu_pick(r, "Stop ")
        elif m == "notification":
            ok = o23.shade_tap_action(d, "is browsing", "Stop")
            d.adb("shell", "cmd statusbar collapse")
        elif m == "bar":
            d.remote("watch")
            time.sleep(1.2)
            bar = (d.remote("ui").get("extra") or {}).get("barRects") or {}
            ok = bool(bar.get("stop"))
            if ok:
                o23.tap(r, bar["stop"])
        else:
            ok = d.remote("stop").get("ok")
        t0 = time.time()
        r.check("%s: Stop pressed while the command runs" % m, ok)
        released_at = None
        while time.time() - t0 < 8:
            ka = r.awake()
            if holds_released(ka):
                released_at = round(time.time() - t0, 2)
                break
            time.sleep(0.3)
        sysh = system_holds(d)
        r.check("%s: every hold released at once (≤ 2 s), not at the idle gap" % m, released_at is not None and released_at <= 2.0,
                {"after": released_at, "holds": holds_summary(ka)})
        r.check("%s: Android agrees: no relay:agent wake lock, no agent service" % m, not sysh["wakeLock"] and not sysh["service"], sysh)
        res = pending.join(60)
        r.check("%s: the running command ended early (Stop reached it)" % m, res.get("_seconds", 99) < 19 or "stopped" in str(res.get("outcome", "")) or res.get("error"),
                {"seconds": res.get("_seconds"), "outcome": res.get("outcome"), "error": res.get("error")})
        time.sleep(1.5)
        ka = r.awake()
        r.check("%s: still released after the command's result (nothing re-acquired)" % m, holds_released(ka), holds_summary(ka))
        if m == "pill":
            r.shot("p4-pill-stop-chat.png", "[4] right after Stop from the pill during a 20 s command: no pill, no ongoing notification, screen hold gone", "awake")
        r.back_to_relay()
        for _ in range(2):
            if d.state().get("browsersShown"):
                d.remote("close-browser")
                time.sleep(1.2)
    # Command errors that end the run.
    r.reset()
    r.open_review("awake-errors")
    ka = r.awake()
    res = r.step("click", {"index": 9999})
    ka2 = r.awake()
    r.check("a recoverable error (index not in view) keeps the run (the bot carries on): documented", res.get("error") and ka2.get("state") == "WORKING",
            {"error": res.get("error"), "state": ka2.get("state")})
    d.remote("renderer-kill", which="agent")
    time.sleep(1.5)
    res = r.step("snapshot")
    ka = r.awake()
    r.check("the page crashed (renderer gone): the next result errs and every hold is released", res.get("error") and holds_released(ka),
            {"error": res.get("error"), "holds": holds_summary(ka)})
    return r.finish("review-4-awake")


# MARK: 5. Renderer crashes

def p5_crash(r):
    r.item = "[5]"
    d = r.d
    r.reset()
    d.remote("browse", url=r.page("person-min"))
    time.sleep(4)
    d.remote("minimize")
    time.sleep(1.5)
    d.remote("browse", url=r.page("person-shown"))
    time.sleep(4)
    shown_load = r.review("top").get("loadId")
    res = r.open_review("crash")
    st = d.state()
    r.check("the person has a browser shown and one minimized; the bot's page is staged",
            st.get("browsersShown", 0) >= 1 and st.get("browsersMinimized", 0) >= 1 and st.get("placement") == "staged", (st.get("browsersShown"), st.get("browsersMinimized"), st.get("placement")))
    f0, w0 = offscreen.focus(d), offscreen.windows(d)
    opens = 1
    for k in range(3):
        if k:
            r.open_review("crash")
            opens += 1
        killed = d.remote("renderer-kill", which="agent").get("ok")
        time.sleep(2.5)
        st = d.state()
        r.check("crash %d: the renderer ended; the staged page closed; no alert over the person's screen" % (k + 1),
                killed and not (st.get("stage") or {}).get("entries") and offscreen.focus(d) == f0,
                {"killed": killed, "entries": (st.get("stage") or {}).get("entries"), "focus": offscreen.focus(d)})
        if k == 0:
            res = r.step("snapshot")
            r.check("crash 1: the bot is told (dialogs: the page crashed) and has no page", res.get("error") == "no_browser" and any("crashed" in x for x in (res.get("dialogs") or [])),
                    {"error": res.get("error"), "dialogs": res.get("dialogs")})
            pages = (st.get("pageStopped") or {}).get("pages") or []
            r.check("crash 1: the person's shown page shows \"This page stopped\" with Reload, the minimized one is kept",
                    any(p.get("onScreen") and "person-shown" in p.get("url", "") and p.get("reloadRect") for p in pages) and st.get("browsersMinimized", 0) >= 1,
                    {"pages": pages, "minimized": st.get("browsersMinimized")})
            r.shot("p5-01-person-stopped.png", "[5] after the shared renderer died under the staged page: the person's page shows \"This page stopped\" with Reload", "crash")
    time.sleep(20)
    loads = r.loads("crash")
    r.check("no reload loop: the crashed page loaded exactly once per bot open (%d), none in the 20 s after" % opens, len(loads) == opens, {"loads": loads, "opens": opens})
    pages = (d.state().get("pageStopped") or {}).get("pages") or []
    on = [p for p in pages if p.get("onScreen")]
    if on and on[0].get("reloadRect"):
        d.tap_rect(on[0]["reloadRect"])
        time.sleep(4)
    after = r.review("top")
    r.check("Reload (a real tap) brings the person's shown page back (a new load, same address)",
            after.get("loadId") and after.get("loadId") != shown_load and str(after.get("id")).startswith("person-shown"), (shown_load, after.get("loadId"), after.get("id")))
    d.remote("close-browser")
    time.sleep(1.5)
    d.remote("maximize")
    time.sleep(2.0)
    pages = (d.state().get("pageStopped") or {}).get("pages") or []
    on = [p for p in pages if p.get("onScreen")]
    if on and on[0].get("reloadRect"):
        d.tap_rect(on[0]["reloadRect"])
        time.sleep(4)
    after = r.review("top")
    r.check("the minimized page, opened again: Reload (a real tap) brings it back", str(after.get("id")).startswith("person-min") and not (d.state().get("pageStopped") or {}).get("pages"),
            (after.get("id"), (d.state().get("pageStopped") or {}).get("pages")))
    d.remote("close-browser")
    time.sleep(1.0)
    # A watched agent page whose renderer dies.
    r.open_review("crash-watched")
    d.remote("watch")
    time.sleep(1.5)
    d.remote("renderer-kill", which="agent")
    time.sleep(2.5)
    w = offscreen.windows(d)
    st = d.state()
    r.shot("p5-02-watched-crash.png", "[5] the person watched the bot's page when its renderer died", "crash")
    r.check("a watched agent page that crashes: closed without Telegram's \"Chrome crashed\" alert, the bot told",
            not (st.get("stage") or {}).get("entries") and len(w) <= len(w0),
            {"windows": w, "before": w0, "entries": (st.get("stage") or {}).get("entries")})
    if len(w) > len(w0):
        d.adb("shell", "input keyevent 4")
        time.sleep(1.0)
        r.back_to_relay()
    res = r.step("status")
    r.check("the bot's next result says the page crashed", any("crashed" in x for x in (res.get("dialogs") or [])), res.get("dialogs"))
    return r.finish("review-5-crash")


# MARK: 6. The permission card before any page

def shade_tap_title(d, title_part):
    for _ in range(4):
        d.adb("shell", "cmd statusbar expand-notifications")
        time.sleep(2.0)
        for t, b in o23._nodes(d):
            if title_part in t:
                d.tap((b[0] + b[2]) // 2, (b[1] + b[3]) // 2)
                return True
    print("  shade: no notification with", repr(title_part), [t for t, _ in o23._nodes(d)][:30])
    d.adb("shell", "cmd statusbar collapse")
    return False


def p6_card(r):
    r.item = "[6]"
    d = r.d
    r.reset()
    r.check("the bot is not always allowed (the card must ask)", r.ensure_not_always_allowed())
    r.reset()
    pending = modes.background(lambda: r.step("open", {"url": r.page("card")}, timeout=120))
    card = o23.wait_card(r, "permission")
    r.check("the permission card shows (no page yet)", card.get("kind") == "permission" and not r.stage().get("entries"), card.get("text"))
    time.sleep(1.0)
    rect = card.get("rect") or {}
    if rect:
        d.adb("shell", "input swipe %d %d %d %d 150" % (rect["cx"], rect["cy"], rect["cx"], max(0, rect["cy"] - 320)))
    time.sleep(1.2)
    p = o23.pv(d)
    r.check("a: a swipe up with no page (no pill to put it behind): the card stays where the person can answer it",
            (p.get("card") or {}).get("kind") == "permission" and not p.get("cardsPutAway"), {"card": (p.get("card") or {}).get("kind"), "putAway": p.get("cardsPutAway")})
    r.shot("p6-01-card-after-swipe.png", "[6] the permission card after the person's swipe up with no page yet: it stays", "card")
    d.adb("shell", "input keyevent 3")
    time.sleep(2.5)
    notes = (d.remote("notifications").get("extra") or {}).get("notifications") or []
    mine = [n for n in notes if "wants to use your browser" in (n.get("title") or "") + (n.get("text") or "")]
    r.check("b: Relay in the background with the card waiting: a notification asks", bool(mine), [(n.get("title"), n.get("text")) for n in notes])
    d.adb("shell", "cmd statusbar expand-notifications")
    r.shot("p6-02-shade.png", "[6] Relay in the background while the permission card waits: the shade", "card", settle=1.2)
    d.adb("shell", "cmd statusbar collapse")
    time.sleep(0.8)
    tapped = shade_tap_title(d, "wants to use") if mine else False
    time.sleep(3.0)
    if not r.relay_front():
        r.back_to_relay()
    card = o23.wait_card(r, "permission", 10)
    r.check("c: back in Relay (the notification's tap: %s) the card is there again" % tapped, card.get("kind") == "permission", card.get("text"))
    r.shot("p6-03-card-back.png", "[6] the permission card after coming back to Relay", "card")
    if card.get("rects"):
        time.sleep(0.9)
        o23.tap(r, card["rects"]["allow"])
    res = pending.join(150)
    r.check("d: answered Allow by a real tap: the command ran (not a silent timeout)", res.get("ok"), (res.get("error"), res.get("detail")))
    notes = (d.remote("notifications").get("extra") or {}).get("notifications") or []
    r.check("e: the card's notification is gone once answered", not any("wants to use your browser" in (n.get("title") or "") for n in notes), [n.get("title") for n in notes])
    r.step("close")
    return r.finish("review-6-card")


# MARK: 7. The person types while the bot types

def p7_typing(r):
    r.item = "[7]"
    d = r.d
    r.reset()
    r.open_review("typing")
    text = "bot-types-this-0123456789-abcdefghij"
    # A: watched, the bot drives; the person's real tap and keys on the page meanwhile.
    d.remote("watch")
    time.sleep(1.5)
    r.tap_css("area")
    time.sleep(0.8)
    i = r.idx("Bot field")
    pending = modes.background(lambda: r.step("type", {"index": i, "text": text}))
    for _ in range(4):
        time.sleep(0.25)
        d.adb("shell", "input text PERSONKEYS")
    res = pending.join(60)
    time.sleep(0.5)
    rv = r.review()
    r.check("A watched: the bot's field holds exactly the bot's text (no key of the person's in it)", rv.get("field") == text,
            {"field": rv.get("field"), "result": res.get("ok"), "error": res.get("error")})
    r.check("A watched: the person's keys reached no field of the page (non-focusable while the bot drives)", "PERSON" not in (rv.get("area") or "") + (rv.get("field") or ""),
            {"area": rv.get("area"), "keys": [k for k in rv.get("keys") or [] if "(synthetic)" not in k][:20]})
    r.shot("p7-01-watched-typed.png", "[7] watched while the bot typed and the person pressed keys: only the bot's text", "typing")
    # B: the person takes over and types; the bot's type is refused.
    d.remote("takeover")
    time.sleep(1.0)
    r.tap_css("area")
    time.sleep(1.0)
    d.adb("shell", "input text person")
    time.sleep(0.8)
    res = r.step("type", {"index": i, "text": "bot-again"})
    rv = r.review()
    r.check("B taken over: the person's keys land in their field; the bot's type answers person_in_control",
            res.get("error") == "person_in_control" and "person" in (rv.get("area") or "") and "bot-again" not in (rv.get("field") or ""),
            {"error": res.get("error"), "area": rv.get("area"), "field": rv.get("field")})
    d.remote("giveback")
    time.sleep(1.0)
    d.remote("unwatch")
    time.sleep(1.5)
    # C: staged, the person types in the chat's composer while the bot types into the page.
    o23.focus_composer(r)
    comp0 = (d.remote("composer").get("extra") or {}).get("text") or ""
    text2 = "staged-bot-text-9876543210"
    obs_i = r.idx("Other field")
    pending = modes.background(lambda: r.step("type", {"index": obs_i, "text": text2}))
    for _ in range(4):
        time.sleep(0.25)
        d.adb("shell", "input text chatkeys")
    res = pending.join(60)
    rv = r.review()
    comp = (d.remote("composer").get("extra") or {}).get("text") or ""
    r.check("C staged: the page field has only the bot's text, the composer only the person's",
            rv.get("area", "").endswith(text2) and "chatkeys" not in rv.get("area", "") and "staged" not in comp and comp.count("chatkeys") == 4 + comp0.count("chatkeys"),
            {"area": rv.get("area"), "composer": comp, "result": res.get("ok")})
    r.shot("p7-02-composer.png", "[7] staged: bob typed in the DM while the bot typed into its page: each text where it belongs", "typing")
    # Clean the composer: select all + delete.
    d.adb("shell", "input keyevent --longpress 67 67 67 67 67 67 67 67 67 67 67 67 67 67 67 67 67 67 67 67 67 67 67 67 67 67 67 67 67 67 67 67 67 67 67 67 67 67 67 67")
    r.step("close")
    return r.finish("review-7-typing")


# MARK: 8. Deny by default

def audio_players(d):
    out = d.adb("shell", "dumpsys audio")
    pid = d.adb("shell", "pidof " + PKG).strip()
    sec = out.split("players:", 1)[1].split("\n\n", 1)[0] if "players:" in out else ""
    return [l.strip() for l in sec.splitlines() if ("pid:" + pid in l.replace(" ", "") or "upid:" + pid in l.replace(" ", "")) and pid]


def vibrations(d):
    """Vibrations Relay asked for that are not its own haptics: a page's navigator.vibrate (reason null, Step=400ms)."""
    out = d.adb("shell", "dumpsys vibrator_manager").split("Aggregated vibration history", 1)[0]
    return sorted({l.strip()[:30] for l in out.splitlines() if PKG in l and "reason: null" in l and "Step=400ms" in l})


def p8_deny(r):
    r.item = "[8]"
    d = r.d
    r.reset()
    vib0 = vibrations(d)
    r.open_review("deny")
    time.sleep(2.0)
    f0, w0 = offscreen.focus(d), offscreen.windows(d)
    rv = r.review()
    ent = (r.stage().get("entries") or [{}])[0]
    r.check("at load (no gesture): the <audio autoplay> is paused (media needs a gesture)", rv.get("autoplayPaused") is True, rv.get("autoplayPaused"))
    r.check("at load (no gesture): a Web Audio tone either does not run or is muted (WebView starts AudioContext at once)",
            rv.get("ac0") != "running" or ent.get("audioMuted") == "muted", {"ac0": rv.get("ac0"), "audioMuted": ent.get("audioMuted")})
    d.remote("input", mode="native")
    for needle in ("Play a tone", "Play a sound", "Vibrate", "Fullscreen", "Notify me"):
        r.click(needle, quiet=True)
        time.sleep(0.6)
    time.sleep(1.5)
    d.remote("input", mode="auto")
    rv = r.review()
    ent = (r.stage().get("entries") or [{}])[0]
    players = audio_players(d)
    res = rv.get("results") or {}
    r.check("after the bot's native taps (user activation) the page thinks it plays (AudioContext %s, media %s)" % (rv.get("ac1"), res.get("media")), True,
            {"ac0": rv.get("ac0"), "ac1": rv.get("ac1"), "media": res.get("media"), "toneActive": res.get("toneActive")})
    r.check("Web Audio and media of a staged page are muted at the WebView (nothing reaches the speaker)", ent.get("audioMuted") == "muted",
            {"audioMuted": ent.get("audioMuted"), "players": players[:4]})
    vib = vibrations(d)
    new = [v for v in vib if v not in vib0]
    r.check("vibration: navigator.vibrate on a staged page does not vibrate the phone (dumpsys vibrator_manager)", not new,
            {"vibrate() returned": res.get("vibrate"), "new vibrations": new[:3]})
    r.check("fullscreen: nothing over the person's screen", offscreen.focus(d) == f0 and offscreen.windows(d) == w0 and not rv.get("fullscreenElement"),
            {"fullscreen": res.get("fullscreen"), "focus": offscreen.focus(d)})
    r.check("notifications: the permission is not granted", res.get("notify") in ("unsupported", "denied", "default", None) or str(res.get("notify", "")).startswith("error"), res.get("notify"))
    r.shot("p8-01-chat.png", "[8] bob's DM after the staged page played a tone and a sound, vibrated, went fullscreen and asked for notifications", "deny")
    d.remote("watch")
    time.sleep(1.5)
    ent = (r.stage().get("entries") or [{}])[0]
    r.check("watched: the person hears the page they watch (unmuted)", ent.get("audioMuted") in ("audible", "unsupported"), ent.get("audioMuted"))
    d.remote("unwatch")
    time.sleep(1.5)
    ent = (r.stage().get("entries") or [{}])[0]
    r.check("unwatched: muted again", ent.get("audioMuted") in ("muted", "unsupported"), ent.get("audioMuted"))
    # The rest of the deny table on headless.html (location, camera/microphone).
    r.step("navigate", {"url": "%s/headless.html" % r.a.base})
    for needle, expect in (("Where am I", "location request denied"), ("Camera", "camera or microphone request denied")):
        res = r.click(needle)
        time.sleep(1.0)
        dl = r.dialogs(res)
        r.check("%s: denied on the staged page, the bot told" % needle, any(expect in x for x in dl) and offscreen.focus(d) == f0, dl)
    r.step("close")
    return r.finish("review-8-deny")


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--user", required=True)
    ap.add_argument("--channel", required=True)
    ap.add_argument("--dm")
    ap.add_argument("--serial", default="emulator-5554")
    ap.add_argument("--shots", required=True)
    ap.add_argument("--base", default="http://127.0.0.1:8890")
    ap.add_argument("--only", default="1,2,3,4,5,6,7,8")
    ap.add_argument("--paths", help="[2] only these end paths (comma list)")
    a = ap.parse_args()
    a.page = a.base + "/review.html?id=default"
    a.keep_open = False
    a.sfx = "-" + time.strftime("%H%M%S")
    os.makedirs(a.shots, exist_ok=True)
    failed = []
    for item in a.only.split(","):
        r = Run(a)
        fn = {"1": p1_file, "2": p2_leaks, "3": p3_transit, "4": p4_awake, "5": p5_crash, "6": p6_card, "7": p7_typing, "8": p8_deny}[item.strip()]
        print("\n===== item %s: %s" % (item, fn.__name__))
        try:
            failed += fn(r, a.paths.split(",")) if item.strip() == "2" and a.paths else fn(r)
        except Exception as e:
            import traceback
            traceback.print_exc()
            failed.append({"check": "item %s crashed: %s" % (item, e), "ok": False})
            r.finish("review-%s-aborted" % item.strip())
        finally:
            try:
                r.reset()
            except Exception:
                pass
    print("\nALL: %d failed" % len(failed))
    for f in failed:
        print("  -", f["check"])
    sys.exit(1 if failed else 0)


if __name__ == "__main__":
    main()
