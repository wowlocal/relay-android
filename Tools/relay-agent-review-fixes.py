#!/usr/bin/env python3
"""The independent review of the offscreen build (docs/relay/AGENT-OFFSCREEN.md "Independent review: findings and
fixes"), as regression probes: the reviewer's own probes (A, B, C, D, E; its pages are copied into
Tools/relay-agent-testpage/review-*.html) and the probes for the minor items, on emulator-5554, a scripted bot (the
plugin's REST) and the person's real taps, swipes and keys (`adb shell input`); the debug remote reads state and
stands in only where noted.

    RELAY_BROWSER_MM_TOKEN_FILE=<bot token file> Tools/relay-agent-review-fixes.py --user <person> --channel <DM> \\
        --shots DIR [--only share,bgfreeze,...] [--base http://127.0.0.1:8890]

Needs Tools/relay-agent-testpage/serve.py on --base's port (`adb reverse` of it).

  share     (blocking 1) the share bridge on a staged page: the bot's click alone (control), type then click, the page
            sharing by itself after the bot's typing, a watched page the bot holds: never the share sheet; the person's
            own browser: their real tap on Share still opens it
  bgfreeze  (Important 2) a staged page freezes while Relay is in the background: no terminate there; in front again
            the person's pages are recovered (probe, terminate) and show "This page stopped"; Reload (a real tap)
            brings them back; a new page runs
  late      (minor, gates fail closed) a staged page that alerts or opens tel: every 150 ms, closed or stopped:
            nothing reaches the person's screen while it goes
  popup     (Important 3) the staged opener's OAuth callback under the session's popup: the bot's visit in the
            browsing context, nothing in Telegram's BrowserHistory
  stopped   (Important 4) "This page stopped": the person types another address (real taps and keys in the address
            bar): it goes, the new page shows; closing the browser frees its registry entry
  putaway   (minor) a card put away, the page watched without the pill: the card is on screen
  focus     (minor) hand_over while staged: never focusable there; focusable once watched
  swipe     (sub-review) a real swipe-back on a watched agent page unwatches it (it was destroyed)
  notify    (minor) the bot's name in a notification is cleaned like the cards (bidi controls, lines)
  httpauth  (sub-review) a second HTTP sign-in challenge of a staged page cancels the first (deferred) one
  picker    (sub-review, B5) the bot's click on a picker of a WATCHED agent page in the native input mode: synthetic

Writes fixes-<item>-checks.json / -log.json and index.json to --shots. Leaves offscreen on, input auto.
"""
import argparse, importlib.util, json, os, sys, time, urllib.request

HERE = os.path.dirname(os.path.abspath(__file__))
sys.path.insert(0, HERE)
sys.dont_write_bytecode = True
spec = importlib.util.spec_from_file_location("probes", os.path.join(HERE, "relay-agent-review-probes.py"))
probes = importlib.util.module_from_spec(spec)
spec.loader.exec_module(probes)
smoke = probes.smoke
offscreen = probes.offscreen
modes = probes.modes
o23 = probes.o23
PKG = probes.PKG
ITEMS = ["share", "bgfreeze", "late", "popup", "stopped", "putaway", "focus", "swipe", "notify", "httpauth", "picker"]


def pings(base, pid):
    try:
        with urllib.request.urlopen("%s/pings?id=%s" % (base, pid), timeout=5) as resp:
            return json.loads(resp.read())
    except Exception:
        return []


def rate(base, pid, seconds=4.0):
    n = len(pings(base, pid))
    time.sleep(seconds)
    return len(pings(base, pid)) - n


def chooser_up(d):
    f = offscreen.focus(d)
    return ("Chooser" in f or "intentresolver" in f.lower() or "ResolverActivity" in f), f


def front(r):
    d = r.d
    up, f = chooser_up(d)
    if up or PKG not in f:
        d.adb("shell", "input keyevent BACK")
        time.sleep(1.5)
    if PKG not in offscreen.focus(d):
        d.launch()
        time.sleep(2.5)


def walk(o, fn):
    if isinstance(o, dict):
        fn(o)
        for v in o.values():
            walk(v, fn)
    elif isinstance(o, list):
        for v in o:
            walk(v, fn)


# MARK: blocking 1, the share bridge (the reviewer's probe B, and more)

def p_share(r):
    r.item = "[share]"
    d = r.d
    a = r.a
    r.reset()
    r.check("the bot is not always allowed", r.ensure_not_always_allowed())

    def page_state():
        v = d.js("return window.__r", which="agent")
        return v if isinstance(v, dict) else {}

    told = []

    def case(n, mode, steps, watched=False):
        del told[:]
        prompted, res = r.open_page("%s/review-share.html?case=%s&mode=%s&t=%d" % (a.base, n, mode, time.time()), answer="allow")
        time.sleep(1.0)
        if watched:
            d.remote("watch")
            time.sleep(1.5)
        st = d.state()
        want = "watched" if watched else "staged"
        r.check("%s: the page is %s (bridge present: %s)" % (n, want, page_state().get("bridgeShare")),
                res.get("ok") and st.get("placement") == want and PKG in offscreen.focus(d), (res.get("error"), st.get("placement"), offscreen.focus(d)))
        steps()
        time.sleep(2.5)
        up, f = chooser_up(d)
        ps = page_state()
        status = r.step("status", quiet=True)
        told.extend(status.get("dialogs") or [])
        print("    case %s: focus=%s page=%s dialogs=%s" % (n, f, json.dumps(ps), told))
        r.shot("share-%s.png" % n, "share case %s: the person's screen after the %s page tried to share" % (n, want), "share", settle=0.2)
        front(r)
        if watched:
            d.remote("unwatch")
            time.sleep(1.0)
        r.step("close", quiet=True)
        time.sleep(1.0)
        return up, f, ps, list(told)

    def s_click():
        told.extend(r.click("Share this page").get("dialogs") or [])

    def s_type_click():
        told.extend(r.step("type", {"index": r.idx("Search products"), "text": "teapot"}).get("dialogs") or [])
        told.extend(r.click("Share this page").get("dialogs") or [])

    def s_type():
        r.step("type", {"index": r.idx("Search products"), "text": "teapot"})
        time.sleep(2.0)

    up, f, ps, dl = case("1", "", s_click)
    r.check("1 control: the bot's click alone: no share sheet (security)", not up and ps.get("receive") == "security", (f, ps.get("receive")))
    up, f, ps, dl = case("2", "", s_type_click)
    r.check("2 (reviewer B2) type, then click Share on a staged page: no share sheet over the person's chat, the page told security, the bot told",
            not up and ps.get("receive") == "security" and any("share sheet refused" in x for x in dl), (f, ps.get("receive"), dl))
    up, f, ps, dl = case("3", "after-type", s_type)
    r.check("3 (reviewer B3) the staged page shares by itself after the bot's typing: no share sheet, security",
            not up and ps.get("receive") == "security", (f, ps.get("receive"), dl))
    up, f, ps, dl = case("4", "", s_type_click, watched=True)
    r.check("4 watched while the bot holds it: type, then click Share: no share sheet (the person does not have the page)",
            not up and ps.get("receive") == "security", (f, ps.get("receive"), dl))
    # Control: the person's own browser, their real tap on Share.
    d.remote("browse", url="%s/review-share.html?case=person&t=%d" % (a.base, time.time()))
    time.sleep(4.0)
    r.tap_css("share", which="top")
    time.sleep(3.0)
    up, f = chooser_up(d)
    r.shot("share-person.png", "share control: the person's own browser, their real tap on Share opens Android's share sheet", "share", settle=0.2)
    r.check("control: the person's own browser: their real tap on Share opens the share sheet", up, f)
    front(r)
    d.remote("close-browser")
    time.sleep(1.2)
    r.reset()
    return r.finish("fixes-share")


# MARK: Important 2, a page frozen in the background (the reviewer's probe A)

def p_bgfreeze(r):
    r.item = "[bgfreeze]"
    d = r.d
    a = r.a
    r.reset()
    sfx = r.sfx
    pmin, pnew, agent = "pmin" + sfx, "pnew" + sfx, "agentbg" + sfx
    d.remote("browse", url="%s/review.html?id=%s" % (a.base, pmin))
    time.sleep(4)
    r.check("the person's page runs while shown (pings / 3 s)", rate(a.base, pmin, 3) >= 3)
    d.remote("minimize")
    time.sleep(1.5)
    st = d.state()
    r.check("the person has one minimized browser", st.get("browsersMinimized", 0) >= 1, (st.get("browsersShown"), st.get("browsersMinimized")))
    r.check("the bot is not always allowed", r.ensure_not_always_allowed())
    prompted, res = r.open_page("%s/review.html?id=%s" % (a.base, agent), answer="allow")
    r.check("the bot's page is staged", res.get("ok") and d.state().get("placement") == "staged", res.get("error"))
    ka = r.awake()
    r.check("the run works with its service up", ka.get("state") == "WORKING" and ka.get("serviceRunning"), (ka.get("state"), ka.get("serviceRunning")))
    answerer = modes.EvalAnswerer(r)
    answerer.answers.append(("once", None))
    res = r.step("eval", {"purpose": "Arm a delayed spin (review fixes, bgfreeze)",
                          "code": "setTimeout(function () { while (true) {} }, 14000); return 'armed';", "timeout_ms": 3000}, timeout=90)
    armed_at = time.time()
    answerer.close()
    r.check("the delayed spin is armed", res.get("ok"), res.get("error"))
    d.adb("shell", "input keyevent HOME")
    time.sleep(2)
    r.check("Relay is in the background", not r.relay_front())
    time.sleep(max(0, 16 - (time.time() - armed_at)))
    r.check("the page spins now (no pings / 3 s)", rate(a.base, agent, 3) == 0)
    res = r.step("snapshot", timeout=120)
    r.check("the bot's command in the background answers page_frozen", res.get("error") == "page_frozen", res.get("error"))
    time.sleep(6.0)  # the ladder in the background: stop, close, settle, probe (~4 s)
    st = d.state()
    rec = st.get("rendererRecovery") or {}
    left = st.get("rendererLeftStuck") or {}
    ka = r.awake()
    r.check("the holds are released (keep-awake IDLE, no service)", ka.get("state") == "IDLE" and not ka.get("serviceRunning"), (ka.get("state"), ka.get("serviceRunning")))
    r.check("in the background: the ladder ran up to the probe, no terminate, the stuck renderer remembered",
            not rec.get("terminated") and rec.get("stuckLeft") and left.get("stuckLeft"), {"steps": rec.get("steps"), "left": left})
    r.check("the agent's page is gone from the stage", not r.stage().get("entries"), r.stage().get("entries"))
    # The person comes back.
    d.launch()
    time.sleep(1.0)
    r.check("Relay is in front again", r.relay_front())
    st = r.wait_state(lambda s: (s.get("rendererLeftStuck") or {}).get("recoveries", 0) >= 1 and not (s.get("rendererLeftStuck") or {}).get("recovering"), 20)
    left = st.get("rendererLeftStuck") or {}
    rec = st.get("rendererRecovery") or {}
    r.check("in front: the left-stuck renderer probed again and terminated (no frozen page left to close)",
            left.get("recoveries", 0) >= 1 and left.get("lastOutcome") == "terminated" and not left.get("stuckLeft"), {"left": left, "steps": rec.get("steps")})
    time.sleep(1.5)
    d.remote("maximize")
    time.sleep(2.5)
    st = d.state()
    pages = (st.get("pageStopped") or {}).get("pages") or []
    alive = rate(a.base, pmin, 4)
    r.shot("bgfreeze-01-person-page.png", "bgfreeze: the person's minimized page opened again after an agent page froze in the background", "bgfreeze")
    told = [p for p in pages if pmin in p.get("url", "") and p.get("onScreen")]
    r.check("(reviewer A) the person's page runs, or it is told: \"This page stopped\" with Reload, on screen", alive >= 3 or bool(told), {"pings4s": alive, "pages": pages})
    if told and told[0].get("reloadRect"):
        d.tap_rect(told[0]["reloadRect"])
        time.sleep(5)
        alive = rate(a.base, pmin, 4)
        r.shot("bgfreeze-02-after-reload.png", "bgfreeze: after the person's real tap on Reload", "bgfreeze")
        r.check("Reload (a real tap) brings the person's page back (pings / 4 s)", alive >= 3, alive)
    js = d.js("return 1+1", which="top")
    r.check("the person's page answers a trivial script", js == 2, js)
    d.remote("close-browser")
    time.sleep(1.5)
    d.remote("browse", url="%s/review.html?id=%s" % (a.base, pnew))
    time.sleep(6)
    r.check("a new page the person opens loads and runs (pings / 4 s)", rate(a.base, pnew, 4) >= 3)
    d.remote("close-browser")
    time.sleep(1.2)
    r.reset()
    return r.finish("fixes-bgfreeze")


# MARK: minor, gates fail closed (the reviewer's probe C)

def p_late(r):
    r.item = "[late]"
    d = r.d
    a = r.a
    r.reset()
    r.check("the bot is not always allowed", r.ensure_not_always_allowed())
    for mode, end in (("alert", "close"), ("alert", "stop"), ("tel", "close"), ("tel", "stop")):
        prompted, res = r.open_page("%s/review-late.html?mode=%s&t=%d" % (a.base, mode, time.time()), answer="allow")
        time.sleep(2.0)
        base_windows = offscreen.windows(d)
        r.check("%s/%s: staged, nothing over the chat" % (mode, end), res.get("ok") and d.state().get("placement") == "staged" and PKG in offscreen.focus(d), res.get("error"))
        pending = modes.background(lambda: r.step("close", quiet=True, timeout=30)) if end == "close" else modes.background(lambda: d.remote("stop"))
        seen = None
        began = time.time()
        while time.time() - began < 5.0:
            w, f = offscreen.windows(d), offscreen.focus(d)
            if len(w) > len(base_windows) or PKG not in f:
                seen = (round(time.time() - began, 2), w, f)
                r.shot("late-%s-%s.png" % (mode, end), "late: something over the person's chat after the page's end (%s, %s)" % (mode, end), "late", settle=0.2)
                break
            time.sleep(0.05)
        pending.join(40)
        time.sleep(1.0)
        r.check("%s then %s: nothing reaches the person's screen while the page goes away" % (mode, end), seen is None, seen)
        front(r)
        r.reset()
    return r.finish("fixes-late")


# MARK: Important 3, ownership under a popup (the reviewer's probe D)

def p_popup(r):
    r.item = "[popup]"
    d = r.d
    a = r.a
    r.reset()
    r.check("the bot is not always allowed", r.ensure_not_always_allowed())
    ctx0 = d.remote("context").get("extra") or {}
    hist0 = ctx0.get("telegramHistory")
    tag = "t=%d" % time.time()
    prompted, res = r.open_page("%s/review-opener.html?hold=1500&%s" % (a.base, tag), answer="allow")
    r.check("the opener is staged", res.get("ok") and d.state().get("placement") == "staged", res.get("error"))
    r.click("Sign in with popup")
    time.sleep(0.4)
    st = d.state()
    if not st.get("browserIsPopup"):
        d.remote("input", mode="native")
        r.click("Sign in with popup")
        d.remote("input", mode="auto")
        time.sleep(0.4)
        st = d.state()
    r.check("the popup opened on the stage and the session's page is the popup", st.get("browserIsPopup"), [e.get("url") for e in (r.stage().get("entries") or [])])
    time.sleep(4.0)
    entries = r.stage().get("entries") or []
    cb = [e.get("url") for e in entries if "callback=1" in (e.get("url") or "")]
    r.check("the opener went to its callback address (with ?code=)", bool(cb), [e.get("url") for e in entries])
    run_t = None
    if cb:
        run_t = cb[0].split("&t=")[-1]
    ctx = d.remote("context").get("extra") or {}
    found = []
    walk(ctx.get("browsing"), lambda o: found.append({k: o.get(k) for k in ("url", "driver", "bot", "state")})
         if isinstance(o.get("url"), str) and "callback=1" in o.get("url") and (run_t is None or run_t in o.get("url")) and "driver" in o else None)
    print("    browsing-context entries for this run's callback:", json.dumps(found)[:600])
    print("    Telegram's BrowserHistory: before %s, after %s" % (hist0, ctx.get("telegramHistory")))
    r.check("(reviewer D) the opener's callback visit is the bot's in the browsing context", bool(found) and all(x.get("driver") == "bot" for x in found), found)
    r.check("(reviewer D) nothing was added to the person's Recently Visited (Telegram's BrowserHistory)", ctx.get("telegramHistory") == hist0, (hist0, ctx.get("telegramHistory")))
    r.step("close", quiet=True)
    r.reset()
    return r.finish("fixes-popup")


# MARK: Important 4, "This page stopped" and another address

def p_stopped(r):
    r.item = "[stopped]"
    d = r.d
    a = r.a
    r.reset()
    sfx = r.sfx
    d.remote("browse", url="%s/review.html?id=fstop-a%s" % (a.base, sfx))
    time.sleep(4)
    reg0 = (d.state().get("pageStopped") or {}).get("registered")
    r.check("the person's renderer ends (debug renderer-kill which=top)", d.remote("renderer-kill", which="top").get("ok"))
    time.sleep(2.5)
    st = d.state()
    pages = (st.get("pageStopped") or {}).get("pages") or []
    r.check("\"This page stopped\" over the person's page", any("fstop-a" in p.get("url", "") and p.get("onScreen") for p in pages), pages)
    r.shot("stopped-01.png", "stopped: the person's page after its renderer ended", "stopped")
    # The person types another address (real taps and keys in the address bar).
    d.tap(300, 105)
    time.sleep(1.5)
    d.adb("shell", "input text 'http://127.0.0.1:8890/review.html?id=fstop-b%s'" % sfx)
    time.sleep(0.5)
    d.adb("shell", "input keyevent 66")
    time.sleep(5)
    st = d.state()
    ps = st.get("pageStopped") or {}
    url = d.js("return location.href", which="top")
    r.shot("stopped-02-typed.png", "stopped: the person typed another address over \"This page stopped\"", "stopped")
    r.check("(reviewer 4) the person typed another address: it loads and runs", isinstance(url, str) and "fstop-b" in url and rate(a.base, "fstop-b" + sfx, 3) >= 3, url)
    r.check("(reviewer 4) \"This page stopped\" is gone with the new load (no old Reload left)", not [p for p in ps.get("pages") or [] if "fstop-a" in p.get("url", "")], ps)
    # A second stop, then the person closes the browser: the registry lets it go.
    d.remote("renderer-kill", which="top")
    time.sleep(2.5)
    r.check("stopped again", bool((d.state().get("pageStopped") or {}).get("pages")))
    d.remote("close-browser")
    time.sleep(2.5)
    ps = d.state().get("pageStopped") or {}
    r.check("closed: no stopped view left, nothing registered beyond what was before", not ps.get("pages") and (ps.get("registered") or 0) <= (reg0 or 0), ps)
    r.reset()
    return r.finish("fixes-stopped")


# MARK: minor, a card put away and the page watched (the reviewer's probe E)

def p_putaway(r):
    r.item = "[putaway]"
    d = r.d
    r.reset()

    def pv():
        return (d.remote("presence").get("extra") or {}).get("presenceViews") or {}
    d.remote("sim", what="run", bot="Gepetto", url="%s/review.html?id=putaway%s" % (r.a.base, r.sfx))
    time.sleep(2.0)
    d.remote("sim", what="result")
    d.remote("sim", what="eval-card", bot="Gepetto", url=r.a.base, message="Read the cart total")
    time.sleep(1.5)
    p = pv()
    card = p.get("card") or {}
    r.check("the code card shows and the pill is there", bool(card) and bool(p.get("pillRect")), {"card": card.get("kind")})
    rect = card.get("rect") or {}
    if rect:
        d.adb("shell", "input swipe %d %d %d %d 150" % (rect["cx"], rect["cy"], rect["cx"], max(0, rect["cy"] - 300)))
        time.sleep(1.0)
    p = pv()
    if p.get("card"):
        d.remote("card-put-away")
        time.sleep(0.6)
        p = pv()
    r.check("put away (a real swipe up): no card, the pill's badge is 1", not p.get("card") and p.get("pillBadge") == 1, {"badge": p.get("pillBadge")})
    d.remote("watch")  # as the pill's menu Watch or the notification's tap
    time.sleep(1.5)
    p = pv()
    st = d.state()
    r.shot("putaway-01-watched.png", "putaway: watched without the pill's tap, with a card put away", "putaway")
    r.check("watched, the pill hidden", st.get("placement") == "watched" and not p.get("pillRect"), st.get("placement"))
    r.check("(reviewer E) while watched the waiting card is on screen again", bool(p.get("card")), {"card": p.get("card"), "badge": p.get("pillBadge")})
    deny = ((p.get("card") or {}).get("rects") or {}).get("deny")
    if deny:
        time.sleep(0.8)
        d.tap_rect(deny)
        time.sleep(0.8)
    r.check("answered by a real tap (Don't Allow): the prompt is gone", not d.state().get("evalPromptVisible"), d.state().get("evalPrompt"))
    d.remote("eval-deny")
    d.remote("stop")
    time.sleep(0.5)
    d.remote("stage-close")
    r.reset()
    return r.finish("fixes-putaway")


# MARK: minor, hand_over while staged

def p_focus(r):
    r.item = "[focus]"
    d = r.d
    r.reset()
    r.check("the bot is not always allowed", r.ensure_not_always_allowed())
    prompted, res = r.open_page(r.a.base + "/offscreen.html?focus=1", answer="allow")
    res = r.step("hand_over", {"reason": "Please type something, then tap Done."})
    time.sleep(1.0)
    e = (r.stage().get("entries") or [{}])[0]
    r.check("hand_over while staged: not focusable (§8 rule 1), the focus waits", e.get("placement") == "staged" and e.get("focusable") is False
            and e.get("personFocus") is False and e.get("personWants") is True, {k: e.get(k) for k in ("placement", "focusable", "personFocus", "personWants")})
    d.remote("watch")
    time.sleep(1.5)
    e = (r.stage().get("entries") or [{}])[0]
    r.check("watched: focusable, the person's focus", e.get("placement") == "watched" and e.get("focusable") is True and e.get("personFocus") is True,
            {k: e.get(k) for k in ("placement", "focusable", "personFocus")})
    d.remote("unwatch")
    time.sleep(1.5)
    e = (r.stage().get("entries") or [{}])[0]
    r.check("staged again during the hand-over: not focusable", e.get("placement") == "staged" and e.get("focusable") is False, {k: e.get(k) for k in ("placement", "focusable", "personFocus")})
    d.remote("done")
    time.sleep(1.0)
    e = (r.stage().get("entries") or [{}])[0]
    r.check("Done: nothing wanted any more", e.get("personWants") is False and e.get("focusable") is False, {k: e.get(k) for k in ("personWants", "focusable")})
    r.step("close", quiet=True)
    r.reset()
    return r.finish("fixes-focus")


# MARK: sub-review, the browser's own swipe-back on a watched page

def p_swipe(r):
    r.item = "[swipe]"
    d = r.d
    r.reset()
    r.check("the bot is not always allowed", r.ensure_not_always_allowed())
    res = r.open_review("swipe")
    d.remote("watch")
    time.sleep(1.5)
    r.check("watched", d.state().get("placement") == "watched")
    # From inside the page (x 150, past the system Back gesture's edge zone, which unwatched already): the browser's
    # own swipe-back, ArticleViewer's, which destroyed the sheet directly.
    d.adb("shell", "input swipe 150 800 720 800 250")
    time.sleep(2.0)
    st = d.state()
    r.shot("swipe-01.png", "swipe: after the person's real swipe-back on the watched agent page", "swipe")
    entries = r.stage().get("entries") or []
    r.check("a real swipe-back unwatches: the page is staged again, not destroyed", st.get("placement") == "staged" and len(entries) == 1, (st.get("placement"), [e.get("placement") for e in entries]))
    res = r.step("snapshot")
    r.check("the bot's next command finds its page", res.get("ok") and "swipe" in str(res.get("url")), (res.get("error"), res.get("url")))
    r.step("close", quiet=True)
    r.reset()
    return r.finish("fixes-swipe")


# MARK: minor, the bot's name in notifications

def p_notify(r):
    r.item = "[notify]"
    d = r.d
    r.reset()
    raw = "Ge‮petto​"  # a right-to-left override and a zero-width space
    d.remote("sim", what="run", bot="Gepetto", url="%s/review.html?id=notify%s" % (r.a.base, r.sfx))
    time.sleep(1.5)
    d.remote("sim", what="result")
    d.remote("sim", what="eval-card", bot=raw, url=r.a.base, message="Read the total")
    time.sleep(1.5)
    d.adb("shell", "input keyevent HOME")
    time.sleep(2.5)
    dump = d.adb("shell", "dumpsys notification --noredact")
    titles = [l.strip() for l in dump.splitlines() if "android.title=" in l and "run code" in l]
    print("    titles:", titles)
    r.check("the code-card notification is posted", bool(titles), titles)
    r.check("its bot name is cleaned (no U+202E, no U+200B): as the card and the pill", titles and all("‮" not in t and "​" not in t and "Gepetto wants" in t for t in titles), titles)
    d.launch()
    time.sleep(2.5)
    d.remote("eval-deny")
    d.remote("stop")
    time.sleep(0.5)
    d.remote("stage-close")
    r.reset()
    return r.finish("fixes-notify")


# MARK: sub-review, a deferred HTTP sign-in replaced

def p_httpauth(r):
    r.item = "[httpauth]"
    d = r.d
    r.reset()
    r.check("the bot is not always allowed", r.ensure_not_always_allowed())
    n0 = d.state().get("httpAuthDeferredReplaced", 0)
    prompted, res = r.open_page(r.a.base + "/basic-auth?first=1", answer="allow")
    time.sleep(1.5)
    res = r.step("navigate", {"url": r.a.base + "/basic-auth?second=1"})
    time.sleep(2.0)
    st = d.state()
    r.check("the second challenge of the staged page cancelled the first (deferred) one", st.get("httpAuthDeferredReplaced", 0) >= n0 + 1 and not st.get("httpAuthDialog"),
            {"replaced": st.get("httpAuthDeferredReplaced"), "before": n0, "dialog": st.get("httpAuthDialog")})
    d.remote("watch")
    time.sleep(1.5)
    st = d.state()
    r.shot("httpauth-01-watched.png", "httpauth: watched, one sign-in dialog (the newest)", "httpauth")
    r.check("watched: one sign-in dialog shows", st.get("httpAuthDialog"), st.get("httpAuthHost"))
    d.adb("shell", "input keyevent BACK")
    time.sleep(1.0)
    front(r)
    d.remote("stop")
    r.reset()
    return r.finish("fixes-httpauth")


# MARK: sub-review, B5 on a watched page

def p_picker(r):
    r.item = "[picker]"
    d = r.d
    r.reset()
    r.check("the bot is not always allowed", r.ensure_not_always_allowed())
    prompted, res = r.open_page(r.a.base + "/headless.html", answer="allow")
    d.remote("watch")
    time.sleep(1.5)
    d.remote("input", mode="native")
    f0 = offscreen.focus(d)
    for label, needle in (("select", "Apple|Banana"), ("date input", "type=date"), ("file input", "type=file")):
        res = r.click(needle)
        time.sleep(1.2)
        inp = d.state().get("lastInput")
        f = offscreen.focus(d)
        r.check("watched, native mode: the bot's click on the %s is synthetic, no picker in front of the person" % label,
                inp == "synthetic" and f == f0 and not offscreen.windows(d)[1:], {"input": inp, "focus": f})
        front(r)
    d.remote("input", mode="auto")
    d.remote("unwatch")
    time.sleep(1.0)
    r.step("close", quiet=True)
    r.reset()
    return r.finish("fixes-picker")


def main():
    ap = argparse.ArgumentParser()
    ap.add_argument("--user", required=True)
    ap.add_argument("--channel", required=True)
    ap.add_argument("--dm")
    ap.add_argument("--serial", default="emulator-5554")
    ap.add_argument("--shots", required=True)
    ap.add_argument("--base", default="http://127.0.0.1:8890")
    ap.add_argument("--only", default=",".join(ITEMS))
    a = ap.parse_args()
    a.page = a.base + "/review.html?id=default"
    a.keep_open = False
    a.sfx = "-" + time.strftime("%H%M%S")
    os.makedirs(a.shots, exist_ok=True)
    r = probes.Run(a)
    funcs = {"share": p_share, "bgfreeze": p_bgfreeze, "late": p_late, "popup": p_popup, "stopped": p_stopped, "putaway": p_putaway,
             "focus": p_focus, "swipe": p_swipe, "notify": p_notify, "httpauth": p_httpauth, "picker": p_picker}
    failed = []
    for item in [x.strip() for x in a.only.split(",") if x.strip()]:
        print("\n===== %s" % item)
        r.checks = []
        r.log = []
        try:
            failed += funcs[item](r)
        except Exception as e:  # keep going: one item's crash is its failure
            import traceback
            traceback.print_exc()
            failed.append({"check": item + " crashed", "detail": str(e)})
            try:
                front(r)
                r.reset()
            except Exception:
                pass
    print("\nreview fixes: %d failed" % len(failed))
    for c in failed:
        print("  FAILED:", c.get("check"), str(c.get("detail"))[:300])
    sys.exit(1 if failed else 0)


if __name__ == "__main__":
    main()
