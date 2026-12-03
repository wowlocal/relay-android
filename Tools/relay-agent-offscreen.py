#!/usr/bin/env python3
"""Offscreen O0 (the stage) on a device (docs/relay/AGENT-OFFSCREEN.md §10.3): an agent page staged in Relay without a
bot (debug remote `stage-open`), measured and moved with the debug remote; real taps and `adb shell input text` for the
person; screenshots of what the person sees. Any signed-in account works (no command is sent).

    Tools/relay-agent-offscreen.py o0 --serial emulator-5554 --dm <a DM channel id of the signed-in user> --shots DIR
        [--page http://127.0.0.1:8899/offscreen.html] [--skip-background]

    RELAY_BROWSER_MM_TOKEN_FILE=<bot token file> Tools/relay-agent-offscreen.py headless --user <person> --channel <DM>
        --dm <DM> --shots DIR      # O1: every row of §3.6 + review B5 on headless.html, the chat on top
    ... ime-handover (same arguments)  # 1b after a real hand_over Done (review Important 4)
    ... bot-banners (same arguments)   # the switch "Show bot-message banners while browsing" on and off (a bot test post)
    ... person-meta (same arguments)   # the bot's page never shows the person's cached title of the same site
    Tools/relay-agent-offscreen.py selfcheck   # offline: harness flags, test pages, extras.js (no device)

Needs Tools/relay-agent-testpage/serve.py on the page's port and `adb reverse` of that port. Writes o0-results.json and
index.json ([{file, caption, step}]) to --shots. Leaves offscreen as it found it.
"""
import argparse, importlib.util, json, os, re, sys, time

HERE = os.path.dirname(os.path.abspath(__file__))
spec = importlib.util.spec_from_file_location("smoke", os.path.join(HERE, "relay-agent-browser-smoke.py"))
smoke = importlib.util.module_from_spec(spec)
spec.loader.exec_module(smoke)
PKG = smoke.PACKAGE


class Run:
    def __init__(self, a):
        self.a = a
        self.d = smoke.Device(a.serial)
        self.checks, self.index, self.data = [], [], {}
        os.makedirs(a.shots, exist_ok=True)

    def check(self, label, ok, detail=""):
        self.checks.append({"check": label, "ok": bool(ok), "detail": detail})
        print(("  PASS " if ok else "  FAIL ") + label + (": " + json.dumps(detail, ensure_ascii=False)[:400] if detail != "" else ""))

    def shot(self, name, caption, step):
        time.sleep(0.5)
        self.d.screenshot(os.path.join(self.a.shots, name))
        self.index.append({"file": name, "caption": caption, "step": step})

    def js(self, code, which="agent"):
        return self.d.js(code, which=which)

    def remote(self, op, **kw):
        r = self.d.remote(op, **kw)
        if not r.get("ok"):
            print("  remote", op, "->", r.get("error"), (r.get("extra") or {}))
        return r

    def stage(self):
        return (self.remote("stage").get("extra") or {}).get("stage") or {}

    def ime(self):
        out = self.d.adb("shell", "dumpsys input_method")
        shown = re.search(r"mInputShown=(\w+)", out)
        served = re.search(r"mServedView=(\S+)", out)
        focused = re.search(r"mCurrentFocusedWindow\S*=(\S+)|mCurFocusedWindowName=(\S+)", out)
        return {"inputShown": shown.group(1) if shown else None, "servedView": served.group(1) if served else None}

    def composer(self):
        return self.remote("composer").get("extra") or {}

    def field_center(self):
        """The page's #field centre in CSS px (scrolled into view)."""
        return self.js("const e = document.getElementById('field'); e.scrollIntoView({block: 'center'}); "
                       "const b = e.getBoundingClientRect(); return {x: b.left + b.width / 2, y: b.top + b.height / 2};")


def o0(a):
    r = Run(a)
    d = r.d
    before = r.remote("offscreen").get("extra", {}).get("offscreen")
    r.remote("offscreen", on="1")
    r.remote("stage-close")
    d.adb("shell", "am broadcast -a org.relaychat.DEBUG_OPEN_CHAT -p %s --es channel %s" % (PKG, a.dm))
    time.sleep(3)
    t0 = time.time()
    r.check("stage-open", r.remote("stage-open", url=a.page).get("ok"))
    ready = None
    for _ in range(40):
        ready = r.js("return window.probeViewport ? probeViewport() : null")
        if isinstance(ready, dict) and ready.get("loadId"):
            break
        time.sleep(0.5)
    r.data["loadMs"] = round((time.time() - t0) * 1000)
    st = r.stage()
    entry = (st.get("entries") or [{}])[0]
    r.data["stagedEntry"] = entry
    r.check("the page is staged in the activity window, holder at index 0", entry.get("placement") == "staged" and entry.get("inActivityWindow") and st.get("holderIndex") == 0,
            {k: entry.get(k) for k in ("placement", "webView", "inActivityWindow", "focusable", "agentWebView")} | {"holderIndex": st.get("holderIndex")})
    r.check("the agent's WebView is non-focusable from creation", entry.get("focusable") is False and entry.get("agentWebView"), entry.get("focusable"))
    comp = r.composer()
    if not a.skip_ime:
        r.check("the person's chat stays on top (its composer is there)", bool(comp.get("field")), comp.get("dialogId"))
    r.shot("o0-01-chat-while-staged.png", "O0: the person's chat while the agent page (offscreen.html) is staged: nothing of the page shows", "staged")

    staged_vp = r.js("return probeViewport()")
    counts = r.js("return await probeCount(2000)")
    r.data["staged"] = {"viewport": staged_vp, "counts": counts}
    r.check("staged: 10 ms timers ~200 / 2 s", isinstance(counts, dict) and counts.get("ticks", 0) >= 170, counts)
    r.check("staged: rAF ~120 / 2 s", isinstance(counts, dict) and counts.get("frames", 0) >= 100, counts)
    r.check("staged: visibilityState visible", isinstance(counts, dict) and counts.get("visibility") == "visible", counts)
    r.js("scrollTo(0, 1500); return scrollY")

    # Watch: the same view, no reload, the same viewport.
    r.check("watch", r.remote("watch").get("ok"))
    time.sleep(1.2)
    watched_vp = r.js("return probeViewport()")
    wcounts = r.js("return await probeCount(2000)")
    r.data["watched"] = {"viewport": watched_vp, "counts": wcounts, "stage": r.stage()}
    r.shot("o0-02-watched.png", "O0: watched: the same page (scrolled to 1500) in Relay's browser sheet, no reload", "watch")
    keys = ("innerWidth", "innerHeight", "vv", "dpr", "phone") if a.hosting == "activity" else ("innerWidth", "dpr", "phone")
    same = isinstance(staged_vp, dict) and isinstance(watched_vp, dict) and all(staged_vp.get(k) == watched_vp.get(k) for k in keys)
    r.check("viewport staged = watched (%s)" % ", ".join(keys), same, {"staged": staged_vp, "watched": watched_vp})
    if a.hosting != "activity" and isinstance(staged_vp, dict) and isinstance(watched_vp, dict):
        r.data["dialogHeightDelta"] = staged_vp.get("innerHeight", 0) - watched_vp.get("innerHeight", 0)
        print("  note: %s hosting: innerHeight staged %s, watched %s (the dialog window's inset)" % (a.hosting, staged_vp.get("innerHeight"), watched_vp.get("innerHeight")))
    wentry = (r.data["watched"]["stage"].get("entries") or [{}])[0]
    r.check("watched in %s hosting" % a.hosting, wentry.get("hosting") == a.hosting, wentry.get("hosting"))
    r.check("watched: no reload, scroll kept", isinstance(watched_vp, dict) and watched_vp.get("loadId") == staged_vp.get("loadId") and abs(watched_vp.get("scrollY", 0) - 1500) <= 2, watched_vp)
    r.check("watched: timers and rAF at full rate", isinstance(wcounts, dict) and wcounts.get("ticks", 0) >= 170 and wcounts.get("frames", 0) >= 100, wcounts)
    r.check("unwatch", r.remote("unwatch").get("ok"))
    time.sleep(1.0)
    r.shot("o0-03-unwatched.png", "O0: unwatched: back on the chat; the page is staged again and keeps running", "unwatch")
    back_vp = r.js("return probeViewport()")
    r.check("unwatched: staged again, no reload, scroll kept", r.stage().get("entries", [{}])[0].get("placement") == "staged"
            and isinstance(back_vp, dict) and back_vp.get("loadId") == staged_vp.get("loadId") and abs(back_vp.get("scrollY", 0) - 1500) <= 2, back_vp)

    # 10 round trips.
    trips = []
    for i in range(10):
        w = r.remote("watch").get("ok")
        time.sleep(0.7)
        lw = r.stage().get("lastWatch")
        u = r.remote("unwatch").get("ok")
        time.sleep(0.6)
        vp = r.js("return probeViewport()")
        trips.append({"watch": w, "unwatch": u, "lastWatch": lw, "loadId": vp.get("loadId") if isinstance(vp, dict) else None,
                      "scrollY": vp.get("scrollY") if isinstance(vp, dict) else None})
    r.data["roundTrips"] = trips
    r.check("10 watch/unwatch round trips: no reload, scroll kept",
            all(t["watch"] and t["unwatch"] and t["loadId"] == staged_vp.get("loadId") and abs((t["scrollY"] or 0) - 1500) <= 2 for t in trips),
            [(t["lastWatch"], t["scrollY"]) for t in trips])
    after = r.js("return await probeCount(2000)")
    r.check("after the round trips: still full rate staged", isinstance(after, dict) and after.get("ticks", 0) >= 170 and after.get("frames", 0) >= 100, after)

    st = r.stage()
    hosting = (st.get("entries") or [{}])[0].get("hosting")
    # IME / focus (1b): the person's composer has the keyboard; the agent taps and types into the staged page.
    if a.skip_ime:
        return finish_o0(r, a, before)
    r.data["ime"] = ime_check(r, "fresh")
    # Take-over round trip (review Important 4): watched, the person gets focus, taps the field and types, gives back.
    r.remote("watch")
    time.sleep(1.2)
    r.remote("person-focus", on="1")
    rect = r.remote("screen-rect").get("extra") or {}
    pos = r.field_center()
    vw = r.js("return innerWidth")
    if rect.get("width") and isinstance(pos, dict) and vw:
        scale = rect["width"] / vw
        d.tap(rect["x"] + pos["x"] * scale, rect["y"] + pos["y"] * scale)
        time.sleep(1.0)
        d.adb("shell", "input text person")
        time.sleep(0.8)
    took = r.js("return document.getElementById('field').value")
    r.data["takeOverTyped"] = took
    r.check("take-over: the person's own keyboard types into the watched page", isinstance(took, str) and "person" in took, took)
    r.shot("o0-04-take-over.png", "O0: take-over stand-in (watched, person focus on): the person typed 'person' into the page with their keyboard", "take-over")
    r.remote("person-focus", on="0")
    r.remote("unwatch")
    time.sleep(1.0)
    r.data["imeAfterTakeOver"] = ime_check(r, "after a take-over round trip")

    # forceVisible toggled while Relay is hidden.
    if not a.skip_background:
        r.data["background"] = background_check(r)

    return finish_o0(r, a, before)


def finish_o0(r, a, before):
    th = r.remote("thumb", n="20").get("extra") or {}
    r.data["thumb"] = th
    r.check("thumbnail draw() cost measured (90 px wide, main thread)", th.get("thumbAvgMs") is not None, th)

    r.remote("stage-close")
    r.remote("offscreen", on="1" if before else "0")
    st = r.stage()
    r.check("closed: no agent page left", not st.get("entries"), st)
    json.dump({"checks": r.checks, "data": r.data}, open(os.path.join(a.shots, "o0-results-%s.json" % a.serial), "w"), indent=1, ensure_ascii=False)
    smoke.merge_index(a.shots, r.index)
    failed = [c for c in r.checks if not c["ok"]]
    print("\n%d/%d checks passed" % (len(r.checks) - len(failed), len(r.checks)))
    return failed


def ime_check(r, label):
    """1b: the composer focused with the keyboard up; native tap + keys + commitText into the staged page."""
    d = r.d
    r.js("document.getElementById('field').value = ''; window.__ev = []; return true")
    comp = r.composer()
    if comp.get("text"):
        r.remote("compose", text="")
    d.tap_rect(comp["field"])
    time.sleep(1.2)
    before = r.ime()
    pos = r.field_center()
    tap = r.remote("native-tap", x=str(pos["x"]), y=str(pos["y"])) if isinstance(pos, dict) else {"ok": False}
    time.sleep(0.4)
    text = r.remote("native-text", text="héllo 👋 abc")
    time.sleep(0.6)
    page = r.js("return {value: document.getElementById('field').value, ev: __ev.slice(0, 40), vp: probeViewport()}")
    mid = r.ime()
    d.adb("shell", "input text zz1b")
    time.sleep(0.9)
    comp2 = r.composer()
    page2 = r.js("return document.getElementById('field').value")
    after = r.ime()
    out = {"imeBefore": before, "tap": tap.get("ok"), "text": text.get("ok"), "page": page, "imeAfterAgent": mid,
           "composer": comp2.get("text"), "composerFocused": comp2.get("focused"), "pageAfterPerson": page2, "imeAfter": after}
    value = page.get("value") if isinstance(page, dict) else None
    ev = " ".join(page.get("ev", [])) if isinstance(page, dict) else ""
    r.check("1b (%s): the keyboard was up for the composer" % label, before.get("inputShown") == "true", before)
    r.check("1b (%s): the agent's native tap focused the page field (trusted pointer + focus)" % label,
            tap.get("ok") and "pointerdown/touch" in ev and isinstance(page, dict) and page["vp"].get("active") == "field", {"ev": ev[:300], "active": page.get("vp", {}).get("active") if isinstance(page, dict) else None})
    r.check("1b (%s): keys + commitText typed 'héllo 👋 abc' into the page" % label, value == "héllo 👋 abc", value)
    r.check("1b (%s): the person's next keys land in the composer, not the page" % label,
            "zz1b" in (comp2.get("text") or "") and page2 == "héllo 👋 abc", {"composer": comp2.get("text"), "page": page2})
    r.check("1b (%s): the keyboard stayed up, served to the composer" % label,
            after.get("inputShown") == "true" and "WebView" not in (after.get("servedView") or "") and comp2.get("focused"), after)
    r.shot("o0-05-ime-%s.png" % re.sub(r"\W+", "-", label), "O0 1b (%s): the composer keeps focus and the keyboard while the agent typed into the staged page; composer: %s" % (label, comp2.get("text")), "ime")
    r.remote("compose", text="")
    return out


def background_check(r):
    """forceVisible toggled while Relay is hidden (HOME): before and after, in the first seconds (before Relay is cached)."""
    d = r.d
    out = {}
    d.adb("shell", "input keyevent KEYCODE_HOME")
    time.sleep(2.5)
    out["hidden"] = r.js("return await probeCount(2000)")
    r.remote("force-visible", on="1")
    time.sleep(0.3)
    out["hiddenForced"] = r.js("return await probeCount(2000)")
    r.remote("force-visible", on="0")
    time.sleep(0.3)
    out["hiddenUnforced"] = r.js("return await probeCount(2000)")
    out["services"] = [l.strip() for l in d.adb("shell", "dumpsys activity services %s" % PKG).splitlines() if "ServiceRecord" in l][:5]
    r.shot("o0-06-home.png", "O0: Relay in the background (HOME) while forceVisible was toggled on the staged page", "background")
    d.launch()
    time.sleep(2.5)
    h, f, u = out["hidden"], out["hiddenForced"], out["hiddenUnforced"]
    ok = all(isinstance(x, dict) for x in (h, f, u)) and h.get("visibility") == "hidden" and f.get("visibility") == "visible" \
        and f.get("ticks", 0) > h.get("ticks", 0) and u.get("visibility") == "hidden"
    r.check("forceVisible toggled while Relay is hidden takes effect at once (and back)", ok, {"hidden": h, "forced": f, "unforced": u})
    return out


def focus(d):
    out = d.adb("shell", "dumpsys window | grep -E 'mCurrentFocus|mFocusedApp'")
    m = re.search(r"mCurrentFocus=Window\{\S+ \S+ ([^}]+)\}", out)
    return m.group(1) if m else out.strip()[:200]


def windows(d):
    """The app's windows (a picker, an autofill dropdown or a dialog would add one)."""
    out = d.adb("shell", "dumpsys window windows")
    return sorted(set(re.findall(r"Window\{\S+ \S+ ([^}]*%s[^}]*|PopupWindow[^}]*|Autofill[^}]*)\}" % re.escape(PKG), out)))


def headless(a):
    """O1: headless.html staged; each row answered without anything over the person's chat (§3.6, review B5)."""
    r = Run(a)
    d = r.d
    base, token = os.environ.get("RELAY_BROWSER_MM_URL", "http://127.0.0.1:8065"), smoke.token_from_env()
    page = a.page.replace("offscreen.html", "headless.html")
    log = []

    def cmd(action, args=None, timeout=60):
        res = smoke.command(base, token, a.user, a.channel, action, args, timeout)
        res.pop("image_base64", None)
        log.append({"action": action, "args": args, "result": res})
        print("  %s %s -> ok=%s %s dialogs=%s" % (action, json.dumps(args or {}), res.get("ok"), (res.get("outcome") or res.get("error") or "")[:100], res.get("dialogs")))
        return res

    before = r.remote("offscreen").get("extra", {}).get("offscreen")
    r.remote("offscreen", on="1")
    r.remote("stage-close")
    d.adb("shell", "am broadcast -a org.relaychat.DEBUG_OPEN_CHAT -p %s --es channel %s" % (PKG, a.dm or a.channel))
    time.sleep(2.5)
    relay_focus = focus(d)
    base_windows = windows(d)
    r.data["focus"] = relay_focus
    r.data["windowsBefore"] = base_windows
    with smoke.ConsentAnswerer(d):
        res = cmd("open", {"url": page}, 90)
    r.check("open headless.html staged", res.get("ok") and (d.state().get("hosting") == "staged"), res.get("outcome"))
    obs = cmd("snapshot", {"full": True}).get("observation") or ""
    pending = []

    def idx(needle):
        # Indexes are those of the bot's latest observation (each click's result re-numbers the elements in view),
        # so a fresh full snapshot first: measured, a stale index clicked the next row's element.
        return smoke.find(cmd("snapshot", {"full": True}).get("observation") or "", needle)

    def results():
        v = r.js("return window.__results")
        return v if isinstance(v, dict) else {}

    def unchanged(label):
        f, w = focus(d), windows(d)
        ok = f == relay_focus and w == base_windows
        r.check("%s: nothing new on the person's screen (focus %s)" % (label, f), ok, {"focus": f, "windows": w} if not ok else "")
        return ok

    def row(label, needle, expect_dialog, expect_result=None, key=None, back=False, args=None, action="click"):
        i = idx(needle)
        res = cmd(action, args or {"index": i})
        time.sleep(0.8)
        dl = res.get("dialogs") or []
        if expect_dialog and not any(expect_dialog in x for x in dl):
            # Told once in the next result when it came after this one.
            dl = dl + (cmd("status").get("dialogs") or [])
        got = results().get(key) if key else None
        ok = (not expect_dialog or any(expect_dialog in x for x in dl)) and (expect_result is None or got == expect_result)
        r.check("%s: answered (%s)" % (label, expect_dialog or "no dialog"), ok, {"dialogs": dl, "result": got, "input": d.state().get("lastInput")})
        unchanged(label)
        if back:
            cmd("navigate", {"url": page})
        return res

    row("alert", "Alert", "alert: Saved for the agent", "returned", "alert")
    row("confirm", "Confirm", "confirm (cancelled): Delete everything?", False, "confirm")
    row("prompt", "Prompt", "prompt (cancelled): Your name?", None, "prompt")
    r.shot("o1-h-01-chat-after-dialogs.png", "O1 headless: the person's chat after the staged page's alert, confirm and prompt (answered, nothing shown)", "headless")
    for label, needle, scheme in (("tel: link", "Call +1", "tel"), ("mailto: link", "Mail someone", "mailto"),
                                  ("market: link", "Store link", "market"), ("intent: link without a fallback", "no fallback", "intent")):
        row(label, needle, "link to another app cancelled: " + scheme)
    res = row("intent: link with a web fallback", "web fallback", "loaded its web fallback")
    url = r.js("return location.href")
    r.check("intent: the fallback loaded in the staged page", isinstance(url, str) and "from=intent" in url, url)
    cmd("navigate", {"url": page})
    obs = cmd("snapshot", {"full": True}).get("observation") or ""
    res = cmd("click", {"index": idx("app claims")}, 60)
    time.sleep(2.0)
    url = r.js("return location.href")
    r.check("https link an app claims: never handed to the app (loads in the page or stays)", focus(d) == relay_focus and isinstance(url, str), {"url": url, "focus": focus(d)})
    unchanged("https app link")
    cmd("navigate", {"url": page})
    obs = cmd("snapshot", {"full": True}).get("observation") or ""
    row("geolocation", "Where am I", "location request denied", "denied:1", "geo")
    row("camera", "Camera", "camera or microphone request denied", None, "camera")
    r.check("camera: the page got NotAllowedError", str(results().get("camera", "")).startswith("denied:"), results().get("camera"))
    row("download", "Download a file", "download not started: headless-download.bin")
    # Independent review (blocking 1): Telegram's page bridge (TelegramWebviewProxy) on a staged page. The agent's own
    # native tap (typing into a field) stamped Telegram's 10 s "recent touch" window, and a click on Share (or the page
    # by itself) then put Android's share sheet over the person's chat.
    cmd("type", {"index": idx("User name"), "text": "x"})
    row("share right after the agent's native tap on a field", "Share this page", "share sheet refused", "security", "share")
    row("oauth_request (Telegram's sign-in sheet)", "Sign in with Telegram", "page bridge event refused: oauth_request", "posted", "oauth")
    cmd("navigate", {"url": page + "?share-after-type=1"})
    cmd("type", {"index": idx("User name"), "text": "y"})
    time.sleep(2.5)
    dl = cmd("status").get("dialogs") or []
    r.check("the page shares by itself 1.5 s after the agent's typing: refused (security), the bot told",
            results().get("shareAfterType") == "security" and any("share sheet refused" in x for x in dl), {"result": results().get("shareAfterType"), "dialogs": dl})
    unchanged("share after typing")
    cmd("navigate", {"url": page})
    obs = cmd("snapshot", {"full": True}).get("observation") or ""
    # Pickers: the agent's click never taps them natively (B5); the select verb works.
    for label, needle in (("select", "Apple|Banana"), ("date input", "type=date"), ("time input", "type=time"), ("color input", "type=color"), ("file input", "type=file")):
        i = idx(needle)
        res = cmd("click", {"index": i}) if i is not None else {"ok": False, "error": "not found: " + needle}
        time.sleep(0.8)
        inp = d.state().get("lastInput")
        r.check("%s: the agent's click was synthetic (no native tap on a picker)" % label, res.get("ok") and inp == "synthetic", {"input": inp, "res": res.get("error")})
        unchanged(label)
    i = idx("Apple|Banana")
    res = cmd("select", {"index": i, "value": "Banana"})
    r.check("select verb chose Banana", results().get("choice") == "b", results().get("choice"))
    # Worst case: a native tap on the file input anyway (the debug remote): the chooser is cancelled.
    pos = r.js("const e = document.getElementById('file'); e.scrollIntoView({block: 'center'}); const b = e.getBoundingClientRect(); return {x: b.left + 10, y: b.top + b.height / 2};")
    r.remote("native-tap", x=str(pos["x"]), y=str(pos["y"]))
    time.sleep(1.0)
    dl = cmd("status").get("dialogs") or []
    r.check("a native tap on the file input anyway: the file picker is cancelled", any("file picker cancelled" in x for x in dl), dl)
    unchanged("file chooser")
    # Autofill: the agent types a user name and password; no autofill UI, the person's IME not involved.
    obs = cmd("snapshot", {"full": True}).get("observation") or ""
    cmd("type", {"index": idx("User name"), "text": "agent-user"})
    cmd("type", {"index": idx("Password"), "text": "s3cret!"})
    st = r.stage()
    r.check("autofill: the agent page's WebView excludes autofill and sound while the bot drives", (st.get("entries") or [{}])[0].get("autofill") == "excluded" and (st.get("entries") or [{}])[0].get("soundEffects") is False, st.get("entries"))
    unchanged("autofill")
    # beforeunload: armed with a trusted tap (sticky activation), then the bot navigates away.
    pos = r.js("const e = document.getElementById('arm'); e.scrollIntoView({block: 'center'}); const b = e.getBoundingClientRect(); return {x: b.left + b.width / 2, y: b.top + b.height / 2};")
    r.remote("native-tap", x=str(pos["x"]), y=str(pos["y"]))
    time.sleep(0.6)
    armed = results().get("armed")
    res = cmd("navigate", {"url": page.replace("headless.html", "offscreen.html") + "?left=1"})
    dl = (res.get("dialogs") or []) + (cmd("status").get("dialogs") or [])
    r.check("beforeunload: Leave answered, the page left", armed and "left=1" in (res.get("url") or "") and any("leave-page" in x for x in dl), {"armed": armed, "url": res.get("url"), "dialogs": dl})
    unchanged("beforeunload")
    # A popup (window.open) is staged over its opener, never shown.
    cmd("navigate", {"url": page})
    obs = cmd("snapshot", {"full": True}).get("observation") or ""
    res = cmd("click", {"index": idx("Open a window")})
    time.sleep(1.5)
    st = d.state()
    entries = (st.get("stage") or {}).get("entries") or []
    r.check("popup: staged over its opener, the session's page, nothing shown",
            len(entries) == 2 and entries[1].get("popup") and entries[1].get("placement") == "staged" and st.get("browserIsPopup") and st.get("browsersShown") == 0,
            {"entries": [(e.get("placement"), e.get("popup"), e.get("url")) for e in entries], "browserIsPopup": st.get("browserIsPopup"), "shown": st.get("browsersShown")})
    unchanged("popup")
    r.shot("o1-h-02-chat-after-all-rows.png", "O1 headless: the person's chat after every row of the deny table ran on the staged page", "headless")
    r.js("window.close(); return true", which="popup")
    time.sleep(1.5)
    st = d.state()
    r.check("popup closed itself: back on the opener", not st.get("browserIsPopup") and len((st.get("stage") or {}).get("entries") or []) == 1, st.get("stage"))
    cmd("close")
    r.remote("offscreen", on="1" if before else "0")
    json.dump({"checks": r.checks, "data": r.data, "log": log}, open(os.path.join(a.shots, "o1-headless-%s.json" % a.serial), "w"), indent=1, ensure_ascii=False)
    smoke.merge_index(a.shots, r.index)
    failed = [c for c in r.checks if not c["ok"]]
    print("\n%d/%d checks passed" % (len(r.checks) - len(failed), len(r.checks)))
    return failed


def ime_handover(a):
    """1b after a real hand-over Done (review Important 4): the session gives the person focus and takes it back."""
    r = Run(a)
    d = r.d
    base, token = os.environ.get("RELAY_BROWSER_MM_URL", "http://127.0.0.1:8065"), smoke.token_from_env()

    def cmd(action, args=None, timeout=60):
        res = smoke.command(base, token, a.user, a.channel, action, args, timeout)
        print("  %s -> ok=%s %s" % (action, res.get("ok"), (res.get("outcome") or res.get("error") or "")[:100]))
        return res

    before = r.remote("offscreen").get("extra", {}).get("offscreen")
    r.remote("offscreen", on="1")
    r.remote("stage-close")
    d.adb("shell", "am broadcast -a org.relaychat.DEBUG_OPEN_CHAT -p %s --es channel %s" % (PKG, a.dm or a.channel))
    time.sleep(2.5)
    with smoke.ConsentAnswerer(d):
        res = cmd("open", {"url": a.page}, 90)
    r.check("open offscreen.html staged", res.get("ok") and d.state().get("placement") == "staged", res.get("outcome"))
    res = cmd("hand_over", {"reason": "Please type something on the page, then tap Done."})
    st = d.state()
    entry = (st.get("stage") or {}).get("entries", [{}])[0]
    r.check("hand_over while staged: never focusable there (§8 rule 1), the focus waits for the watch", st.get("handedOver") and entry.get("personFocus") is False
            and entry.get("focusable") is False and entry.get("personWants") is True and not entry.get("hasFocus"),
            {k: entry.get(k) for k in ("personFocus", "personWants", "focusable", "hasFocus")})
    r.check("watch the handed-over page", r.remote("watch").get("ok"))
    time.sleep(1.5)
    entry = (r.stage().get("entries") or [{}])[0]
    r.check("watched: the person's focus now (focusable)", entry.get("personFocus") is True and entry.get("focusable") is True,
            {k: entry.get(k) for k in ("personFocus", "personWants", "focusable", "hasFocus", "placement")})
    rect = r.remote("screen-rect").get("extra") or {}
    pos = r.field_center()
    vw = r.js("return innerWidth")
    if rect.get("width") and isinstance(pos, dict) and vw:
        scale = rect["width"] / vw
        d.tap(rect["x"] + pos["x"] * scale, rect["y"] + pos["y"] * scale)
        time.sleep(1.0)
        d.adb("shell", "input text handed")
        time.sleep(0.8)
    typed = r.js("return document.getElementById('field').value")
    r.check("hand-over: the person typed into the watched page with their keyboard", isinstance(typed, str) and "handed" in typed, typed)
    r.shot("o0-07-hand-over-typed.png", "1b set-up: during a real hand_over the person typed 'handed' into the watched page", "hand-over")
    r.check("Done (debug remote, as the bar's Done)", r.remote("done").get("ok"))
    time.sleep(1.0)
    entry = (r.stage().get("entries") or [{}])[0]
    r.check("after Done: the agent page is non-focusable again", entry.get("personFocus") is False and entry.get("focusable") is False, entry)
    r.remote("unwatch")
    time.sleep(1.2)
    r.data["imeAfterHandOverDone"] = ime_check(r, "after hand-over Done")
    cmd("close")
    r.remote("offscreen", on="1" if before else "0")
    json.dump({"checks": r.checks, "data": r.data}, open(os.path.join(a.shots, "o0-ime-handover-%s.json" % a.serial), "w"), indent=1, ensure_ascii=False)
    smoke.merge_index(a.shots, r.index)
    failed = [c for c in r.checks if not c["ok"]]
    print("\n%d/%d checks passed" % (len(r.checks) - len(failed), len(r.checks)))
    return failed


def bot_banners(a):
    """The owner's switch "Show bot-message banners while browsing" (RelayBotBanners, Settings › Notifications ›
    In-app notifications; debug `op=bot-banners on=0|1`) in both states. bob leaves the DM for the chat list and opens
    a page in his own browser (debug `browse`, as a link tap); the bot posts a labelled test line in his DM (REST as the
    bot). On (the default): the heads-up banner shows, as before. Off: no banner, the post is still notified quietly
    (the silent channel). Off with no browser in front (the chat list): the banner shows. The switch is restored."""
    r = Run(a)
    d = r.d
    base, token = os.environ.get("RELAY_BROWSER_MM_URL", "http://127.0.0.1:8065"), smoke.token_from_env()

    def bb(**kw):
        return (r.remote("bot-banners", **kw).get("extra") or {}).get("botBanners") or {}

    def heads_up():
        return "headsUpPinned=true" in d.adb("shell", "dumpsys activity service com.android.systemui/.SystemUIService | grep -m1 headsUpPinned=")

    def wait_gone(limit=15):
        end = time.time() + limit
        while heads_up() and time.time() < end:
            time.sleep(0.5)

    def post_and_watch(label, shot_name, caption):
        wait_gone()
        before = bb()
        status, _ = smoke.http(base, token, "POST", "/api/v4/posts", {"channel_id": a.channel,
                               "message": "(bot-banner test, %s: please ignore)" % label})
        seen, end = False, time.time() + 6
        while time.time() < end and not seen:
            seen = heads_up()
            if not seen:
                time.sleep(0.3)
        if seen:
            r.shot(shot_name, caption, label)
        time.sleep(1.5)
        after = bb()
        if not seen:
            r.shot(shot_name, caption, label)
        notes = d.adb("shell", "dumpsys notification --noredact | grep -A3 'pkg=%s' | grep -c 'silent' || true" % PKG)
        return {"post": status, "bannerSeen": seen, "before": before, "after": after, "silentLines": notes.strip()}

    start = bb().get("showWhileBrowsing")
    d.adb("shell", "am broadcast -a org.relaychat.DEBUG_OPEN_CHAT -p %s --es channel %s" % (PKG, a.dm or a.channel))
    time.sleep(2.5)
    d.adb("shell", "input keyevent BACK")          # the keyboard, if any
    time.sleep(0.6)
    if (r.remote("composer").get("extra") or {}).get("field"):
        d.adb("shell", "input keyevent BACK")      # the DM -> the chat list (the DM itself never notifies while open)
        time.sleep(1.2)
    r.check("default: the switch is on (or was set on before)", bb(on="1").get("showWhileBrowsing") is True)
    r.remote("browse", url=a.page)
    time.sleep(3.0)
    r.check("bob's own browser is in front", bb().get("browserInFront") is True, bb())
    on = post_and_watch("switch on", "bot-banners-01-on.png", "Switch on (default): the bot's message shows its heads-up banner over bob's browser")
    r.check("on: a bot's message while bob browses shows the banner (as before)", on["bannerSeen"] and "-> banner" in on["after"].get("last", ""), on)
    r.check("off: the switch stores off", bb(on="0").get("showWhileBrowsing") is False)
    off = post_and_watch("switch off", "bot-banners-02-off.png", "Switch off: the bot's message arrives without a banner while bob browses")
    r.check("off: no banner while bob browses; notified quietly", not off["bannerSeen"] and "-> quiet" in off["after"].get("last", "")
            and off["after"].get("quiet", 0) == off["before"].get("quiet", 0) + 1, off)
    r.remote("close-browser")
    time.sleep(1.5)
    ctl = post_and_watch("switch off, no browser", "bot-banners-03-off-no-browser.png", "Switch off, no browser in front (the chat list): the banner shows as before")
    r.check("off, no browser in front: the banner shows (only browsing is quieter)", ctl["bannerSeen"], ctl)
    bb(on="0" if start is False else "1")
    r.check("the switch restored", bb().get("showWhileBrowsing") is (start is not False))
    r.data["botBanners"] = {"on": on, "off": off, "offNoBrowser": ctl}
    json.dump({"checks": r.checks, "data": r.data}, open(os.path.join(a.shots, "bot-banners-%s.json" % a.serial), "w"), indent=1, ensure_ascii=False)
    smoke.merge_index(a.shots, r.index)
    failed = [c for c in r.checks if not c["ok"]]
    print("\n%d/%d checks passed" % (len(r.checks) - len(failed), len(r.checks)))
    return failed


def person_meta(a):
    """The bot's page and the person's per-site cache (WebMetadataCache): bob reads Wikipedia's French press article in
    his own browser (debug `browse`, as a link tap) and minimizes it; the bot opens another Wikipedia article on its
    staged page. The load path's cached-meta step must not put bob's page title on the bot's page (its header showed
    "French press - Wikipedia" over the bot's Spitzer article while that loaded: campaign 16's screenshot). Debug
    `meta-probe url=` runs that step on the agent page and reports the title before and after; then bob watches the
    bot's next navigation and the header is captured (screenshots)."""
    r = Run(a)
    d = r.d
    base, token = os.environ.get("RELAY_BROWSER_MM_URL", "http://127.0.0.1:8065"), smoke.token_from_env()

    def cmd(action, args=None, timeout=60):
        res = smoke.command(base, token, a.user, a.channel, action, args, timeout)
        print("  %s -> ok=%s %s" % (action, res.get("ok"), (res.get("outcome") or res.get("error") or "")[:100]))
        return res

    r.remote("stage-close")
    d.adb("shell", "am broadcast -a org.relaychat.DEBUG_OPEN_CHAT -p %s --es channel %s" % (PKG, a.dm or a.channel))
    time.sleep(2.5)
    r.remote("browse", url="https://en.wikipedia.org/wiki/French_press")
    time.sleep(7.0)
    mine = r.js("return document.title", which="top")
    r.check("bob's own browser shows the French press article", isinstance(mine, str) and "French press" in mine, mine)
    r.remote("minimize")
    time.sleep(1.5)
    with smoke.ConsentAnswerer(d):
        res = cmd("open", {"url": "https://en.wikipedia.org/wiki/Kepler_space_telescope"}, 90)
    r.check("the bot's page is staged on Kepler", res.get("ok") and d.state().get("placement") == "staged", res.get("outcome"))
    probe = (r.remote("meta-probe", url="https://en.wikipedia.org/wiki/Spitzer_Space_Telescope").get("extra") or {}).get("metaProbe") or {}
    print("  meta-probe:", probe)
    cached = (probe.get("cachedSitename") or "") + " " + (probe.get("cachedTitle") or "")
    r.check("precondition: the per-site cache holds bob's page for en.wikipedia.org", probe.get("cached") and "French press" in cached, probe)
    r.check("the bot's page keeps its own title through the cached-meta step (not bob's French press)",
            probe.get("agentPage") and probe.get("after") == probe.get("before") and "French press" not in (probe.get("after") or ""), probe)
    import threading
    box = {}
    th = threading.Thread(target=lambda: box.setdefault("r", smoke.command(base, token, a.user, a.channel, "open",
                                                                         {"url": "https://en.wikipedia.org/wiki/Spitzer_Space_Telescope"}, 60)))
    th.start()
    time.sleep(0.3)
    pill = ((d.remote("presence").get("extra") or {}).get("presenceViews") or {}).get("pillRect")
    if pill:
        d.tap(pill["cx"], pill["cy"])
    for i in range(3):
        time.sleep(0.2)
        r.shot("person-meta-%02d-watch-during-load.png" % i, "bob watches while the bot's page loads Spitzer: the header must not show his French press title", "watch")
    th.join(60)
    r.check("the bot's open answered", (box.get("r") or {}).get("ok"), box.get("r"))
    r.check("the bot's page title is its own page's", "Spitzer" in str(r.js("return document.title", which="agent")))
    r.remote("unwatch")
    time.sleep(1.0)
    cmd("close")
    r.remote("close-browser")   # bob's own minimized page (restore)
    json.dump({"checks": r.checks, "data": {"probe": probe}}, open(os.path.join(a.shots, "person-meta-%s.json" % a.serial), "w"), indent=1, ensure_ascii=False)
    smoke.merge_index(a.shots, r.index)
    failed = [c for c in r.checks if not c["ok"]]
    print("\n%d/%d checks passed" % (len(r.checks) - len(failed), len(r.checks)))
    return failed


def selfcheck(a):
    """Offline (no device): the harnesses import, their flags exist, the test pages serve and hold every element and
    text the device modes look for, extras.js still parses."""
    import socket, subprocess, urllib.request
    problems = []

    def ok(label, cond, detail=""):
        print(("  ok   " if cond else "  FAIL ") + label + ("" if cond else ": " + str(detail)[:300]))
        if not cond:
            problems.append(label)

    for name in ("relay-agent-browser-smoke.py", "relay-agent-pointer-probe.py"):
        out = subprocess.run([sys.executable, os.path.join(HERE, name), "--help"], capture_output=True, text=True)
        ok(name + " --help lists --offscreen", out.returncode == 0 and "--offscreen" in out.stdout, out.stderr[-300:])
    for mod in ("relay_agent_modes.py", "relay_agent_popups.py"):
        sp = importlib.util.spec_from_file_location(mod[:-3], os.path.join(HERE, mod))
        m = importlib.util.module_from_spec(sp)
        try:
            sp.loader.exec_module(m)
            ok(mod + " imports", True)
        except Exception as e:
            ok(mod + " imports", False, e)
    popups_src = open(os.path.join(HERE, "relay_agent_popups.py")).read()
    ok("popups: offscreen agent cases wired", "agent_offscreen_case if" in popups_src and "agent_handover_offscreen_case if" in popups_src)
    sock = socket.socket()
    sock.bind(("127.0.0.1", 0))
    port = sock.getsockname()[1]
    sock.close()
    server = subprocess.Popen([sys.executable, os.path.join(HERE, "relay-agent-testpage", "serve.py"), "--port", str(port)],
                              stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL)
    try:
        time.sleep(1.0)
        get = lambda path: urllib.request.urlopen("http://127.0.0.1:%d/%s" % (port, path), timeout=5)
        headless_html = get("headless.html").read().decode()
        offscreen_html = get("offscreen.html").read().decode()
        dl = get("headless-download.bin")
        ok("headless-download.bin is served as a download (application/octet-stream)", dl.headers.get("Content-Type") == "application/octet-stream", dl.headers.get("Content-Type"))
        for needle in ("Alert", "Confirm", "Prompt", "Call +1", "Mail someone", "Store link", "no fallback", "web fallback", "app claims",
                       "Where am I", "Camera", "Download a file", "Open a window", "Apple", "type=\"date\"", "type=\"time\"",
                       "type=\"color\"", "type=\"file\"", "User name", "Password", "id=\"arm\"", "Saved for the agent",
                       "Delete everything?", "Your name?"):
            ok("headless.html has " + needle, needle in headless_html)
        ok("headless.html's intent fallback points at the page port 8899", "127.0.0.1%3A8899%2Foffscreen.html" in headless_html)
        for needle in ("probeCount", "probeViewport", "__loadId", "id=\"field\"", "__ev"):
            ok("offscreen.html has " + needle, needle in offscreen_html)
    finally:
        server.terminate()
    extras = os.path.join(HERE, "..", "relay-agent-android", "src", "main", "assets", "relay-agent", "extras.js")
    node = subprocess.run(["node", "--check", extras], capture_output=True, text=True)
    ok("extras.js parses (node --check)", node.returncode == 0, node.stderr[-300:])
    src = open(extras).read()
    for fn in ("NS.prepareNativeText", "NS.fieldValue", "picker: picker"):
        ok("extras.js has " + fn, fn in src)
    print("\nselfcheck: %s" % ("ok" if not problems else "%d problem(s)" % len(problems)))
    return problems


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("mode", choices=["o0", "headless", "ime-handover", "bot-banners", "person-meta", "selfcheck"])
    ap.add_argument("--user")
    ap.add_argument("--channel")
    ap.add_argument("--serial", default="emulator-5554")
    ap.add_argument("--dm")
    ap.add_argument("--page", default="http://127.0.0.1:8899/offscreen.html")
    ap.add_argument("--shots", default=".")
    ap.add_argument("--skip-background", action="store_true")
    ap.add_argument("--skip-ime", action="store_true", help="o0: no composer checks (a tablet layout has no single chat on top)")
    ap.add_argument("--hosting", default="activity", choices=["activity", "dialog"], help="o0: the hosting watch is expected to use")
    a = ap.parse_args()
    if a.mode == "selfcheck":
        sys.exit(1 if selfcheck(a) else 0)
    failed = {"o0": o0, "headless": headless, "ime-handover": ime_handover, "bot-banners": bot_banners, "person-meta": person_meta}[a.mode](a)
    sys.exit(1 if failed else 0)


if __name__ == "__main__":
    main()
